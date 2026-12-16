package com.minicloud.api.compute.runtime;

import com.minicloud.api.docker.DockerClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Runs each EC2 instance as a Docker container with the instance type's memory and CPU limits.
 *
 * <ul>
 *   <li>Containers are named {@code minicloud-ec2-<instance id>} and labelled with the instance and
 *       account, so {@code docker ps --filter label=minicloud.instance} lists them.</li>
 *   <li>Stop keeps the container (like an EBS root volume) and start runs it again; terminate removes it.</li>
 *   <li>A port the instance listens on is published on 127.0.0.1 at a free host port, so the
 *       reverse proxy (and you) can reach it.</li>
 *   <li>Health checks read the container's state and exit code; CPU comes from {@code docker stats}.</li>
 * </ul>
 */
@Slf4j
@Component
public class DockerComputeRuntime implements ComputeRuntime {

    /** Keeps a container alive when the instance has no command of its own. */
    public static final String IDLE_COMMAND = "tail -f /dev/null";

    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);

    private final DockerClient docker;
    private final String image;

    public DockerComputeRuntime(DockerClient docker,
                                @Value("${minicloud.docker.instance-image:alpine:3.20}") String image) {
        this.docker = docker;
        this.image = image;
    }

    @Override
    public String getRuntimeType() {
        return "DOCKER";
    }

    @Override
    public RuntimeHandle launch(LaunchSpec spec) {
        if (spec.getExistingContainerId() != null && restart(spec.getExistingContainerId())) {
            return handle(spec, spec.getExistingContainerId());
        }
        docker.ensureImage(image);
        String name = containerName(spec);
        docker.run(COMMAND_TIMEOUT, "rm", "-f", name);   // a leftover from an earlier run of this instance

        List<String> args = new ArrayList<>(List.of("run", "-d", "--name", name,
                "--label", "minicloud.instance=" + spec.getInstanceId(),
                "--label", "minicloud.account=" + (spec.getAccountId() != null ? spec.getAccountId() : ""),
                "--memory=" + Math.max(spec.getRamMb(), 128) + "m",
                // Docker refuses more CPUs than its host has, so a 4-vCPU type on a 2-CPU VM gets 2.
                "--cpus=" + Math.min(Math.max(spec.getCpuCores(), 1), docker.cpuCount()),
                "--pids-limit=256",
                "--security-opt", "no-new-privileges"));
        if (spec.getPort() != null) {
            args.addAll(List.of("-p", "127.0.0.1::" + spec.getPort()));
        }
        String command = spec.getCommand() != null && !spec.getCommand().isBlank() ? spec.getCommand() : IDLE_COMMAND;
        args.addAll(List.of(image, "sh", "-c", command));

        DockerClient.Result result = docker.run(Duration.ofSeconds(60), args);
        if (!result.ok()) {
            throw new IllegalStateException("docker run failed: " + result.message());
        }
        String containerId = result.firstLine();
        log.info("Instance {} is running as container {}", spec.getInstanceId(), shortId(containerId));
        return handle(spec, containerId);
    }

    private boolean restart(String containerId) {
        DockerClient.Result result = docker.run(COMMAND_TIMEOUT, "start", containerId);
        if (!result.ok()) {
            log.info("Container {} could not be started again ({}); creating a new one", shortId(containerId), result.message());
        }
        return result.ok();
    }

    private RuntimeHandle handle(LaunchSpec spec, String containerId) {
        Integer hostPort = spec.getPort() == null ? null : publishedPort(containerId, spec.getPort());
        return RuntimeHandle.builder()
                .instanceId(spec.getInstanceId())
                .containerId(containerId)
                .hostPort(hostPort)
                .runtimeType("DOCKER")
                .active(true)
                .build();
    }

    /** The host port Docker chose for {@code port}, e.g. "127.0.0.1:49153" gives 49153. */
    private Integer publishedPort(String containerId, int port) {
        DockerClient.Result result = docker.run(COMMAND_TIMEOUT, "port", containerId, port + "/tcp");
        String line = result.firstLine();
        int colon = line.lastIndexOf(':');
        try {
            return result.ok() && colon > 0 ? Integer.parseInt(line.substring(colon + 1).trim()) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public RuntimeStatus status(RuntimeHandle handle) {
        if (handle.getContainerId() == null) {
            return RuntimeStatus.builder().running(false).statusMessage("NO_CONTAINER").build();
        }
        DockerClient.Result result = docker.run(COMMAND_TIMEOUT, "inspect", "--format",
                "{{.State.Running}} {{.State.ExitCode}} {{.State.OOMKilled}}", handle.getContainerId());
        if (!result.ok()) {
            if (result.message().toLowerCase().contains("no such")) {
                return RuntimeStatus.builder().running(false).containerId(handle.getContainerId())
                        .statusMessage("NO_CONTAINER").build();
            }
            // Docker itself did not answer: report the instance as running rather than fail it wrongly.
            log.warn("Could not inspect container {}: {}", shortId(handle.getContainerId()), result.message());
            return RuntimeStatus.builder().running(true).containerId(handle.getContainerId())
                    .statusMessage("UNKNOWN").build();
        }
        String[] parts = result.firstLine().split(" ");
        boolean running = "true".equals(parts[0]);
        Integer exitCode = running || parts.length < 2 ? null : parseInt(parts[1]);
        boolean oom = parts.length > 2 && "true".equals(parts[2]);
        return RuntimeStatus.builder()
                .running(running)
                .containerId(handle.getContainerId())
                .exitCode(exitCode)
                .statusMessage(running ? "RUNNING" : oom ? "OOM_KILLED" : "EXITED")
                .build();
    }

    @Override
    public void stop(RuntimeHandle handle) {
        if (handle.getContainerId() != null) {
            DockerClient.Result result = docker.run(Duration.ofSeconds(40), "stop", "--time", "10", handle.getContainerId());
            if (!result.ok() && !result.message().toLowerCase().contains("no such")) {
                throw new IllegalStateException("docker stop failed: " + result.message());
            }
        }
    }

    @Override
    public void terminate(RuntimeHandle handle) {
        if (handle.getContainerId() != null) {
            DockerClient.Result result = docker.run(COMMAND_TIMEOUT, "rm", "-f", handle.getContainerId());
            if (!result.ok() && !result.message().toLowerCase().contains("no such")) {
                log.error("Failed to remove container {}: {}", shortId(handle.getContainerId()), result.message());
            }
        }
    }

    @Override
    public void kill(RuntimeHandle handle) {
        if (handle.getContainerId() != null) {
            docker.run(COMMAND_TIMEOUT, "kill", handle.getContainerId());   // SIGKILL: exits 137, like a crash
        }
    }

    @Override
    public Optional<Double> cpuPercent(RuntimeHandle handle) {
        if (handle.getContainerId() == null) {
            return Optional.empty();
        }
        DockerClient.Result result = docker.run(COMMAND_TIMEOUT, "stats", "--no-stream", "--format", "{{.CPUPerc}}",
                handle.getContainerId());
        String value = result.firstLine().replace("%", "").trim();
        try {
            return result.ok() && !value.isEmpty() ? Optional.of(Double.parseDouble(value)) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    @Override
    public CommandResult exec(RuntimeHandle handle, CommandSpec command) {
        long start = System.currentTimeMillis();
        // The command runs inside the container's own shell, so it is passed as one argument and
        // never reaches a shell on the host.
        DockerClient.Result result = docker.run(Duration.ofSeconds(Math.max(command.getTimeoutSeconds(), 1)),
                "exec", handle.getContainerId(), "sh", "-c", command.getCommand());
        int limit = command.getMaxOutputBytes() > 0 ? command.getMaxOutputBytes() : 65536;
        return CommandResult.builder()
                .exitCode(result.timedOut() ? 124 : result.exitCode())
                .timedOut(result.timedOut())
                .stdout(cap(result.stdout(), limit))
                .stderr(result.timedOut() ? "Command timed out after " + command.getTimeoutSeconds() + " seconds"
                        : cap(result.stderr(), limit))
                .durationMs(System.currentTimeMillis() - start)
                .build();
    }

    static String containerName(LaunchSpec spec) {
        return "minicloud-ec2-" + spec.getInstanceId();
    }

    private static String cap(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "\n[output truncated after " + limit + " bytes]";
    }

    private static Integer parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String shortId(String id) {
        return id == null ? "-" : id.substring(0, Math.min(12, id.length()));
    }
}
