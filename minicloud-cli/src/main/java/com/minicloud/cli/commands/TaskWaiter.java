package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.http.ApiClient;
import com.minicloud.cli.http.ApiResponse;

import java.time.Duration;
import java.util.Set;

/**
 * Long operations (instance launch, uploads, RDS creation) return a background task
 * straight away. This polls {@code GET /api/v1/tasks} until that task finishes.
 */
final class TaskWaiter {

    private static final Set<String> FINISHED = Set.of("COMPLETED", "FAILED", "CANCELLED");
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);

    private TaskWaiter() {
    }

    /** Waits for the task and returns it once it has finished, whatever the outcome. */
    static JsonNode waitFor(ApiClient api, String taskId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            ApiResponse response = api.get("/api/v1/tasks");
            if (!response.isSuccess()) {
                throw new CliException("Could not read task status (HTTP " + response.status() + "): " + response.errorMessage());
            }
            for (JsonNode task : response.data()) {
                if (taskId.equals(task.path("id").asText()) && FINISHED.contains(task.path("status").asText())) {
                    return task;
                }
            }
            sleep();
        }
        throw new CliException("Task " + taskId + " is still running after " + timeout.toSeconds()
                + "s. Check it later with: minicloud watch tasks");
    }

    /** Waits and fails the command unless the task completed. */
    static JsonNode waitForSuccess(ApiClient api, String taskId, Duration timeout, String action) {
        JsonNode task = waitFor(api, taskId, timeout);
        if (!"COMPLETED".equals(task.path("status").asText())) {
            String details = task.path("errorDetails").asText("");
            throw new CliException(action + " " + task.path("status").asText().toLowerCase()
                    + (details.isBlank() ? "" : ": " + details));
        }
        return task;
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_INTERVAL.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CliException("Interrupted while waiting for the task");
        }
    }
}
