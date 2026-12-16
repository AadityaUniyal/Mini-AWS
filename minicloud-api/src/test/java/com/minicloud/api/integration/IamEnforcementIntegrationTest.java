package com.minicloud.api.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * IAM policies are enforced on real requests: an IAM user can do only what its attached and
 * inline policies allow, conditions such as {@code aws:SourceIp} are checked against the
 * request's client address, and a policy the evaluator cannot understand is refused when saved.
 */
class IamEnforcementIntegrationTest extends FreshSchemaIntegrationTestSupport {

    private static final String PASSWORD = "iam-user-pass-1";

    private HttpHeaders admin;
    private String username;
    private HttpHeaders reader;

    @BeforeEach
    void readOnlyUser() throws Exception {
        admin = loginAsSeededAdmin();
        username = "reader-" + suffix();
        ok(call(HttpMethod.POST, "/api/v1/iam/users", Map.of("username", username, "password", PASSWORD,
                "role", "USER", "policies", List.of("S3ReadOnlyAccess")), admin));
        reader = logIn(username);
    }

    private HttpHeaders logIn(String name) throws Exception {
        HttpHeaders json = new HttpHeaders();
        json.setContentType(MediaType.APPLICATION_JSON);
        String token = ok(call(HttpMethod.POST, "/api/v1/auth/login",
                Map.of("username", name, "password", PASSWORD), json)).path("data").path("token").asText();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private ResponseEntity<String> createBucket(HttpHeaders who, String name) {
        return call(HttpMethod.POST, "/api/v1/storage/buckets?name=" + name, null, who);
    }

    private ResponseEntity<String> setInlinePolicy(String document) {
        return call(HttpMethod.POST, "/api/v1/iam/users/" + username + "/policy", Map.of("document", document), admin);
    }

    private static String allowCreateBucketFrom(String... cidrs) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:CreateBucket\","
                + "\"Resource\":\"arn:aws:s3:::*\",\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":[\""
                + String.join("\",\"", cidrs) + "\"]}}}]}";
    }

    @Test
    void aReadOnlyUserCanListButNotCreate() throws Exception {
        ok(call(HttpMethod.GET, "/api/v1/storage/buckets", null, reader));
        assertEquals(HttpStatus.FORBIDDEN, createBucket(reader, "ro-" + suffix()).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, call(HttpMethod.POST,
                "/api/v1/messaging/sqs/queues?queueName=q-" + suffix(), null, reader).getStatusCode(),
                "S3ReadOnlyAccess grants nothing in SQS");
        assertEquals(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/compute/instances", null, reader).getStatusCode(),
                "nor in EC2");

        // The account's root user is not limited by policies.
        assertEquals(HttpStatus.CREATED, createBucket(admin, "root-" + suffix()).getStatusCode());
    }

    @Test
    void sourceIpConditionsAreCheckedAgainstTheClientAddress() throws Exception {
        ok(setInlinePolicy(allowCreateBucketFrom("10.0.0.0/8")));
        assertEquals(HttpStatus.FORBIDDEN, createBucket(reader, "office-" + suffix()).getStatusCode(),
                "the test client connects from loopback, not 10.0.0.0/8");

        ok(setInlinePolicy(allowCreateBucketFrom("127.0.0.0/8", "::1/128")));
        assertEquals(HttpStatus.CREATED, createBucket(reader, "local-" + suffix()).getStatusCode());
    }

    @Test
    void anExplicitDenyOverridesTheAttachedAllow() throws Exception {
        ok(call(HttpMethod.GET, "/api/v1/storage/buckets", null, reader));
        ok(setInlinePolicy("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Action\":\"s3:List*\",\"Resource\":\"*\"}]}"));
        assertEquals(HttpStatus.FORBIDDEN, call(HttpMethod.GET, "/api/v1/storage/buckets", null, reader).getStatusCode());

        ok(setInlinePolicy(""));
        ok(call(HttpMethod.GET, "/api/v1/storage/buckets", null, reader));
    }

    @Test
    void policiesTheEvaluatorCannotUnderstandAreRefused() {
        assertEquals(HttpStatus.BAD_REQUEST, setInlinePolicy("{not json").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, setInlinePolicy("{\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"*\",\"Resource\":\"*\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"x\"}}}]}").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, call(HttpMethod.POST, "/api/v1/iam/users", Map.of("username",
                "typo-" + suffix(), "password", PASSWORD, "policies", List.of("S3ReadOnlyAcess")), admin).getStatusCode(),
                "a misspelt managed policy name must not silently create a user without it");
    }

    @Test
    void anotherAccountCannotChangeThisUsersPolicy() throws Exception {
        HttpHeaders stranger = registerAndLogIn("stranger-" + suffix());
        ResponseEntity<String> response = call(HttpMethod.POST, "/api/v1/iam/users/" + username + "/policy",
                Map.of("document", allowCreateBucketFrom("0.0.0.0/0")), stranger);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), response.getBody());
        assertEquals(HttpStatus.FORBIDDEN, createBucket(reader, "still-ro-" + suffix()).getStatusCode());
    }
}
