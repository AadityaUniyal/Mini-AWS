package com.minicloud.api.lambda.runtime;

import com.minicloud.api.docker.DockerClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs a function as a child process: the payload goes to stdin, and stdout, stderr and the
 * exit code come back. Subclasses only say which command to run.
 *
 * <p>When {@link LambdaIsolation} says so, the same function runs in a throw-away container of
 * the runtime's language image instead ({@link #containerImage()}): the code's folder is mounted
 * read-only at {@code /var/task}, the root file system is read-only, there is no network, all
 * Linux capabilities are dropped and memory, CPU and process count are limited. The container
 * is driven through the {@code docker} client as a child process, so stdin, stdout, the exit
 * code and the timeout work exactly as for a host process.
 *
 * <p>stdout and stderr are read on their own threads while the process runs. Reading them only
 * after it exits would deadlock as soon as a function printed more than the OS pipe buffer
 * (about 64 KB): the function would block on its write and be killed at the timeout.
 */
public abstract class ProcessLambdaRuntime implements LambdaRuntime {

    static final int DEFAULT_TIMEOUT_SEC = 30;

    /** Where the function's code is mounted inside its container, as on AWS Lambda. */
    public static final String TASK_DIR = "/var/task";

    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** Blocking pipe reads get their own daemon threads, not the shared ForkJoin pool. */
    private static final ExecutorService PIPE_READERS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "lambda-pipe-reader");
        thread.setDaemon(true);
        return thread;
    });

    private LambdaIsolation isolation;

    /** Optional, so a runtime built with {@code new} in a unit test runs host processes. */
    @Autowired(required = false)
    public void setIsolation(LambdaIsolation isolation) {
        this.isolation = isolation;
    }

    /** The command line that runs {@code artifact} on the host. */
    protected abstract List<String> command(Path artifact, LambdaExecutionSpec spec);

    /** Whether the function's code file must exist before running (true for interpreters). */
    protected boolean needsArtifact() {
        return true;
    }

    /** The image this runtime's functions run in when isolated, or null if it cannot be. */
    protected String containerImage() {
        return null;
    }

    /** The command inside the container, for code mounted at {@code /var/task/<fileName>}. */
    protected List<String> containerCommand(String fileName, LambdaExecutionSpec spec) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no container command");
    }

    /** The smallest memory limit this runtime's container works with. */
    protected int minimumMemoryMb() {
        return 128;
    }

    /** {@code docker run} options that make the code available in the container. */
    protected List<String> mountArgs(Path artifact) {
        if (artifact == null || !Files.exists(artifact)) {
            return List.of();
        }
        return List.of("--mount", "type=bind,source=" + artifact.toAbsolutePath().getParent() + ",target=" + TASK_DIR + ",readonly",
                "-w", TASK_DIR);
    }

    /** Whether this runtime always runs in a container, whatever the isolation setting. */
    protected boolean alwaysContainer() {
        return false;
    }

    @Override
    public LambdaExecutionResult execute(LambdaExecutionSpec spec) {
        long start = System.currentTimeMillis();
        Path artifact = spec.getArtifactPath();
        if (needsArtifact() && (artifact == null || !Files.exists(artifact))) {
            return failure(1, "Function code not found: " + artifact, start, LambdaIsolation.PROCESS);
        }
        if (containerImage() != null && (alwaysContainer() || isolation != null && isolation.useContainers())) {
            return executeInContainer(artifact, spec);
        }

        ProcessBuilder builder = new ProcessBuilder(command(artifact, spec));
        if (artifact != null && artifact.toAbsolutePath().getParent() != null && Files.exists(artifact)) {
            builder.directory(artifact.toAbsolutePath().getParent().toFile());
        }
        if (spec.getEnvironmentVars() != null) {
            builder.environment().putAll(spec.getEnvironmentVars());
        }
        return run(builder, spec, start, null, LambdaIsolation.PROCESS);
    }

    private LambdaExecutionResult executeInContainer(Path artifact, LambdaExecutionSpec spec) {
        DockerClient docker = isolation != null ? isolation.docker() : new DockerClient("");
        String image = containerImage();
        try {
            docker.ensureImage(image);       // a first pull can take a while; it is not the function's time
        } catch (RuntimeException e) {
            return failure(1, e.getMessage(), System.currentTimeMillis(), LambdaIsolation.CONTAINER);
        }
        long start = System.currentTimeMillis();

        String name = "minicloud-fn-" + UUID.randomUUID();
        List<String> args = new ArrayList<>(List.of("run", "--rm", "-i", "--name", name,
                "--label", "minicloud.function=" + (spec.getFunctionId() != null ? spec.getFunctionId() : ""),
                "--network", "none",
                "--memory=" + Math.max(spec.getMemoryMb(), minimumMemoryMb()) + "m",
                "--cpus=1",
                "--pids-limit=64",
                "--read-only",
                "--tmpfs", "/tmp:rw,size=64m",
                "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges"));
        args.addAll(mountArgs(artifact));
        // Run as the owner of the code, not as root: with every capability dropped, root could not
        // read a private (700) code folder anyway, and an unprivileged user is the safer default.
        ownerOf(artifact).ifPresent(user -> args.addAll(List.of("--user", user)));

        Map<String, String> passed = new LinkedHashMap<>();
        if (spec.getEnvironmentVars() != null) {
            // "-e NAME" without a value makes docker copy it from its own environment, so values
            // such as secrets never appear on a command line other users could list.
            spec.getEnvironmentVars().forEach((key, value) -> {
                if (ENV_NAME.matcher(key).matches() && value != null) {
                    args.addAll(List.of("-e", key));
                    passed.put(key, value);
                }
            });
        }
        args.add(image);
        args.addAll(containerCommand(artifact != null ? artifact.getFileName().toString() : "", spec));
        ProcessBuilder builder = docker.processBuilder(args);
        builder.environment().putAll(passed);

        // Killing the docker client does not stop the container: remove it by name on a timeout.
        Runnable cleanup = () -> docker.run(Duration.ofSeconds(20), "rm", "-f", name);
        return run(builder, spec, start, cleanup, LambdaIsolation.CONTAINER);
    }

    /** "uid:gid" of the code file on POSIX systems; empty on Windows, where mounts belong to root. */
    static Optional<String> ownerOf(Path artifact) {
        if (artifact == null || !Files.exists(artifact)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.getAttribute(artifact, "unix:uid") + ":" + Files.getAttribute(artifact, "unix:gid"));
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException e) {
            return Optional.empty();
        }
    }

    private LambdaExecutionResult run(ProcessBuilder builder, LambdaExecutionSpec spec, long start,
                                      Runnable onTimeout, String isolationUsed) {
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return failure(127, "Could not start " + builder.command().get(0) + ": " + e.getMessage(), start, isolationUsed);
        }

        CompletableFuture<String> stdout = readAsync(process.getInputStream());
        CompletableFuture<String> stderr = readAsync(process.getErrorStream());
        try {
            try (OutputStream stdin = process.getOutputStream()) {
                if (spec.getPayload() != null && !spec.getPayload().isBlank()) {
                    stdin.write(spec.getPayload().getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // The function exited without reading its input; its exit code says what happened.
            }

            int timeout = spec.getTimeoutSec() > 0 ? spec.getTimeoutSec() : DEFAULT_TIMEOUT_SEC;
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (onTimeout != null) {
                    onTimeout.run();
                }
                return LambdaExecutionResult.builder()
                        .timedOut(true)
                        .exitCode(124)
                        .stdout(stdout.getNow(""))
                        .stderr("Function execution timed out after " + timeout + " seconds")
                        .durationMs(System.currentTimeMillis() - start)
                        .isolation(isolationUsed)
                        .build();
            }
            return LambdaExecutionResult.builder()
                    .exitCode(process.exitValue())
                    .stdout(stdout.get(5, TimeUnit.SECONDS))
                    .stderr(stderr.get(5, TimeUnit.SECONDS))
                    .durationMs(System.currentTimeMillis() - start)
                    .isolation(isolationUsed)
                    .build();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            if (onTimeout != null) {
                onTimeout.run();
            }
            Thread.currentThread().interrupt();
            return failure(1, "Interrupted while waiting for the function", start, isolationUsed);
        } catch (Exception e) {
            process.destroyForcibly();
            return failure(1, "Execution error: " + e.getMessage(), start, isolationUsed);
        }
    }

    private static CompletableFuture<String> readAsync(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, PIPE_READERS);
    }

    private static LambdaExecutionResult failure(int exitCode, String message, long start, String isolationUsed) {
        return LambdaExecutionResult.builder()
                .exitCode(exitCode)
                .stdout("")
                .stderr(message)
                .durationMs(System.currentTimeMillis() - start)
                .isolation(isolationUsed)
                .build();
    }
}
