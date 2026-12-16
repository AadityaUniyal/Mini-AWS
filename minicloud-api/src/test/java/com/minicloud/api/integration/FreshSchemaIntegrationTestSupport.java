package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Shared setup for tests that run against the real production schema: an empty H2
 * database built by Flyway, with Hibernate in {@code ddl-auto=validate} mode and the
 * real JWT security chain. Every subclass uses identical configuration, so Spring
 * boots one application context for all of them, on a database that starts empty.
 *
 * The older integration tests override {@code ddl-auto} with {@code create-drop}, so
 * they never exercise the migrations; these tests deliberately do not.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "java.awt.headless=true",
    "minicloud.system-tray.enabled=false",
    "minicloud.h2.tcp.enabled=false",
    "minicloud.execution.mode=LOCAL",
    // There is no built-in admin password any more; the tests choose one.
    "minicloud.admin.initial-password=admin123",
    // All requests come from 127.0.0.1; lift the per-IP limits so the suite is not throttled.
    "minicloud.rate-limit.api-requests-per-minute=100000",
    "minicloud.rate-limit.auth-requests-per-minute=1000",
    // A database name no other test uses, so the first boot always sees an empty schema.
    "spring.datasource.url=jdbc:h2:mem:fresh-schema;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa",
    "spring.datasource.password="
})
abstract class FreshSchemaIntegrationTestSupport {

    protected static final String ADMIN_ACCOUNT_ID = "123456789012";
    private static final long TASK_TIMEOUT_MS = 30_000;
    private static final Set<String> FINISHED = Set.of("COMPLETED", "FAILED", "CANCELLED");

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    /**
     * One JWT per server for the whole run. Keyed by the server's address: a subclass with its own
     * database boots its own context, where the other context's admin is an unknown user.
     */
    private static final Map<String, String> adminTokens = new java.util.concurrent.ConcurrentHashMap<>();

    /** Logs in as the admin that DataSeeder creates and returns JSON + bearer headers. */
    protected HttpHeaders loginAsSeededAdmin() throws Exception {
        String server = restTemplate.getRootUri();
        if (!adminTokens.containsKey(server)) {
            ResponseEntity<String> login = restTemplate.postForEntity("/api/v1/auth/login",
                    Map.of("username", "admin", "password", "admin123"), String.class);
            assertEquals(HttpStatus.OK, login.getStatusCode(), login.getBody());

            String token = json(login).path("data").path("token").asText();
            assertFalse(token.isBlank(), "Login response should carry data.token");
            adminTokens.put(server, token);
        }
        String token = adminTokens.get(server);

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    protected ResponseEntity<String> call(HttpMethod method, String path, Object body, HttpHeaders headers) {
        return restTemplate.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    protected JsonNode json(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody());
    }

    /** Asserts a 2xx status and returns the parsed body. */
    protected JsonNode ok(ResponseEntity<String> response) throws Exception {
        assertTrue(response.getStatusCode().is2xxSuccessful(),
                "Expected 2xx but got " + response.getStatusCode() + ": " + response.getBody());
        return json(response);
    }

    /** Follows a background task (GET /api/v1/tasks) until it finishes and returns it. */
    protected JsonNode waitForTaskToFinish(String taskId, HttpHeaders headers) throws Exception {
        long deadline = System.currentTimeMillis() + TASK_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (JsonNode task : ok(call(HttpMethod.GET, "/api/v1/tasks", null, headers)).path("data")) {
                if (taskId.equals(task.path("id").asText()) && FINISHED.contains(task.path("status").asText())) {
                    return task;
                }
            }
            Thread.sleep(250);
        }
        return fail("Task " + taskId + " did not finish within " + TASK_TIMEOUT_MS + " ms");
    }

    protected static void assertTaskCompleted(JsonNode task) {
        assertEquals("COMPLETED", task.path("status").asText(),
                "Task failed: " + task.path("errorDetails").asText());
    }

    /** Returns the element of a JSON array whose field equals the value, or null. */
    protected static JsonNode findBy(JsonNode array, String field, String value) {
        for (JsonNode node : array) {
            if (value.equals(node.path(field).asText())) {
                return node;
            }
        }
        return null;
    }

    /** Registers a new user, which gets an account of its own, and logs in as it. */
    protected HttpHeaders registerAndLogIn(String name) throws Exception {
        HttpHeaders json = new HttpHeaders();
        json.setContentType(MediaType.APPLICATION_JSON);
        assertEquals(HttpStatus.CREATED, call(HttpMethod.POST, "/api/v1/auth/register",
                Map.of("username", name, "password", "other-password-1", "email", name + "@example.test"), json).getStatusCode());
        String token = ok(call(HttpMethod.POST, "/api/v1/auth/login",
                Map.of("username", name, "password", "other-password-1"), json)).path("data").path("token").asText();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    protected static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
