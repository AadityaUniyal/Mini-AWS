package com.minicloud.api.docker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The parts of the Docker client that need no daemon. */
class DockerClientTest {

    @TempDir
    Path dir;

    @Test
    void aMissingClientIsReportedNotThrown() {
        DockerClient docker = new DockerClient(dir.resolve("no-such-docker").toString());

        DockerClient.Result result = docker.run(Duration.ofSeconds(5), "version");

        assertEquals(127, result.exitCode());
        assertFalse(result.ok());
        assertTrue(result.message().contains("Could not run"), result.message());
        assertFalse(docker.isAvailable());
        assertTrue(docker.serverVersion().isEmpty());
    }

    @Test
    void ensureImageFailsClearlyWithoutDocker() {
        DockerClient docker = new DockerClient(dir.resolve("no-such-docker").toString());

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> docker.ensureImage("alpine:3.20"));
        assertTrue(error.getMessage().contains("alpine:3.20"), error.getMessage());
    }

    @Test
    void aConfiguredBinaryWinsAndCommandsStartWithIt() {
        String configured = dir.resolve("docker").toString();
        DockerClient docker = new DockerClient(configured);

        assertEquals(configured, docker.binary());
        assertEquals(List.of(configured, "ps", "-q"), docker.command(List.of("ps", "-q")));
    }

    /** The Microsoft C runtime's rules: what docker.exe sees must be the argument we meant. */
    @Test
    void argumentsAreQuotedForTheWindowsCommandLine() {
        assertEquals("ps", DockerClient.quoteForWindows("ps"));
        assertEquals("\"\"", DockerClient.quoteForWindows(""));
        assertEquals("\"a b\"", DockerClient.quoteForWindows("a b"));
        assertEquals("\"echo \\\"hi there\\\"\"", DockerClient.quoteForWindows("echo \"hi there\""));
        assertEquals("\"C:\\a b\\\\\"", DockerClient.quoteForWindows("C:\\a b\\"), "a trailing backslash must not escape the closing quote");
        assertEquals("\"x \\\\\\\"y\"", DockerClient.quoteForWindows("x \\\"y"), "backslashes before a quote are doubled");
        assertEquals("C:\\no\\spaces", DockerClient.quoteForWindows("C:\\no\\spaces"));
    }

    /** Docker Desktop's credential helper sits next to docker.exe; pulls fail if it is not on PATH. */
    @Test
    void theClientsFolderComesFirstOnTheChildsPath() throws Exception {
        Path binary = Files.createFile(dir.resolve("docker"));
        DockerClient docker = new DockerClient(binary.toString());

        ProcessBuilder builder = docker.processBuilder(List.of("pull", "alpine"));

        assertEquals(List.of(binary.toString(), "pull", "alpine"), builder.command());
        String path = builder.environment().get("PATH");
        assertNotNull(path);
        assertTrue(path.startsWith(dir.toAbsolutePath() + File.pathSeparator) || path.equals(dir.toAbsolutePath().toString()), path);
    }
}
