package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end check of {@code POST /api/v1/compute/instances/launch}: real security
 * (JWT login as the seeded admin), Flyway-built schema, and the local process
 * runtime. The launch runs asynchronously, so the test follows the background task
 * until it finishes and then checks the instance through the public API.
 */
class InstanceLaunchEndToEndIntegrationTest extends FreshSchemaIntegrationTestSupport {

    private HttpHeaders authHeaders;
    private String launchedInstanceId;

    @BeforeEach
    void logIn() throws Exception {
        authHeaders = loginAsSeededAdmin();
    }

    @AfterEach
    void terminateLaunchedInstance() {
        if (launchedInstanceId != null) {
            call(HttpMethod.DELETE, "/api/v1/compute/instances/" + launchedInstanceId, null, authHeaders);
        }
    }

    @Test
    void launchedInstanceReachesRunning() throws Exception {
        String name = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, String> body = Map.of(
                "name", name,
                "type", "t2.micro",
                "command", longRunningCommand());

        ResponseEntity<String> launch = call(HttpMethod.POST, "/api/v1/compute/instances/launch", body, authHeaders);
        assertEquals(HttpStatus.ACCEPTED, launch.getStatusCode(), launch.getBody());
        String taskId = json(launch).path("data").path("id").asText();
        assertFalse(taskId.isBlank(), "Launch should return the background task");

        assertTaskCompleted(waitForTaskToFinish(taskId, authHeaders));

        JsonNode instances = ok(call(HttpMethod.GET, "/api/v1/compute/instances", null, authHeaders)).path("data");
        JsonNode instance = findBy(instances, "name", name);
        assertNotNull(instance, "GET /api/v1/compute/instances should list the launched instance");
        launchedInstanceId = instance.path("id").asText();
        assertEquals("RUNNING", instance.path("state").asText());
        assertTrue(instance.path("pid").asLong() > 0, "A running instance should have a process id");
        assertFalse(instance.path("privateIp").asText().isBlank(), "A private IP should be assigned");
    }

    /** A command the sanitizer accepts that keeps the local process alive on Windows and POSIX. */
    private static String longRunningCommand() {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        return windows ? "ping -n 60 127.0.0.1" : "sleep 60";
    }
}
