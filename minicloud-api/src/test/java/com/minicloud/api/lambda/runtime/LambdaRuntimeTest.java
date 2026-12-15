package com.minicloud.api.lambda.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The runtimes, run for real. Java functions are single-file sources started with the JDK
 * that runs the tests, so these work on every machine without Python or Node installed.
 */
class LambdaRuntimeTest {

    private final LambdaRuntimeFactory factory = new LambdaRuntimeFactory(List.of(
            new PythonLambdaRuntime(), new NodeLambdaRuntime(), new JavaLambdaRuntime(),
            new BashLambdaRuntime(), new DockerLambdaRuntime()));

    @TempDir
    Path dir;

    @Test
    void onlyRuntimesThatCanRunAreOffered() {
        assertEquals(List.of("JAVA", "NODE", "PYTHON", "BASH", "DOCKER"), factory.supportedRuntimes());
        assertInstanceOf(BashLambdaRuntime.class, factory.getRuntime("bash"));
        assertInstanceOf(PythonLambdaRuntime.class, factory.getRuntime("python3.11"));
        assertInstanceOf(NodeLambdaRuntime.class, factory.getRuntime("nodejs20.x"));
    }

    @Test
    void anUnsupportedRuntimeIsAnErrorNotPython() {
        for (String name : new String[]{"RUBY", "GO", "DOTNET", "cobol"}) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> factory.getRuntime(name));
            assertTrue(error.getMessage().contains("not supported"), error.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> factory.getRuntime(null));
    }

    @Test
    void stdinExitCodeAndStdoutPassThrough() throws Exception {
        LambdaExecutionResult result = runJava("""
                public class Echo {
                    public static void main(String[] args) throws Exception {
                        String input = new String(System.in.readAllBytes());
                        System.out.print("got " + input);
                        System.err.print("to stderr");
                        System.exit(3);
                    }
                }
                """, "{\"k\":1}", 30);

        assertEquals(3, result.getExitCode(), result::toString);
        assertEquals("got {\"k\":1}", result.getStdout());
        assertEquals("to stderr", result.getStderr());
        assertFalse(result.isSuccess());
    }

    @Test
    void largeOutputDoesNotDeadlock() throws Exception {
        // 2 MB is far beyond any pipe buffer: reading only after exit would hang until the timeout.
        long started = System.nanoTime();
        LambdaExecutionResult result = runJava("""
                public class Big {
                    public static void main(String[] args) {
                        System.out.print("x".repeat(2_000_000));
                        System.err.print("y".repeat(500_000));
                    }
                }
                """, null, 20);

        assertEquals(0, result.getExitCode(), result.getStderr());
        assertFalse(result.isTimedOut());
        assertEquals(2_000_000, result.getStdout().length());
        assertEquals(500_000, result.getStderr().length());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 20);
    }

    @Test
    void aFunctionThatRunsTooLongIsKilled() throws Exception {
        LambdaExecutionResult result = runJava("""
                public class Slow {
                    public static void main(String[] args) throws Exception {
                        Thread.sleep(60_000);
                    }
                }
                """, null, 2);

        assertTrue(result.isTimedOut());
        assertEquals(124, result.getExitCode());
    }

    @Test
    void missingCodeIsReportedNotRun() {
        LambdaExecutionResult result = new JavaLambdaRuntime().execute(
                LambdaExecutionSpec.builder().artifactPath(dir.resolve("Nope.java")).build());
        assertEquals(1, result.getExitCode());
        assertTrue(result.getStderr().contains("not found"), result.getStderr());
    }

    @Test
    void bashRunsShellScripts() throws Exception {
        assumeTrue(bashWorks(), "bash is not available on this machine");
        Path script = Files.writeString(dir.resolve("hello.sh"), "input=$(cat)\necho \"bash got $input\"\nexit 5\n");

        LambdaExecutionResult result = new BashLambdaRuntime().execute(LambdaExecutionSpec.builder()
                .artifactPath(script).payload("ping").timeoutSec(30).build());

        assertEquals(5, result.getExitCode(), result::toString);
        assertEquals("bash got ping", result.getStdout().trim());
    }

    private LambdaExecutionResult runJava(String source, String payload, int timeoutSec) throws Exception {
        String className = source.substring(source.indexOf("class ") + 6, source.indexOf(" {")).trim();
        Path file = Files.writeString(dir.resolve(className + ".java"), source);
        return factory.getRuntime("JAVA").execute(LambdaExecutionSpec.builder()
                .artifactPath(file).payload(payload).timeoutSec(timeoutSec).build());
    }

    private static boolean bashWorks() {
        try {
            Process probe = new ProcessBuilder("bash", "-c", "echo ok").redirectErrorStream(true).start();
            String out = new String(probe.getInputStream().readAllBytes()).trim();
            return probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0 && out.equals("ok");
        } catch (Exception e) {
            return false;
        }
    }
}
