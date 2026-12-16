package com.minicloud.api.compute.runtime;

import com.minicloud.api.docker.DockerClient;
import com.minicloud.api.domain.Instance;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Chooses where instances run.
 *
 * <p>{@link #getComputeRuntime()} picks the runtime for a <em>new</em> instance from
 * {@code minicloud.execution.mode}: {@code DOCKER}, {@code LOCAL} or {@code MOCK}, or {@code AUTO}
 * (the default), which uses Docker when the daemon answers and local processes otherwise.
 * Every later action on an instance goes to the runtime that launched it ({@link #forInstance}),
 * so an instance started as a container is never checked as a process because Docker was
 * briefly unreachable.
 */
@Slf4j
@Component
public class RuntimeFactory {

    private final DockerComputeRuntime dockerComputeRuntime;
    private final LocalProcessRuntime localProcessRuntime;
    private final MockComputeRuntime mockComputeRuntime;
    private final DockerClient docker;
    private final String executionMode;

    public RuntimeFactory(DockerComputeRuntime dockerComputeRuntime, LocalProcessRuntime localProcessRuntime,
                          MockComputeRuntime mockComputeRuntime, DockerClient docker,
                          @Value("${minicloud.execution.mode:AUTO}") String executionMode) {
        this.dockerComputeRuntime = dockerComputeRuntime;
        this.localProcessRuntime = localProcessRuntime;
        this.mockComputeRuntime = mockComputeRuntime;
        this.docker = docker;
        this.executionMode = executionMode == null ? "AUTO" : executionMode.trim().toUpperCase(Locale.ROOT);
    }

    /** The runtime a new instance should be launched on. */
    public ComputeRuntime getComputeRuntime() {
        return switch (executionMode) {
            case "MOCK" -> mockComputeRuntime;
            case "LOCAL", "LOCAL_DEV" -> localProcessRuntime;
            case "DOCKER" -> dockerComputeRuntime;
            default -> docker.isAvailable() ? dockerComputeRuntime : localProcessRuntime;
        };
    }

    /** The runtime that launched {@code instance}. */
    public ComputeRuntime forInstance(Instance instance) {
        String type = instance.getRuntimeType();
        if (type == null) {
            // Rows from before the runtime was recorded: a container id means Docker.
            type = instance.getContainerId() != null ? "DOCKER" : "LOCAL";
        }
        return forType(type);
    }

    public ComputeRuntime forType(String type) {
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "DOCKER" -> dockerComputeRuntime;
            case "MOCK" -> mockComputeRuntime;
            default -> localProcessRuntime;
        };
    }

    public static RuntimeHandle handleOf(Instance instance) {
        return RuntimeHandle.builder()
                .instanceId(instance.getId())
                .containerId(instance.getContainerId())
                .pid(instance.getPid())
                .hostPort(instance.getHostPort())
                .runtimeType(instance.getRuntimeType())
                .build();
    }
}
