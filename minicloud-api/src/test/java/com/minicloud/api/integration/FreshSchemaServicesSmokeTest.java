package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Smoke test of the main services through the public REST API, logged in as the
 * seeded admin, on the Flyway-built schema. Each flow creates rows and reads them
 * back, so a missing column, a wrong type or a NOT NULL column the code never fills
 * shows up here instead of in front of a user.
 */
class FreshSchemaServicesSmokeTest extends FreshSchemaIntegrationTestSupport {

    private HttpHeaders auth;

    @BeforeEach
    void logIn() throws Exception {
        auth = loginAsSeededAdmin();
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void s3BucketUploadDownloadAndLambdaTrigger() throws Exception {
        String bucket = unique("smoke-bucket");
        ok(call(HttpMethod.POST, "/api/v1/storage/buckets?name=" + bucket, null, auth));
        String function = unique("smoke-trigger-fn");
        ok(call(HttpMethod.POST, "/api/v1/lambda", Map.of("name", function, "runtime", "PYTHON",
                "handler", "main", "s3Bucket", bucket, "s3Key", "main.py"), auth));

        JsonNode trigger = ok(call(HttpMethod.POST, "/api/v1/storage/triggers", Map.of(
                "bucketName", bucket,
                "functionName", function,
                "events", List.of("s3:ObjectCreated:*"),
                "enabled", true), auth)).path("data");
        assertEquals(List.of("s3:ObjectCreated:*"),
                objectMapper.convertValue(trigger.path("events"), List.class),
                "Trigger events should round-trip through s3_trigger_events");

        byte[] content = "hello from the smoke test".getBytes(StandardCharsets.UTF_8);
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return "hello.txt";
            }
        });
        HttpHeaders multipart = new HttpHeaders();
        multipart.setBearerAuth(auth.getFirst(HttpHeaders.AUTHORIZATION).substring("Bearer ".length()));
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        JsonNode upload = ok(call(HttpMethod.POST, "/api/v1/storage/buckets/" + bucket + "/upload", form, multipart));
        assertTaskCompleted(waitForTaskToFinish(upload.path("data").path("id").asText(), auth));

        JsonNode objects = ok(call(HttpMethod.GET, "/api/v1/storage/buckets/" + bucket + "/objects", null, auth)).path("data");
        assertNotNull(findBy(objects, "objectKey", "hello.txt"), "Uploaded object should be listed: " + objects);

        ResponseEntity<byte[]> download = restTemplate.exchange("/api/v1/storage/buckets/" + bucket + "/objects/hello.txt",
                HttpMethod.GET, new HttpEntity<>(auth), byte[].class);
        assertEquals(HttpStatus.OK, download.getStatusCode());
        assertArrayEquals(content, download.getBody());
    }

    @Test
    void lambdaFunctionCreateInvokeAndLogs() throws Exception {
        String name = unique("smoke-fn");
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/lambda", Map.of(
                "name", name,
                "runtime", "BASH",
                "handler", "handler.sh",
                "memoryMb", 128,
                "timeoutSec", 5), auth);
        assertEquals(HttpStatus.CREATED, created.getStatusCode(), created.getBody());
        ok(call(HttpMethod.GET, "/api/v1/lambda/" + name, null, auth));

        // The function has no code, so the invocation itself may fail; what matters
        // here is that the invocation log is written to the migrated schema.
        call(HttpMethod.POST, "/api/v1/lambda/invoke/" + name, "{}", auth);
        ok(call(HttpMethod.GET, "/api/v1/lambda/" + name + "/logs", null, auth));
    }

    @Test
    void rdsInstanceLaunchCompletes() throws Exception {
        String name = unique("smoke-db");
        ResponseEntity<String> launch = call(HttpMethod.POST, "/api/v1/rds", Map.of(
                "name", name,
                "engine", "h2",
                "databaseName", "smokedb",
                "masterUsername", "smoke",
                "masterPassword", "smoke-test-only"), auth);
        assertEquals(HttpStatus.ACCEPTED, launch.getStatusCode(), launch.getBody());
        assertTaskCompleted(waitForTaskToFinish(json(launch).path("data").path("id").asText(), auth));

        JsonNode instances = ok(call(HttpMethod.GET, "/api/v1/rds", null, auth)).path("data");
        JsonNode instance = findBy(instances, "name", name);
        assertNotNull(instance, "RDS list should contain the new database: " + instances);
        call(HttpMethod.DELETE, "/api/v1/rds/" + instance.path("id").asText(), null, auth);
    }

    @Test
    void networkingDefaultVpcNaclRulesAndSecurityGroupRules() throws Exception {
        JsonNode vpcs = ok(call(HttpMethod.GET, "/api/v1/vpc/" + ADMIN_ACCOUNT_ID, null, auth)).path("data");
        assertTrue(vpcs.size() > 0, "The seeded admin account should have a default VPC");
        String vpcId = vpcs.get(0).path("id").asText();
        ok(call(HttpMethod.GET, "/api/v1/vpc/" + ADMIN_ACCOUNT_ID + "/subnets", null, auth));

        String naclId = ok(call(HttpMethod.POST, "/api/v1/networking/nacls",
                Map.of("name", unique("smoke-nacl"), "vpcId", vpcId), auth)).path("data").path("id").asText();
        ok(call(HttpMethod.POST, "/api/v1/networking/nacls/" + naclId + "/rules", Map.of(
                "ruleNumber", 100,
                "protocol", "TCP",
                "ruleAction", "DENY",
                "cidrBlock", "0.0.0.0/0",
                "fromPort", 23,
                "toPort", 23), auth));
        JsonNode nacl = ok(call(HttpMethod.GET, "/api/v1/networking/nacls/" + naclId, null, auth)).path("data");
        assertTrue(nacl.toString().contains("DENY"), "NACL should keep the DENY rule: " + nacl);

        String sgId = ok(call(HttpMethod.POST, "/api/v1/compute/security-groups?name=" + unique("smoke-sg")
                + "&description=smoke", null, auth)).path("data").path("id").asText();
        ok(call(HttpMethod.POST, "/api/v1/compute/security-groups/" + sgId + "/rules", Map.of(
                "type", "INGRESS",
                "protocol", "TCP",
                "fromPort", 22,
                "toPort", 22,
                "cidrIp", "10.0.0.0/16"), auth));
    }

    @Test
    void route53ZoneAndRecord() throws Exception {
        String zoneName = unique("smoke") + ".test.";
        String zoneId = ok(call(HttpMethod.POST, "/api/v1/route53/zones",
                Map.of("name", zoneName, "comment", "smoke test"), auth)).path("data").path("id").asText();
        ok(call(HttpMethod.POST, "/api/v1/route53/records", Map.of(
                "zoneId", zoneId,
                "name", "www." + zoneName,
                "type", "A",
                "value", "10.0.0.5",
                "ttl", 300), auth));
        JsonNode records = ok(call(HttpMethod.GET, "/api/v1/route53/records/" + zoneId, null, auth)).path("data");
        assertNotNull(findBy(records, "recordValue", "10.0.0.5"), "Record should be listed: " + records);
    }

    @Test
    void iamUserAndAccessKey() throws Exception {
        String username = unique("smoke-user");
        ok(call(HttpMethod.POST, "/api/v1/iam/users",
                Map.of("username", username, "password", "smoke-test-only", "role", "USER"), auth));
        ok(call(HttpMethod.POST, "/api/v1/iam/users/" + username + "/access-keys", null, auth));
        JsonNode keys = ok(call(HttpMethod.GET, "/api/v1/iam/users/" + username + "/access-keys", null, auth)).path("data");
        assertEquals(1, keys.size(), "The new user should have one access key: " + keys);
    }

    @Test
    void cloudWatchStyleAlarm() throws Exception {
        String adminId = ok(call(HttpMethod.GET, "/api/v1/iam/me", null, auth)).path("data").path("id").asText();
        String name = unique("smoke-alarm");
        ok(call(HttpMethod.POST, "/api/v1/monitoring/alarms", Map.of(
                "name", name,
                "metricName", "CPU",
                "comparisonOperator", "GREATER_THAN",
                "threshold", 90.0,
                "action", "LOG",
                "userId", adminId,
                "enabled", true), auth));
        JsonNode alarms = ok(call(HttpMethod.GET, "/api/v1/monitoring/alarms/user/" + adminId, null, auth)).path("data");
        assertNotNull(findBy(alarms, "name", name), "Alarm should be listed: " + alarms);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/api/v1/storage/buckets",
        "/api/v1/lambda",
        "/api/v1/rds",
        "/api/v1/compute/instances",
        "/api/v1/compute/security-groups",
        "/api/v1/networking/nacls",
        "/api/v1/route53/zones",
        "/api/v1/iam/users",
        "/api/v1/iam/policies",
        "/api/v1/iam/access-keys",
        "/api/v1/billing/summary",
        "/api/v1/billing/recommendations",
        "/api/v1/billing/export",
        "/api/v1/monitoring/audit",
        "/api/v1/monitoring/audit/recent",
        "/api/v1/logs/streams/" + ADMIN_ACCOUNT_ID,
        "/api/v1/dashboard/live-status",
        "/api/v1/diagnostics",
        "/api/v1/autoscaling/groups",
        "/api/v1/architecture/topology",
        "/api/v1/tasks"
    })
    void listEndpointsRespondOnTheMigratedSchema(String path) throws Exception {
        ResponseEntity<String> response = call(HttpMethod.GET, path, null, auth);
        assertEquals(HttpStatus.OK, response.getStatusCode(), path + " -> " + response.getBody());
    }
}
