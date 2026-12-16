package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/** Runs a Python script with the local interpreter ({@code python} on Windows, {@code python3} elsewhere). */
@Component
public class PythonLambdaRuntime extends ProcessLambdaRuntime {

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    @Override
    public boolean supports(String runtimeName) {
        return "PYTHON".equalsIgnoreCase(runtimeName) || runtimeName != null && runtimeName.toLowerCase().startsWith("python");
    }

    @Override
    protected List<String> command(Path artifact, LambdaExecutionSpec spec) {
        return List.of(WINDOWS ? "python" : "python3", artifact.toAbsolutePath().toString());
    }

    @Override
    protected String containerImage() {
        return "python:3.12-alpine";
    }

    @Override
    protected List<String> containerCommand(String fileName, LambdaExecutionSpec spec) {
        return List.of("python", "-u", TASK_DIR + "/" + fileName);
    }
}
