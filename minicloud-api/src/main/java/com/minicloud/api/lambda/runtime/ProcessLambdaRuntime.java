package com.minicloud.api.lambda.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Runs a function as a child process: the payload goes to stdin, and stdout, stderr and the
 * exit code come back. Subclasses only say which command to run.
 *
 * <p>stdout and stderr are read on their own threads while the process runs. Reading them only
 * after it exits would deadlock as soon as a function printed more than the OS pipe buffer
 * (about 64 KB): the function would block on its write and be killed at the timeout.
 */
public abstract class ProcessLambdaRuntime implements LambdaRuntime {

    static final int DEFAULT_TIMEOUT_SEC = 30;

    /** Blocking pipe reads get their own daemon threads, not the shared ForkJoin pool. */
    private static final ExecutorService PIPE_READERS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "lambda-pipe-reader");
        thread.setDaemon(true);
        return thread;
    });

    /** The command line that runs {@code artifact}. */
    protected abstract List<String> command(Path artifact, LambdaExecutionSpec spec);

    /** Whether the function's code file must exist before running (true for interpreters). */
    protected boolean needsArtifact() {
        return true;
    }

    @Override
    public LambdaExecutionResult execute(LambdaExecutionSpec spec) {
        long start = System.currentTimeMillis();
        Path artifact = spec.getArtifactPath();
        if (needsArtifact() && (artifact == null || !Files.exists(artifact))) {
            return failure(1, "Function code not found: " + artifact, start);
        }

        ProcessBuilder builder = new ProcessBuilder(command(artifact, spec));
        if (artifact != null && artifact.toAbsolutePath().getParent() != null && Files.exists(artifact)) {
            builder.directory(artifact.toAbsolutePath().getParent().toFile());
        }
        if (spec.getEnvironmentVars() != null) {
            builder.environment().putAll(spec.getEnvironmentVars());
        }

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return failure(127, "Could not start " + builder.command().get(0) + ": " + e.getMessage(), start);
        }

        CompletableFuture<String> stdout = readAsync(process.getInputStream());
        CompletableFuture<String> stderr = readAsync(process.getErrorStream());
        try {
            try (OutputStream stdin = process.getOutputStream()) {
                if (spec.getPayload() != null && !spec.getPayload().isBlank()) {
                    stdin.write(spec.getPayload().getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // The function exited without reading its input; its exit code says what happened.
            }

            int timeout = spec.getTimeoutSec() > 0 ? spec.getTimeoutSec() : DEFAULT_TIMEOUT_SEC;
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return LambdaExecutionResult.builder()
                        .timedOut(true)
                        .exitCode(124)
                        .stdout(stdout.getNow(""))
                        .stderr("Function execution timed out after " + timeout + " seconds")
                        .durationMs(System.currentTimeMillis() - start)
                        .build();
            }
            return LambdaExecutionResult.builder()
                    .exitCode(process.exitValue())
                    .stdout(stdout.get(5, TimeUnit.SECONDS))
                    .stderr(stderr.get(5, TimeUnit.SECONDS))
                    .durationMs(System.currentTimeMillis() - start)
                    .build();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return failure(1, "Interrupted while waiting for the function", start);
        } catch (Exception e) {
            process.destroyForcibly();
            return failure(1, "Execution error: " + e.getMessage(), start);
        }
    }

    private static CompletableFuture<String> readAsync(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, PIPE_READERS);
    }

    private static LambdaExecutionResult failure(int exitCode, String message, long start) {
        return LambdaExecutionResult.builder()
                .exitCode(exitCode)
                .stdout("")
                .stderr(message)
                .durationMs(System.currentTimeMillis() - start)
                .build();
    }
}
