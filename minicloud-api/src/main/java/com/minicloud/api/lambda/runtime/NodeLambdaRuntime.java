package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/** Runs a JavaScript file with the local {@code node}. */
@Component
public class NodeLambdaRuntime extends ProcessLambdaRuntime {

    @Override
    public boolean supports(String runtimeName) {
        return "NODE".equalsIgnoreCase(runtimeName) || runtimeName != null && runtimeName.toLowerCase().startsWith("node");
    }

    @Override
    protected List<String> command(Path artifact, LambdaExecutionSpec spec) {
        return List.of("node", artifact.toAbsolutePath().toString());
    }

    @Override
    protected String containerImage() {
        return "node:20-alpine";
    }

    @Override
    protected List<String> containerCommand(String fileName, LambdaExecutionSpec spec) {
        return List.of("node", TASK_DIR + "/" + fileName);
    }
}
