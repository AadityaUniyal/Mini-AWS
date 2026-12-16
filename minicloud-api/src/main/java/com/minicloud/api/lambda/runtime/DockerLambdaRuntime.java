package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The DOCKER runtime: runs the function's handler as a shell command inside a throw-away
 * {@code alpine} container, with the same limits as every isolated function (see
 * {@link ProcessLambdaRuntime}). The function's code file, if there is one, is mounted read-only
 * at {@code /app/script}. With no handler the container just echoes the payload ({@code cat}).
 */
@Component
public class DockerLambdaRuntime extends ProcessLambdaRuntime {

    static final String IMAGE = "alpine:3.20";

    @Override
    public boolean supports(String runtimeName) {
        return "DOCKER".equalsIgnoreCase(runtimeName);
    }

    @Override
    protected boolean needsArtifact() {
        return false;
    }

    @Override
    protected boolean alwaysContainer() {
        return true;
    }

    @Override
    protected String containerImage() {
        return IMAGE;
    }

    @Override
    protected List<String> mountArgs(Path artifact) {
        if (artifact == null || !Files.exists(artifact)) {
            return List.of();
        }
        return List.of("--mount", "type=bind,source=" + artifact.toAbsolutePath() + ",target=/app/script,readonly");
    }

    @Override
    protected List<String> containerCommand(String fileName, LambdaExecutionSpec spec) {
        return List.of("sh", "-c", spec.getHandler() != null && !spec.getHandler().isBlank() ? spec.getHandler() : "cat");
    }

    /** Never used: this runtime always runs in a container. */
    @Override
    protected List<String> command(Path artifact, LambdaExecutionSpec spec) {
        throw new UnsupportedOperationException("The DOCKER runtime only runs in a container");
    }
}
