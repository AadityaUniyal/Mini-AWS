package com.minicloud.api.docker;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The one way MiniCloud talks to Docker: through the {@code docker} command-line client, which
 * keeps the commands exactly what a person would type and needs no SDK.
 *
 * <ul>
 *   <li>Finds the client even when it is not on the PATH (Docker Desktop on Windows installs it
 *       per user under {@code AppData\Local\Programs\DockerDesktop}).</li>
 *   <li>Runs every command with a timeout and reads stdout and stderr on their own threads, so a
 *       chatty command can never block on a full pipe.</li>
 *   <li>Remembers whether the daemon answers for a short while instead of asking on every call.</li>
 *   <li>Pulls an image the first time it is needed, once, even when many requests need it at once.</li>
 * </ul>
 */
@Slf4j
@Component
public class DockerClient {

    /** The result of one {@code docker} command. */
    public record Result(int exitCode, String stdout, String stderr, boolean timedOut) {
        public boolean ok() {
            return exitCode == 0 && !timedOut;
        }

        /** The first non-blank line of stdout, trimmed, or an empty string. */
        public String firstLine() {
            return stdout.lines().map(String::trim).filter(l -> !l.isEmpty()).findFirst().orElse("");
        }

        /** stderr if there is any, otherwise stdout: what to show when the command failed. */
        public String message() {
            String text = stderr.isBlank() ? stdout : stderr;
            return text.strip();
        }
    }

    private static final int MAX_OUTPUT_BYTES = 1024 * 1024;
    private static final Duration AVAILABILITY_TTL = Duration.ofSeconds(30);
    private static final Duration PULL_TIMEOUT = Duration.ofMinutes(10);

    private final String configuredBinary;
    private volatile String binary;
    private volatile Boolean available;
    private volatile long availableCheckedAt;
    private volatile Integer cpus;
    private final Map<String, ReentrantLock> pullLocks = new ConcurrentHashMap<>();

    public DockerClient(@Value("${minicloud.docker.binary:}") String configuredBinary) {
        this.configuredBinary = configuredBinary == null ? "" : configuredBinary.trim();
    }

    /** The docker executable to run: the configured one, one on the PATH, or a known install location. */
    public String binary() {
        String found = binary;
        if (found == null) {
            found = locate();
            binary = found;
        }
        return found;
    }

    private String locate() {
        if (!configuredBinary.isEmpty()) {
            return configuredBinary;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String exe = windows ? "docker.exe" : "docker";
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (!dir.isBlank() && Files.isExecutable(Path.of(dir.trim(), exe))) {
                    return Path.of(dir.trim(), exe).toString();
                }
            }
        }
        List<Path> candidates = new ArrayList<>();
        if (windows) {
            String local = System.getenv("LOCALAPPDATA");
            if (local != null) {
                candidates.add(Path.of(local, "Programs", "DockerDesktop", "resources", "bin", exe));
            }
            candidates.add(Path.of("C:\\Program Files\\Docker\\Docker\\resources\\bin", exe));
        } else {
            candidates.addAll(List.of(Path.of("/usr/local/bin/docker"), Path.of("/usr/bin/docker"),
                    Path.of("/opt/homebrew/bin/docker"),
                    Path.of(System.getProperty("user.home"), ".docker", "bin", "docker")));
        }
        return candidates.stream().filter(Files::isExecutable).findFirst().map(Path::toString).orElse("docker");
    }

    /** Whether the Docker daemon answers; cached for 30 seconds. */
    public boolean isAvailable() {
        Boolean cached = available;
        if (cached != null && System.currentTimeMillis() - availableCheckedAt < AVAILABILITY_TTL.toMillis()) {
            return cached;
        }
        boolean up = serverVersion().isPresent();
        if (cached == null || cached != up) {
            log.info(up ? "Docker is available ({})" : "Docker is not available (tried {})", binary());
        }
        available = up;
        availableCheckedAt = System.currentTimeMillis();
        return up;
    }

    /** The daemon's version, or empty when the client is missing or the daemon does not answer. */
    public Optional<String> serverVersion() {
        Result r = run(Duration.ofSeconds(10), "version", "--format", "{{.Server.Version}}");
        return r.ok() && !r.firstLine().isEmpty() ? Optional.of(r.firstLine()) : Optional.empty();
    }

    /** CPUs of the Docker host (the Docker Desktop VM on Windows and macOS); 1 when unknown. */
    public int cpuCount() {
        Integer cached = cpus;
        if (cached != null) {
            return cached;
        }
        Result r = run(Duration.ofSeconds(10), "info", "--format", "{{.NCPU}}");
        int n = 1;
        try {
            n = r.ok() ? Math.max(1, Integer.parseInt(r.firstLine().trim())) : 1;
        } catch (NumberFormatException ignored) {
            // keep 1
        }
        if (r.ok()) {
            cpus = n;
        }
        return n;
    }

    /**
     * A process builder for {@code docker args...}. The client's own folder goes first on PATH:
     * Docker Desktop keeps its credential helper ({@code docker-credential-desktop}) next to
     * {@code docker.exe}, and {@code docker pull} fails without it when that folder is not on PATH.
     */
    public ProcessBuilder processBuilder(List<String> args) {
        ProcessBuilder builder = new ProcessBuilder(command(args));
        Path folder = Path.of(binary()).toAbsolutePath().getParent();
        if (folder != null && Files.isDirectory(folder)) {
            Map<String, String> env = builder.environment();
            // Windows names it "Path"; the map's keys are case-insensitive there.
            String path = env.getOrDefault("PATH", "");
            env.put("PATH", path.isEmpty() ? folder.toString() : folder + File.pathSeparator + path);
        }
        return builder;
    }

    /** {@code [docker, args...]}, for callers that need to drive the process themselves (stdin). */
    public List<String> command(List<String> args) {
        List<String> cmd = new ArrayList<>(args.size() + 1);
        cmd.add(binary());
        for (String arg : args) {
            cmd.add(WINDOWS ? quoteForWindows(arg) : arg);
        }
        return cmd;
    }

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    /**
     * Quotes one argument the way the Microsoft C runtime (and so docker.exe) splits a command
     * line. Java's ProcessBuilder on Windows wraps an argument with spaces in quotes but does not
     * escape the quotes inside it, so {@code sh -c 'echo "a b"'} reached the container cut into
     * pieces. An argument Java sees already quoted is passed through as it is.
     */
    static String quoteForWindows(String arg) {
        if (!arg.isEmpty() && arg.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '"')) {
            return arg;
        }
        StringBuilder quoted = new StringBuilder("\"");
        int backslashes = 0;
        for (char c : arg.toCharArray()) {
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                quoted.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                quoted.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        // Backslashes before the closing quote are doubled so they do not escape it.
        quoted.append("\\".repeat(backslashes * 2)).append('"');
        return quoted.toString();
    }

    public Result run(Duration timeout, String... args) {
        return run(timeout, List.of(args));
    }

    /** Runs {@code docker args...}; never throws, a failure to start is exit code 127. */
    public Result run(Duration timeout, List<String> args) {
        Process process;
        try {
            process = processBuilder(args).start();
        } catch (IOException e) {
            return new Result(127, "", "Could not run " + binary() + ": " + e.getMessage(), false);
        }
        try {
            process.getOutputStream().close();
            Drain out = Drain.start(process.getInputStream());
            Drain err = Drain.start(process.getErrorStream());
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Result(124, out.text(), "docker " + String.join(" ", args.subList(0, Math.min(2, args.size())))
                        + " timed out after " + timeout.toSeconds() + " s", true);
            }
            return new Result(process.exitValue(), out.text(), err.text(), false);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new Result(130, "", "Interrupted", false);
        } catch (IOException e) {
            process.destroyForcibly();
            return new Result(1, "", e.getMessage(), false);
        }
    }

    /**
     * Makes sure {@code image} is present locally, pulling it the first time. Concurrent callers
     * wait for the one pull instead of starting their own.
     *
     * @throws IllegalStateException when the image cannot be pulled
     */
    public void ensureImage(String image) {
        if (run(Duration.ofSeconds(30), "image", "inspect", "--format", "{{.Id}}", image).ok()) {
            return;
        }
        ReentrantLock lock = pullLocks.computeIfAbsent(image, i -> new ReentrantLock());
        lock.lock();
        try {
            if (run(Duration.ofSeconds(30), "image", "inspect", "--format", "{{.Id}}", image).ok()) {
                return;
            }
            log.info("Pulling Docker image {} (first use)", image);
            Result pull = run(PULL_TIMEOUT, "pull", "--quiet", image);
            if (!pull.ok()) {
                throw new IllegalStateException("Could not pull Docker image " + image + ": " + pull.message());
            }
            log.info("Pulled Docker image {}", image);
        } finally {
            lock.unlock();
        }
    }

    /** Reads a stream to the end on a daemon thread, keeping at most 1 MiB of it. */
    private static final class Drain {
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private final Thread thread;

        private Drain(InputStream in) {
            thread = new Thread(() -> {
                byte[] buffer = new byte[8192];
                try (in) {
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        synchronized (kept) {
                            int room = MAX_OUTPUT_BYTES - kept.size();
                            if (room > 0) {
                                kept.write(buffer, 0, Math.min(room, n));
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // the process ended or was killed
                }
            }, "docker-output");
            thread.setDaemon(true);
        }

        static Drain start(InputStream in) {
            Drain drain = new Drain(in);
            drain.thread.start();
            return drain;
        }

        String text() throws InterruptedException {
            thread.join(5_000);
            synchronized (kept) {
                return kept.toString(StandardCharsets.UTF_8);
            }
        }
    }
}
