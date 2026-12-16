package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.api.compute.InstanceHealthMonitor;
import com.minicloud.api.domain.AutoScalingGroup;
import com.minicloud.api.domain.Instance;
import com.minicloud.api.domain.InstanceRepository;
import com.minicloud.api.domain.InstanceState;
import com.minicloud.api.monitoring.AutoScalingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Auto Scaling groups and Chaos Monkey against real processes: every instance here is a process
 * started by the LOCAL runtime, chaos really kills one, and the replacement is really launched.
 */
class ChaosSelfHealingIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @Autowired
    InstanceRepository instanceRepository;

    @Autowired
    InstanceHealthMonitor healthMonitor;

    @Autowired
    AutoScalingService autoScalingService;

    private HttpHeaders admin;
    private final List<String> groupsToDelete = new ArrayList<>();

    @BeforeEach
    void login() throws Exception {
        admin = loginAsSeededAdmin();
    }

    @AfterEach
    void deleteGroups() {
        for (String name : groupsToDelete) {
            call(HttpMethod.DELETE, "/api/v1/autoscaling/groups/" + name, null, admin);
        }
    }

    private String createGroup(int min, int desired, int max) throws Exception {
        String name = "asg-" + suffix();
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/autoscaling/groups", Map.of(
                "name", name, "minSize", min, "desiredCapacity", desired, "maxSize", max), admin);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
        groupsToDelete.add(name);
        return name;
    }

    private List<Instance> running(String group) {
        AutoScalingGroup asg = autoScalingService.getGroup(ADMIN_ACCOUNT_ID, group);
        return autoScalingService.members(asg).stream().filter(i -> i.getState() == InstanceState.RUNNING).toList();
    }

    /** Launches a standalone instance through the API and waits for its background task. */
    private Instance launch(HttpHeaders who, String name, String command) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("name", name));
        if (command != null) body.put("command", command);
        String taskId = ok(call(HttpMethod.POST, "/api/v1/compute/instances/launch", body, who)).path("data").path("id").asText();
        assertTaskCompleted(waitForTaskToFinish(taskId, who));
        return instanceRepository.findAll().stream().filter(i -> name.equals(i.getName())).findFirst().orElseThrow();
    }

    /** The state the health check moves the instance to, even if the background check got there first. */
    private InstanceState stateAfterCheck(Instance instance) {
        return healthMonitor.check(instance)
                .orElseGet(() -> instanceRepository.findById(instance.getId()).orElseThrow().getState());
    }

    private static boolean alive(Long pid) {
        return pid != null && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Test
    void aNewGroupLaunchesItsDesiredCapacityAsRealProcesses() throws Exception {
        String group = createGroup(1, 2, 3);

        List<Instance> members = running(group);
        assertEquals(2, members.size());
        for (Instance member : members) {
            assertTrue(alive(member.getPid()), "member " + member.getName() + " has no live process");
        }
    }

    @Test
    void chaosKillsARealProcessAndTheGroupReplacesIt() throws Exception {
        String group = createGroup(2, 2, 3);
        Map<UUID, Long> before = running(group).stream().collect(Collectors.toMap(Instance::getId, Instance::getPid));

        JsonNode result = ok(call(HttpMethod.POST, "/api/v1/chaos/terminate-random-instance?autoScalingGroupId=" + group, null, admin))
                .path("data");

        assertEquals("SELF_HEALING_COMPLETED", result.path("status").asText(), result.toString());
        UUID victim = UUID.fromString(result.path("terminatedInstanceId").asText());
        assertTrue(before.containsKey(victim), "the victim must come from the group");
        assertFalse(alive(before.get(victim)), "the victim's process must really be dead");
        assertEquals("TERMINATED", result.path("terminatedInstance").path("newState").asText());

        UUID replacement = UUID.fromString(result.path("replacementInstanceId").asText());
        assertFalse(before.containsKey(replacement));
        List<Instance> after = running(group);
        assertEquals(2, after.size(), "the group is back at its desired capacity");
        assertTrue(after.stream().anyMatch(i -> i.getId().equals(replacement) && alive(i.getPid())));
    }

    @Test
    void anInstanceOutsideAnyGroupIsDetectedButNotReplaced() throws Exception {
        HttpHeaders other = registerAndLogIn("chaos-" + suffix());
        String id = launch(other, "lonely-" + suffix(), null).getId().toString();

        JsonNode result = ok(call(HttpMethod.POST, "/api/v1/chaos/terminate-random-instance", null, other)).path("data");

        assertEquals(id, result.path("terminatedInstanceId").asText(), "only the caller's own instances are candidates");
        assertEquals("NO_AUTO_SCALING_GROUP", result.path("status").asText());
        assertEquals("FAILED", result.path("terminatedInstance").path("newState").asText());
        assertTrue(result.path("replacementInstanceId").isMissingNode());
    }

    @Test
    void theHealthCheckTellsACrashFromACleanShutdown() throws Exception {
        Instance crashed = launch(admin, "crash-" + suffix(), null);
        assertTrue(alive(crashed.getPid()));
        ProcessHandle.of(crashed.getPid()).ifPresent(p -> {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            p.onExit().join();
        });
        assertEquals(InstanceState.FAILED, stateAfterCheck(crashed));

        Instance clean = launch(admin, "clean-" + suffix(), "exit 0");
        if (clean.getPid() != null) {
            ProcessHandle.of(clean.getPid()).ifPresent(p -> p.onExit().join());
        }
        assertEquals(InstanceState.STOPPED, stateAfterCheck(clean), "a process that exits with 0 shut its instance down");
    }

    @Test
    void changingTheDesiredCapacityLaunchesAndTerminatesInstances() throws Exception {
        String group = createGroup(1, 1, 4);

        ok(call(HttpMethod.PUT, "/api/v1/autoscaling/groups/" + group + "/capacity", Map.of("desiredCapacity", 3), admin));
        List<Instance> three = running(group);
        assertEquals(3, three.size());

        ok(call(HttpMethod.PUT, "/api/v1/autoscaling/groups/" + group + "/capacity", Map.of("desiredCapacity", 1), admin));
        assertEquals(1, running(group).size());
        long stillAlive = three.stream().filter(i -> alive(i.getPid())).count();
        assertEquals(1, stillAlive, "the two instances scaled in must have their processes stopped");

        ResponseEntity<String> tooMany = call(HttpMethod.PUT, "/api/v1/autoscaling/groups/" + group + "/capacity",
                Map.of("desiredCapacity", 9), admin);
        assertEquals(HttpStatus.BAD_REQUEST, tooMany.getStatusCode(), "desired capacity cannot exceed max");
    }

    @Test
    void highCpuScalesOutAndSustainedLowCpuScalesIn() throws Exception {
        String name = "asg-" + suffix();
        ok(call(HttpMethod.POST, "/api/v1/autoscaling/groups", Map.of("name", name, "minSize", 1, "desiredCapacity", 1,
                "maxSize", 3, "scaleUpCpu", 70.0, "scaleDownCpu", 20.0), admin));
        groupsToDelete.add(name);
        AutoScalingGroup group = autoScalingService.getGroup(ADMIN_ACCOUNT_ID, name);

        // CPU samples normally come from the health check; set them so the test is not timing-dependent.
        running(name).forEach(i -> instanceRepository.recordUsage(i.getId(), 95.0, LocalDateTime.now()));
        assertEquals(95.0, autoScalingService.applyScalingPolicy(group).orElseThrow());
        group = autoScalingService.getGroup(ADMIN_ACCOUNT_ID, name);
        assertEquals(2, group.getDesiredCapacity());
        autoScalingService.reconcile(group);
        assertEquals(2, running(name).size(), "scaling out launches a real instance");

        // One quiet sample is not enough to scale in; ten in a row are.
        for (int i = 0; i < 10; i++) {
            running(name).forEach(m -> instanceRepository.recordUsage(m.getId(), 5.0, LocalDateTime.now()));
            autoScalingService.applyScalingPolicy(autoScalingService.getGroup(ADMIN_ACCOUNT_ID, name));
            if (i < 9) {
                assertEquals(2, autoScalingService.getGroup(ADMIN_ACCOUNT_ID, name).getDesiredCapacity(), "scaled in too early");
            }
        }
        group = autoScalingService.getGroup(ADMIN_ACCOUNT_ID, name);
        assertEquals(1, group.getDesiredCapacity());
        autoScalingService.reconcile(group);
        assertEquals(1, running(name).size());
    }

    @Test
    void groupsBelongToTheirAccount() throws Exception {
        String group = createGroup(1, 1, 1);
        HttpHeaders other = registerAndLogIn("asg-other-" + suffix());

        assertEquals(HttpStatus.NOT_FOUND, call(HttpMethod.GET, "/api/v1/autoscaling/groups/" + group, null, other).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, call(HttpMethod.DELETE, "/api/v1/autoscaling/groups/" + group, null, other).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, call(HttpMethod.POST,
                "/api/v1/chaos/terminate-random-instance?autoScalingGroupId=" + group, null, other).getStatusCode());
        Set<String> listed = new java.util.HashSet<>();
        ok(call(HttpMethod.GET, "/api/v1/autoscaling/groups", null, other)).path("data").forEach(g -> listed.add(g.path("name").asText()));
        assertFalse(listed.contains(group));
    }

    @Test
    void deletingAGroupTerminatesItsInstances() throws Exception {
        String group = createGroup(2, 2, 2);
        List<Instance> members = running(group);

        ok(call(HttpMethod.DELETE, "/api/v1/autoscaling/groups/" + group, null, admin));
        groupsToDelete.remove(group);
        for (Instance member : members) {
            assertEquals(InstanceState.TERMINATED, instanceRepository.findById(member.getId()).orElseThrow().getState());
            assertFalse(alive(member.getPid()));
        }
    }
}
