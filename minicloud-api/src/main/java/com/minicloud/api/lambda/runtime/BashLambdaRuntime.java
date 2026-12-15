package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/** Runs a shell script with {@code bash} (on Windows this needs Git Bash or WSL on the PATH). */
@Component
public class BashLambdaRuntime extends ProcessLambdaRuntime {

    @Override
    public boolean supports(String runtimeName) {
        return "BASH".equalsIgnoreCase(runtimeName);
    }

    @Override
    protected List<String> command(Path artifact, LambdaExecutionSpec spec) {
        // Forward slashes, so a Windows path also works for Git Bash.
        return List.of("bash", artifact.toAbsolutePath().toString().replace('\\', '/'));
    }
}
