package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.api.compute.InstanceHealthMonitor;
import com.minicloud.api.docker.DockerClient;
import com.minicloud.api.domain.AutoScalingGroup;
import com.minicloud.api.domain.Function;
import com.minicloud.api.domain.FunctionRepository;
import com.minicloud.api.domain.Instance;
import com.minicloud.api.domain.InstanceRepository;
import com.minicloud.api.domain.InstanceState;
import com.minicloud.api.lambda.LambdaExecutionService;
import com.minicloud.api.monitoring.AutoScalingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Docker runtime against a real Docker daemon: instances are alpine containers sized by
 * their instance type, stop and start keep the container, terminate removes it, Chaos Monkey
 * {@code docker kill}s one and the group replaces it, and a DOCKER function runs sandboxed.
 * Runs wherever the daemon answers (GitHub's ubuntu runners have one); skipped elsewhere.
 */
@EnabledIf("dockerIsAvailable")
@TestPropertySource(properties = {
    "minicloud.execution.mode=DOCKER",
    "minicloud.lambda.isolation=DOCKER",
    // Its own database: this context boots next to the shared one and must not fill its schema.
    "spring.datasource.url=jdbc:h2:mem:docker-runtime;DB_CLOSE_DELAY=-1"
})
class DockerRuntimeIntegrationTest extends FreshSchemaIntegrationTestSupport {

    static boolean dockerIsAvailable() {
        return new DockerClient("").isAvailable();
    }

    @Autowired
    DockerClient docker;

    @Autowired
    InstanceRepository instanceRepository;

    @Autowired
    InstanceHealthMonitor healthMonitor;

    @Autowired
    AutoScalingService autoScalingService;

    @Autowired
    FunctionRepository functionRepository;

    @Autowired
    LambdaExecutionService lambdaExecutionService;

    private HttpHeaders admin;
    private final List<String> instancesToTerminate = new ArrayList<>();
    private final List<String> groupsToDelete = new ArrayList<>();

    @BeforeEach
    void login() throws Exception {
        admin = loginAsSeededAdmin();
    }

    @AfterEach
    void cleanUp() {
        for (String group : groupsToDelete) {
            call(HttpMethod.DELETE, "/api/v1/autoscaling/groups/" + group, null, admin);
        }
        for (String id : instancesToTerminate) {
            call(HttpMethod.DELETE, "/api/v1/compute/instances/" + id, null, admin);
        }
    }

    private JsonNode launch(HttpHeaders who, Map<String, Object> body) throws Exception {
        String taskId = ok(call(HttpMethod.POST, "/api/v1/compute/instances/launch", body, who)).path("data").path("id").asText();
        assertTaskCompleted(waitForTaskToFinish(taskId, who));
        JsonNode instance = findBy(ok(call(HttpMethod.GET, "/api/v1/compute/instances", null, who)).path("data"),
                "name", (String) body.get("name"));
        assertNotNull(instance, "the launched instance is listed");
        instancesToTerminate.add(instance.path("id").asText());
        return instance;
    }

    private String inspect(String containerId, String format) {
        DockerClient.Result result = docker.run(Duration.ofSeconds(20), "inspect", "--format", format, containerId);
        assertTrue(result.ok(), result.message());
        return result.firstLine();
    }

    private boolean containerExists(String containerId) {
        return docker.run(Duration.ofSeconds(20), "inspect", containerId).ok();
    }

    private JsonNode exec(String instanceId, String command) throws Exception {
        return ok(call(HttpMethod.POST, "/api/v1/compute/instances/" + instanceId + "/exec",
                Map.of("command", command, "timeoutSeconds", 20), admin)).path("data");
    }

    @Test
    void anInstanceIsAContainerSizedByItsTypeWithItsPortPublished() throws Exception {
        String name = "web-" + suffix();
        JsonNode instance = launch(admin, Map.of("name", name, "type", "t2.medium", "port", 8080,
                // A one-line web server with alpine's BusyBox nc (alpine has no httpd applet).
                "command", "echo 'read l; printf \"HTTP/1.0 200 OK\\r\\n\\r\\nhello-from-minicloud\\n\"' > /tmp/h"
                        + " && nc -lk -p 8080 -e sh /tmp/h"));

        assertEquals("RUNNING", instance.path("state").asText());
        assertEquals("DOCKER", instance.path("runtimeType").asText());
        String containerId = instance.path("containerId").asText();
        assertFalse(containerId.isBlank());

        // t2.medium is 2 vCPUs and 4 GiB, applied as container limits (CPUs capped at the host's).
        assertEquals(String.valueOf(4096L * 1024 * 1024), inspect(containerId, "{{.HostConfig.Memory}}"));
        long expectedCpus = Math.min(2, docker.cpuCount());
        assertEquals(String.valueOf(expectedCpus * 1_000_000_000L), inspect(containerId, "{{.HostConfig.NanoCpus}}"));

        int hostPort = instance.path("hostPort").asInt();
        assertTrue(hostPort > 0, "the instance's port is published: " + instance);
        HttpClient http = HttpClient.newHttpClient();
        String body = null;
        for (int attempt = 0; attempt < 40 && body == null; attempt++) {
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + hostPort + "/"))
                        .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
                body = response.statusCode() == 200 ? response.body() : null;
            } catch (java.io.IOException e) {
                Thread.sleep(250);              // the server is still starting
            }
        }
        assertNotNull(body, "the web server in the container answers on 127.0.0.1:" + hostPort);
        assertTrue(body.contains("hello-from-minicloud"));
    }

    @Test
    void execRunsInsideTheContainer() throws Exception {
        JsonNode instance = launch(admin, Map.of("name", "exec-" + suffix()));
        JsonNode result = exec(instance.path("id").asText(), "cat /etc/alpine-release && hostname");

        assertEquals(0, result.path("exitCode").asInt(), result.toString());
        assertTrue(result.path("stdout").asText().matches("(?s)3\\.\\d+.*"), "alpine's release file: " + result);
    }

    @Test
    void stopAndStartKeepTheContainerAndItsFilesAndTerminateRemovesIt() throws Exception {
        JsonNode instance = launch(admin, Map.of("name", "disk-" + suffix()));
        String id = instance.path("id").asText();
        String containerId = instance.path("containerId").asText();
        assertEquals(0, exec(id, "echo kept > /root/marker").path("exitCode").asInt());

        ok(call(HttpMethod.POST, "/api/v1/compute/instances/" + id + "/stop", null, admin));
        assertEquals("false", inspect(containerId, "{{.State.Running}}"), "a stopped instance's container is stopped, not removed");

        ok(call(HttpMethod.POST, "/api/v1/compute/instances/" + id + "/start", null, admin));
        Instance started = instanceRepository.findById(UUID.fromString(id)).orElseThrow();
        assertEquals(InstanceState.RUNNING, started.getState());
        assertEquals(containerId, started.getContainerId(), "start reuses the container");
        assertEquals("kept", exec(id, "cat /root/marker").path("stdout").asText().trim(), "files survive a stop and start");

        ResponseEntity<String> terminated = call(HttpMethod.DELETE, "/api/v1/compute/instances/" + id, null, admin);
        assertTrue(terminated.getStatusCode().is2xxSuccessful(), terminated.getBody());
        assertFalse(containerExists(containerId), "terminate removes the container");
    }

    @Test
    void theHealthCheckSamplesContainerCpuWithDockerStats() throws Exception {
        JsonNode launched = launch(admin, Map.of("name", "busy-" + suffix(), "command", "while :; do :; done"));
        Instance instance = instanceRepository.findById(UUID.fromString(launched.path("id").asText())).orElseThrow();

        assertTrue(healthMonitor.check(instance).isEmpty(), "a busy container is healthy");
        double cpu = instanceRepository.findById(instance.getId()).orElseThrow().getCpuUsage();
        assertTrue(cpu > 20.0, "a busy loop shows up in docker stats, got " + cpu);
    }

    @Test
    void chaosKillsAContainerAndTheGroupReplacesIt() throws Exception {
        String group = "asg-" + suffix();
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/autoscaling/groups", Map.of(
                "name", group, "minSize", 1, "desiredCapacity", 1, "maxSize", 2), admin);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
        groupsToDelete.add(group);
        AutoScalingGroup asg = autoScalingService.getGroup(ADMIN_ACCOUNT_ID, group);
        Instance before = autoScalingService.members(asg).stream()
                .filter(i -> i.getState() == InstanceState.RUNNING).findFirst().orElseThrow();
        assertEquals("DOCKER", before.getRuntimeType());

        JsonNode result = ok(call(HttpMethod.POST, "/api/v1/chaos/terminate-random-instance?autoScalingGroupId=" + group,
                null, admin)).path("data");

        assertEquals("SELF_HEALING_COMPLETED", result.path("status").asText(), result.toString());
        assertEquals(before.getId().toString(), result.path("terminatedInstanceId").asText());
        UUID replacement = UUID.fromString(result.path("replacementInstanceId").asText());
        Instance after = instanceRepository.findById(replacement).orElseThrow();
        assertEquals(InstanceState.RUNNING, after.getState());
        assertNotEquals(before.getContainerId(), after.getContainerId());
        assertEquals("true", inspect(after.getContainerId(), "{{.State.Running}}"), "the replacement container runs");
    }

    @Test
    void aDockerFunctionRunsSandboxedInAContainer() {
        String name = "fn-" + suffix();
        functionRepository.save(Function.builder()
                .name(name)
                .accountId(ADMIN_ACCOUNT_ID)
                .runtime(Function.Runtime.DOCKER)
                .handler("read line; echo \"payload=$line\"; echo \"greeting=$GREETING\"; "
                        + "grep CapEff /proc/self/status; ls /sys/class/net; touch /x 2>/dev/null || echo read-only")
                .environmentConfig("GREETING=hi")
                .build());

        LambdaExecutionService.InvocationResult result = lambdaExecutionService.invoke(ADMIN_ACCOUNT_ID, name, "ping\n", null);

        assertTrue(result.success(), result.stderr());
        String out = result.stdout();
        assertTrue(out.contains("payload=ping"), out);
        assertTrue(out.contains("greeting=hi"), "environment variables reach the function: " + out);
        assertTrue(out.contains("CapEff:\t0000000000000000"), "all capabilities are dropped: " + out);
        assertEquals("lo", out.lines().filter(l -> l.equals("lo") || l.startsWith("eth")).reduce((a, b) -> a + "," + b).orElse(""),
                "no network but loopback: " + out);
        assertTrue(out.contains("read-only"), "the root file system is read-only: " + out);
    }
}
