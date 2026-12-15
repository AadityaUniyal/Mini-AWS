package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/**
 * Runs Java code with the same {@code java} that runs MiniCloud:
 * a {@code .jar} with {@code java -jar}, a single {@code .java} source file directly
 * (Java 11+ compiles it in memory), or a compiled class with the handler as the main class.
 */
@Component
public class JavaLambdaRuntime extends ProcessLambdaRuntime {

    @Override
    public boolean supports(String runtimeName) {
        return "JAVA".equalsIgnoreCase(runtimeName) || runtimeName != null && runtimeName.toLowerCase().startsWith("java");
    }

    @Override
    protected List<String> command(Path artifact, LambdaExecutionSpec spec) {
        String java = ProcessHandle.current().info().command().orElse("java");
        String file = artifact.toAbsolutePath().toString();
        String name = artifact.getFileName().toString();
        if (name.endsWith(".jar")) {
            return List.of(java, "-jar", file);
        }
        if (name.endsWith(".java")) {
            return List.of(java, file);
        }
        String directory = artifact.toAbsolutePath().getParent().toString();
        if (name.endsWith(".class")) {
            return List.of(java, "-cp", directory, name.substring(0, name.length() - ".class".length()));
        }
        String mainClass = spec.getHandler() != null && !spec.getHandler().isBlank() ? spec.getHandler() : "Main";
        return List.of(java, "-cp", directory, mainClass);
    }
}
