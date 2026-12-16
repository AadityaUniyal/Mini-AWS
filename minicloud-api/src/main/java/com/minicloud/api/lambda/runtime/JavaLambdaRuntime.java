package com.minicloud.api.lambda.runtime;

import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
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

    /** A JDK, not a JRE: a single .java file is compiled in memory when it runs. */
    @Override
    protected String containerImage() {
        return "eclipse-temurin:17-jdk-alpine";
    }

    /** The JVM and its in-memory compiler need more than the 128 MB default. */
    @Override
    protected int minimumMemoryMb() {
        return 256;
    }

    @Override
    protected List<String> containerCommand(String fileName, LambdaExecutionSpec spec) {
        String file = TASK_DIR + "/" + fileName;
        List<String> jvm = List.of("java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xshare:auto");
        List<String> cmd = new ArrayList<>(jvm);
        if (fileName.endsWith(".jar")) {
            cmd.addAll(List.of("-jar", file));
        } else if (fileName.endsWith(".java")) {
            cmd.add(file);
        } else if (fileName.endsWith(".class")) {
            cmd.addAll(List.of("-cp", TASK_DIR, fileName.substring(0, fileName.length() - ".class".length())));
        } else {
            cmd.addAll(List.of("-cp", TASK_DIR, spec.getHandler() != null && !spec.getHandler().isBlank() ? spec.getHandler() : "Main"));
        }
        return cmd;
    }
}
