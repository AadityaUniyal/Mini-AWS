package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.api.domain.LogStream;
import com.minicloud.api.domain.Task;
import com.minicloud.api.domain.TaskRepository;
import com.minicloud.api.monitoring.logs.LogService;
import com.minicloud.api.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every endpoint that takes an account id, a user id, a username or the id of a resource must
 * answer only for the caller's own account. Each case here returned another account's data, or
 * changed it, before it was fixed.
 */
class AccountIsolationIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @Autowired
    LogService logService;

    @Autowired
    TaskService taskService;

    @Autowired
    TaskRepository taskRepository;

    private HttpHeaders admin;
    private HttpHeaders other;
    private String adminId;
    private String adminUsername;
    private String otherId;

    @BeforeEach
    void twoAccounts() throws Exception {
        admin = loginAsSeededAdmin();
        other = registerAndLogIn("iso-" + suffix());
        JsonNode me = ok(call(HttpMethod.GET, "/api/v1/iam/me", null, admin)).path("data");
        adminId = me.path("id").asText();
        adminUsername = me.path("username").asText();
        otherId = ok(call(HttpMethod.GET, "/api/v1/iam/me", null, other)).path("data").path("id").asText();
    }

    private void assertStatus(HttpStatus expected, ResponseEntity<String> response) {
        assertEquals(expected, response.getStatusCode(), response.getBody());
    }

    @Test
    void vpcsAndSubnetsOfAnotherAccountAreNotListed() throws Exception {
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/vpc/" + ADMIN_ACCOUNT_ID, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/vpc/" + ADMIN_ACCOUNT_ID + "/subnets", null, other));

        String vpcId = ok(call(HttpMethod.GET, "/api/v1/vpc/" + ADMIN_ACCOUNT_ID, null, admin)).path("data").get(0).path("id").asText();
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/vpc/vpc/" + vpcId + "/subnets", null, other));
        assertStatus(HttpStatus.OK, call(HttpMethod.GET, "/api/v1/vpc/vpc/" + vpcId + "/subnets", null, admin));
    }

    @Test
    void logStreamsAreNamedPerAccountAndReadOnlyByTheirOwner() throws Exception {
        String group = "/aws/lambda/iso-" + suffix();
        LogStream adminStream = logService.createOrGetStream(ADMIN_ACCOUNT_ID, group, "latest");
        logService.putLogEvent(adminStream.getId(), "secret line");
        // The same group and stream name in another account is a different stream, not the admin's one.
        LogStream otherStream = logService.createOrGetStream("999999999999", group, "latest");
        assertNotEquals(adminStream.getId(), otherStream.getId());

        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/logs/streams/" + ADMIN_ACCOUNT_ID, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/logs/events/" + adminStream.getId(), null, other));
        JsonNode events = ok(call(HttpMethod.GET, "/api/v1/logs/events/" + adminStream.getId(), null, admin)).path("data");
        assertEquals("secret line", events.get(0).path("message").asText());
    }

    @Test
    void alarmsBelongToTheirCreatorWhateverTheBodySays() throws Exception {
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/monitoring/alarms/user/" + adminId, null, other));

        JsonNode alarm = ok(call(HttpMethod.POST, "/api/v1/monitoring/alarms", Map.of(
                "name", "planted-" + suffix(), "metricName", "CPU", "comparisonOperator", "GREATER_THAN",
                "threshold", 90.0, "userId", adminId, "enabled", true), other)).path("data");
        assertEquals(otherId, alarm.path("userId").asText(), "an alarm cannot be planted on another user");
    }

    @Test
    void tasksOfAnotherAccountCanBeNeitherListedNorCancelled() throws Exception {
        Task task = taskService.createTask("ISOLATION_TEST", "admin's task", UUID.fromString(adminId), ADMIN_ACCOUNT_ID);

        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/tasks/user/" + adminId, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.POST, "/api/v1/tasks/" + task.getId() + "/cancel", null, other));
        assertNull(findBy(ok(call(HttpMethod.GET, "/api/v1/tasks", null, other)).path("data"), "id", task.getId().toString()));

        ok(call(HttpMethod.POST, "/api/v1/tasks/" + task.getId() + "/cancel", null, admin));
        // A worker that ignores the interrupt and reports success must not undo the cancellation.
        taskService.updateProgress(task.getId(), 100, "COMPLETED", null);
        assertEquals("CANCELLED", taskRepository.findById(task.getId()).orElseThrow().getStatus());
    }

    @Test
    void auditLogsAreScopedToTheAccountAndCannotBeForged() throws Exception {
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/monitoring/audit/user/" + adminUsername, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/monitoring/audit/account/" + ADMIN_ACCOUNT_ID, null, other));

        for (String path : new String[] {"/api/v1/monitoring/audit", "/api/v1/monitoring/audit/recent"}) {
            for (JsonNode entry : ok(call(HttpMethod.GET, path, null, other)).path("data")) {
                assertNotEquals(ADMIN_ACCOUNT_ID, entry.path("accountId").asText(), path + " leaked " + entry);
            }
        }
        ResponseEntity<String> forged = call(HttpMethod.POST,
                "/api/v1/monitoring/audit/record?username=" + adminUsername + "&service=IAM&action=Forged&status=SUCCESS", null, other);
        assertTrue(forged.getStatusCode().is4xxClientError(), "audit entries are written by the server only: " + forged.getBody());
    }

    @Test
    void policiesCanOnlyBeEvaluatedForUsersOfTheOwnAccount() throws Exception {
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET,
                "/api/v1/iam/evaluate?username=" + adminUsername + "&action=s3:GetObject&resource=*", null, other));
    }

    @Test
    void dnsZonesAndRecordsOfAnotherAccountAreOutOfReach() throws Exception {
        String zoneId = ok(call(HttpMethod.POST, "/api/v1/route53/zones",
                Map.of("name", "iso-" + suffix() + ".test", "comment", "admin zone"), admin)).path("data").path("id").asText();
        String recordId = ok(call(HttpMethod.POST, "/api/v1/route53/records",
                Map.of("zoneId", zoneId, "name", "www", "type", "A", "value", "10.0.0.1"), admin)).path("data").path("id").asText();

        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/route53/records/" + zoneId, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.POST, "/api/v1/route53/records",
                Map.of("zoneId", zoneId, "name", "evil", "type", "A", "value", "10.6.6.6"), other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.DELETE, "/api/v1/route53/records/" + recordId, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.DELETE, "/api/v1/route53/zones/" + zoneId, null, other));

        assertEquals(1, ok(call(HttpMethod.GET, "/api/v1/route53/records/" + zoneId, null, admin)).path("data").size());
        ok(call(HttpMethod.DELETE, "/api/v1/route53/zones/" + zoneId, null, admin));
        assertStatus(HttpStatus.NOT_FOUND, call(HttpMethod.GET, "/api/v1/route53/records/" + zoneId, null, admin));
    }

    @Test
    void dashboardShowsOnlyTheOwnAccount() throws Exception {
        JsonNode users = ok(call(HttpMethod.GET, "/api/v1/dashboard/live-users", null, other)).path("data");
        for (JsonNode user : users) {
            assertNotEquals(adminUsername, user.path("username").asText(), "live-users leaked " + user);
            assertTrue(user.path("email").isMissingNode(), "live-users must not hand out email addresses");
        }
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/dashboard/live-resources/" + ADMIN_ACCOUNT_ID, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/dashboard/live-costs/" + ADMIN_ACCOUNT_ID, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.POST,
                "/api/v1/dashboard/create-notification?userId=" + adminId + "&type=INFO&title=hi&message=phish", null, other));
    }

    @Test
    void topologyShowsOnlyTheOwnAccount() throws Exception {
        String bucket = "iso-topo-" + suffix();
        ok(call(HttpMethod.POST, "/api/v1/storage/buckets?name=" + bucket, null, admin));

        assertTrue(call(HttpMethod.GET, "/api/v1/architecture/topology", null, admin).getBody().contains(bucket));
        assertFalse(call(HttpMethod.GET, "/api/v1/architecture/topology", null, other).getBody().contains(bucket));
        assertFalse(call(HttpMethod.GET, "/api/v1/architecture/diagram", null, other).getBody().contains(bucket));
    }

    @Test
    void securityGroupsAreListedOnlyForTheOwnAccount() throws Exception {
        JsonNode groups = ok(call(HttpMethod.GET, "/api/v1/compute/security-groups/user/" + adminId, null, other)).path("data");
        assertEquals(0, groups.size(), "another account's security groups were listed: " + groups);
    }

    @Test
    void queuesAndTopicsAreNamedPerAccount() throws Exception {
        String queue = "iso-q-" + suffix();
        assertStatus(HttpStatus.CREATED, call(HttpMethod.POST, "/api/v1/messaging/sqs/queues?queueName=" + queue, null, admin));
        ok(call(HttpMethod.POST, "/api/v1/messaging/sqs/queues/" + queue + "/messages?body=admin-secret", null, admin));

        assertStatus(HttpStatus.NOT_FOUND, call(HttpMethod.GET, "/api/v1/messaging/sqs/queues/" + queue + "/messages", null, other));
        assertStatus(HttpStatus.NOT_FOUND, call(HttpMethod.POST, "/api/v1/messaging/sqs/queues/" + queue + "/purge", null, other));
        assertEquals(0, ok(call(HttpMethod.GET, "/api/v1/messaging/sqs/queues", null, other)).path("data").size());

        // The other account may use the same name; it gets a queue of its own.
        assertStatus(HttpStatus.CREATED, call(HttpMethod.POST, "/api/v1/messaging/sqs/queues?queueName=" + queue, null, other));
        assertEquals(0, ok(call(HttpMethod.GET, "/api/v1/messaging/sqs/queues/" + queue + "/messages", null, other)).path("data").size());
        JsonNode mine = ok(call(HttpMethod.GET, "/api/v1/messaging/sqs/queues/" + queue + "/messages", null, admin)).path("data");
        assertEquals("admin-secret", mine.get(0).path("body").asText());

        // A topic of the other account cannot fan out into the admin's queue by ARN.
        String topic = "iso-t-" + suffix();
        assertStatus(HttpStatus.CREATED, call(HttpMethod.POST, "/api/v1/messaging/sns/topics?topicName=" + topic, null, other));
        assertStatus(HttpStatus.FORBIDDEN, call(HttpMethod.POST, "/api/v1/messaging/sns/topics/" + topic
                + "/subscribe?protocol=sqs&endpoint=arn:aws:sqs:us-east-1:" + ADMIN_ACCOUNT_ID + ":" + queue, null, other));
    }
}
