package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end check of {@code POST /api/v1/compute/instances/launch}: real security
 * (JWT login as the seeded admin), Flyway-built schema, and the local process
 * runtime. The launch runs asynchronously, so the test follows the background task
 * until it finishes and then checks the instance through the public API.
 *
 * Uses the same configuration as {@link FreshDatabaseStartupIntegrationTest}, so
 * Spring reuses that application context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "java.awt.headless=true",
    "minicloud.system-tray.enabled=false",
    "minicloud.h2.tcp.enabled=false",
    "minicloud.execution.mode=LOCAL",
    "spring.datasource.url=jdbc:h2:mem:fresh-schema;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa",
    "spring.datasource.password="
})
class InstanceLaunchEndToEndIntegrationTest {

    private static final long TASK_TIMEOUT_MS = 30_000;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private HttpHeaders authHeaders;
    private String launchedInstanceId;

    @BeforeEach
    void logInAsSeededAdmin() throws Exception {
        ResponseEntity<String> login = restTemplate.postForEntity("/api/v1/auth/login",
                Map.of("username", "admin", "password", "admin123"), String.class);
        assertEquals(HttpStatus.OK, login.getStatusCode(), login.getBody());

        String token = objectMapper.readTree(login.getBody()).path("data").path("token").asText();
        assertFalse(token.isBlank(), "Login response should carry data.token");

        authHeaders = new HttpHeaders();
        authHeaders.setBearerAuth(token);
        authHeaders.setContentType(MediaType.APPLICATION_JSON);
    }

    @AfterEach
    void terminateLaunchedInstance() {
        if (launchedInstanceId != null) {
            restTemplate.exchange("/api/v1/compute/instances/" + launchedInstanceId,
                    HttpMethod.DELETE, new HttpEntity<>(authHeaders), String.class);
        }
    }

    @Test
    void launchedInstanceReachesRunning() throws Exception {
        String name = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, String> body = Map.of(
                "name", name,
                "type", "t2.micro",
                "command", longRunningCommand());

        ResponseEntity<String> launch = restTemplate.exchange("/api/v1/compute/instances/launch",
                HttpMethod.POST, new HttpEntity<>(body, authHeaders), String.class);
        assertEquals(HttpStatus.ACCEPTED, launch.getStatusCode(), launch.getBody());
        String taskId = objectMapper.readTree(launch.getBody()).path("data").path("id").asText();
        assertFalse(taskId.isBlank(), "Launch should return the background task");

        JsonNode task = waitForTaskToFinish(taskId);
        assertEquals("COMPLETED", task.path("status").asText(),
                "Launch task failed: " + task.path("errorDetails").asText());

        JsonNode instance = findInstanceByName(name);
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

    private JsonNode waitForTaskToFinish(String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + TASK_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            ResponseEntity<String> tasks = restTemplate.exchange("/api/v1/tasks",
                    HttpMethod.GET, new HttpEntity<>(authHeaders), String.class);
            assertEquals(HttpStatus.OK, tasks.getStatusCode(), tasks.getBody());
            for (JsonNode task : objectMapper.readTree(tasks.getBody()).path("data")) {
                if (taskId.equals(task.path("id").asText())) {
                    String status = task.path("status").asText();
                    if ("COMPLETED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status)) {
                        return task;
                    }
                }
            }
            Thread.sleep(250);
        }
        return fail("Launch task " + taskId + " did not finish within " + TASK_TIMEOUT_MS + " ms");
    }

    private JsonNode findInstanceByName(String name) throws Exception {
        ResponseEntity<String> list = restTemplate.exchange("/api/v1/compute/instances",
                HttpMethod.GET, new HttpEntity<>(authHeaders), String.class);
        assertEquals(HttpStatus.OK, list.getStatusCode(), list.getBody());
        for (JsonNode instance : objectMapper.readTree(list.getBody()).path("data")) {
            if (name.equals(instance.path("name").asText())) {
                return instance;
            }
        }
        return null;
    }
}
