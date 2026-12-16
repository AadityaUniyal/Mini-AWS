package com.minicloud.api.compute.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** {@code exec} reads output while the command runs, so large output neither hangs nor eats memory. */
class LocalProcessRuntimeExecTest {

    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");
    // In the working directory: the command sanitizer refuses backslashes, so no absolute Windows path.
    private final Path big = Path.of("exec-output-test-" + ProcessHandle.current().pid() + ".txt");

    @AfterEach
    void cleanUp() throws Exception {
        Files.deleteIfExists(big);
    }

    @Test
    void outputLargerThanThePipeBufferIsReadAndCapped() throws Exception {
        Files.writeString(big, "x".repeat(400_000));
        CommandResult result = new LocalProcessRuntime().exec(RuntimeHandle.builder().build(),
                CommandSpec.builder().command((WINDOWS ? "type " : "cat ") + big.getFileName())
                        .timeoutSeconds(20).maxOutputBytes(64 * 1024).build());

        assertFalse(result.isTimedOut(), "a full pipe used to block the command until the timeout");
        assertEquals(0, result.getExitCode(), result.getStderr());
        assertTrue(result.getStdout().startsWith("x".repeat(64 * 1024)));
        assertTrue(result.getStdout().endsWith("[output truncated after 65536 bytes]"), "truncation is reported");
        assertTrue(result.getStdout().length() < 70_000);
    }

    @Test
    void smallOutputAndExitCodesComeThroughUnchanged() {
        CommandResult ok = new LocalProcessRuntime().exec(RuntimeHandle.builder().build(),
                CommandSpec.builder().command("echo hello").timeoutSeconds(20).build());
        assertEquals(0, ok.getExitCode());
        assertEquals("hello", ok.getStdout().trim());

        CommandResult missing = new LocalProcessRuntime().exec(RuntimeHandle.builder().build(),
                CommandSpec.builder().command((WINDOWS ? "type " : "cat ") + "no-such-file-here.txt").timeoutSeconds(20).build());
        assertNotEquals(0, missing.getExitCode());
        assertFalse(missing.getStderr().isBlank());
    }
}
