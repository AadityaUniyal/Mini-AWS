package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the function's handler as a shell command inside a throw-away {@code alpine} container,
 * with memory, CPU and process limits and a read-only file system. The function's code file,
 * if there is one, is mounted read-only at {@code /app/script}. With no handler the
 * container just echoes the payload ({@code cat}).
 */
@Component
public class DockerLambdaRuntime extends ProcessLambdaRuntime {

    @Override
    public boolean supports(String runtimeName) {
        return "DOCKER".equalsIgnoreCase(runtimeName);
    }

    @Override
    protected boolean needsArtifact() {
        return false;
    }

    @Override
    protected List<String> command(Path artifact, LambdaExecutionSpec spec) {
        String containerName = "minicloud-fn-" + (spec.getFunctionId() != null
                ? spec.getFunctionId().toString().substring(0, 8) : Long.toHexString(System.nanoTime()));
        List<String> cmd = new ArrayList<>(List.of("docker", "run", "--rm", "-i", "--name", containerName,
                "--memory=" + Math.max(spec.getMemoryMb(), 128) + "m", "--cpus=1", "--pids-limit=50",
                "--read-only", "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m"));
        if (artifact != null && Files.exists(artifact)) {
            cmd.add("-v");
            cmd.add(artifact.toAbsolutePath() + ":/app/script:ro");
        }
        cmd.addAll(List.of("alpine", "sh", "-c", spec.getHandler() != null && !spec.getHandler().isBlank()
                ? spec.getHandler() : "cat"));
        return cmd;
    }
}
