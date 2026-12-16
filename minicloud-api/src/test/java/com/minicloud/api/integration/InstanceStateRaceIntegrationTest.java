package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import com.minicloud.api.compute.runtime.LaunchSpec;
import com.minicloud.api.compute.runtime.LocalProcessRuntime;
import org.mockito.Mockito;
import org.springframework.boot.test.mock.mockito.SpyBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Many start requests for one stopped instance at the same moment must start exactly one
 * process. Each losing request is told so (409) or, if it arrives after the winner finished,
 * sees an already running instance; none may launch a second, untracked process.
 *
 * <p>The tests run on the local-process runtime; a spy on it counts the launches. Counting
 * child processes instead was flaky: other parts of the server briefly start processes too.
 */
class InstanceStateRaceIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @SpyBean
    LocalProcessRuntime runtime;

    private static final int RACERS = 8;

    private HttpHeaders admin;
    private String instanceId;

    @AfterEach
    void terminate() {
        if (instanceId != null) {
            call(HttpMethod.DELETE, "/api/v1/compute/instances/" + instanceId, null, admin);
        }
    }

    @Test
    void concurrentStartsLaunchOneProcess() throws Exception {
        admin = loginAsSeededAdmin();
        instanceId = launchAndStop();
        Mockito.clearInvocations(runtime);

        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(RACERS);
        List<Future<ResponseEntity<String>>> results = new ArrayList<>();
        try {
            for (int i = 0; i < RACERS; i++) {
                Callable<ResponseEntity<String>> start = () -> {
                    go.await();
                    return call(HttpMethod.POST, "/api/v1/compute/instances/" + instanceId + "/start", null, admin);
                };
                results.add(pool.submit(start));
            }
            go.countDown();
            int started = 0;
            for (Future<ResponseEntity<String>> result : results) {
                ResponseEntity<String> response = result.get();
                HttpStatus status = HttpStatus.valueOf(response.getStatusCode().value());
                assertTrue(status == HttpStatus.OK || status == HttpStatus.CONFLICT, status + ": " + response.getBody());
                if (status == HttpStatus.OK) {
                    started++;
                }
            }
            assertTrue(started >= 1, "at least the winning request succeeds");
        } finally {
            pool.shutdownNow();
        }

        JsonNode instance = ok(call(HttpMethod.GET, "/api/v1/compute/instances/" + instanceId, null, admin)).path("data");
        assertEquals("RUNNING", instance.path("state").asText());
        long launches = Mockito.mockingDetails(runtime).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("launch"))
                .filter(call -> instanceId.equals(((LaunchSpec) call.getArgument(0)).getInstanceId().toString()))
                .count();
        assertEquals(1, launches, "exactly one process was started for " + RACERS + " requests");
    }

    @Test
    void stoppingAStoppedInstanceChangesNothing() throws Exception {
        admin = loginAsSeededAdmin();
        instanceId = launchAndStop();
        ResponseEntity<String> again = call(HttpMethod.POST, "/api/v1/compute/instances/" + instanceId + "/stop", null, admin);
        assertEquals("STOPPED", ok(again).path("data").path("state").asText());
    }

    @Test
    void anUnknownInstanceIsNotFound() throws Exception {
        admin = loginAsSeededAdmin();
        ResponseEntity<String> response = call(HttpMethod.POST,
                "/api/v1/compute/instances/" + UUID.randomUUID() + "/start", null, admin);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode(), response.getBody());
    }

    private String launchAndStop() throws Exception {
        String name = "race-" + UUID.randomUUID().toString().substring(0, 8);
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        ResponseEntity<String> launch = call(HttpMethod.POST, "/api/v1/compute/instances/launch",
                Map.of("name", name, "type", "t2.micro", "command", windows ? "ping -n 120 127.0.0.1" : "sleep 120"), admin);
        assertEquals(HttpStatus.ACCEPTED, launch.getStatusCode(), launch.getBody());
        assertTaskCompleted(waitForTaskToFinish(json(launch).path("data").path("id").asText(), admin));

        JsonNode instance = findBy(ok(call(HttpMethod.GET, "/api/v1/compute/instances", null, admin)).path("data"), "name", name);
        assertNotNull(instance);
        String id = instance.path("id").asText();
        ResponseEntity<String> stopped = call(HttpMethod.POST, "/api/v1/compute/instances/" + id + "/stop", null, admin);
        assertEquals("STOPPED", ok(stopped).path("data").path("state").asText());
        return id;
    }
}
