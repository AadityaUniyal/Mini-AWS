package com.minicloud.api.lambda.runtime;

import com.minicloud.api.docker.DockerClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Functions run in containers against a real Docker daemon. The DOCKER runtime's alpine image
 * is pulled when missing; the language images (python, node, bash, eclipse-temurin) are used
 * only if already present, so a test run never downloads hundreds of megabytes unasked. CI
 * pulls them first, so there every test here runs.
 */
@EnabledIf("dockerIsAvailable")
class LambdaContainerTest {

    private static final DockerClient DOCKER = new DockerClient("");
    private static final LambdaIsolation CONTAINERS = new LambdaIsolation(DOCKER, "DOCKER");

    static boolean dockerIsAvailable() {
        return DOCKER.isAvailable();
    }

    @TempDir
    Path dir;

    private static <T extends ProcessLambdaRuntime> T isolated(T runtime) {
        runtime.setIsolation(CONTAINERS);
        return runtime;
    }

    private static void assumeImage(String image) {
        assumeTrue(DOCKER.run(Duration.ofSeconds(20), "image", "inspect", image).ok(),
                image + " is not pulled; run: docker pull " + image);
    }

    private LambdaExecutionResult run(ProcessLambdaRuntime runtime, String file, String code, String payload) throws Exception {
        Path artifact = Files.writeString(dir.resolve(file), code);
        return runtime.execute(LambdaExecutionSpec.builder()
                .functionId(UUID.randomUUID())
                .functionName(file)
                .artifactPath(artifact)
                .payload(payload)
                .environmentVars(Map.of("STAGE", "test"))
                .memoryMb(128)
                .timeoutSec(60)
                .build());
    }

    @Test
    void theDockerRuntimeIsSandboxed() {
        LambdaExecutionResult result = isolated(new DockerLambdaRuntime()).execute(LambdaExecutionSpec.builder()
                .functionId(UUID.randomUUID())
                .handler("cat; echo; id -u; grep CapEff /proc/self/status; ls /sys/class/net; "
                        + "touch /x 2>/dev/null || echo read-only-root; touch /tmp/ok && echo tmp-writable; echo stage=$STAGE")
                .payload("{\"hello\":1}")
                .environmentVars(Map.of("STAGE", "test", "not a name", "ignored"))
                .memoryMb(64)
                .timeoutSec(60)
                .build());

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertEquals(LambdaIsolation.CONTAINER, result.getIsolation());
        String out = result.getStdout();
        assertTrue(out.startsWith("{\"hello\":1}"), "the payload arrives on stdin: " + out);
        assertTrue(out.contains("CapEff:\t0000000000000000"), out);
        assertFalse(out.lines().anyMatch(l -> l.startsWith("eth")), "no network interface but lo: " + out);
        assertTrue(out.contains("read-only-root"), out);
        assertTrue(out.contains("tmp-writable"), out);
        assertTrue(out.contains("stage=test"), out);
    }

    @Test
    void aTimedOutContainerIsRemoved() {
        UUID functionId = UUID.randomUUID();
        LambdaExecutionResult result = isolated(new DockerLambdaRuntime()).execute(LambdaExecutionSpec.builder()
                .functionId(functionId)
                .handler("sleep 60")
                .timeoutSec(3)
                .build());

        assertTrue(result.isTimedOut());
        assertEquals(124, result.getExitCode());
        DockerClient.Result left = DOCKER.run(Duration.ofSeconds(20), "ps", "-aq", "--filter", "label=minicloud.function=" + functionId);
        assertTrue(left.ok(), left.message());
        assertEquals("", left.stdout().trim(), "the container is gone after the timeout");
    }

    @Test
    void theCodeFolderIsMountedReadOnly() throws Exception {
        LambdaExecutionResult result = isolated(new DockerLambdaRuntime()).execute(LambdaExecutionSpec.builder()
                .functionId(UUID.randomUUID())
                .artifactPath(Files.writeString(dir.resolve("script.sh"), "echo from-script\n"))
                .handler("sh /app/script; echo x > /app/script 2>/dev/null || echo code-is-read-only")
                .timeoutSec(60)
                .build());

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertTrue(result.getStdout().contains("from-script"), result.getStdout());
        assertTrue(result.getStdout().contains("code-is-read-only"), result.getStdout());
    }

    @Test
    void pythonRunsInItsImage() throws Exception {
        assumeImage("python:3.12-alpine");
        LambdaExecutionResult result = run(isolated(new PythonLambdaRuntime()), "handler.py",
                "import os, sys, platform\nprint(sys.stdin.read().upper(), os.environ['STAGE'], platform.python_version())\n", "ping");

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertEquals(LambdaIsolation.CONTAINER, result.getIsolation());
        assertTrue(result.getStdout().startsWith("PING test 3.12."), result.getStdout());
    }

    @Test
    void nodeRunsInItsImage() throws Exception {
        assumeImage("node:20-alpine");
        LambdaExecutionResult result = run(isolated(new NodeLambdaRuntime()), "index.js",
                "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>console.log(s+' '+process.env.STAGE+' '+process.version));\n",
                "ping");

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertTrue(result.getStdout().startsWith("ping test v20."), result.getStdout());
    }

    @Test
    void bashRunsInItsImage() throws Exception {
        assumeImage("bash:5.2");
        LambdaExecutionResult result = run(isolated(new BashLambdaRuntime()), "handler.sh",
                "read -r line; echo \"$line $STAGE ${BASH_VERSINFO[0]}\"\n", "ping\n");

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertEquals("ping test 5", result.getStdout().trim());
    }

    @Test
    void aJavaSourceFileRunsInTheJdkImage() throws Exception {
        assumeImage("eclipse-temurin:17-jdk-alpine");
        LambdaExecutionResult result = run(isolated(new JavaLambdaRuntime()), "Handler.java", """
                public class Handler {
                    public static void main(String[] args) throws Exception {
                        String in = new String(System.in.readAllBytes()).trim();
                        System.out.println(in + " " + System.getenv("STAGE") + " " + Runtime.version().feature());
                    }
                }
                """, "ping");

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertEquals("ping test 17", result.getStdout().trim());
    }
}
