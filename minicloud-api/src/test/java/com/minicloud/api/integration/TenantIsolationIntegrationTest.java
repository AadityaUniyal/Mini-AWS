package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.api.auth.SigV4TestSigner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two accounts on one server: the seeded admin's account and a second account that signs up
 * through the public register endpoint. Each account owner is a root user with role ADMIN
 * inside their own account; none of that may reach into the other account.
 */
class TenantIsolationIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private String adminBucket;
    private HttpHeaders otherOwner;

    @BeforeEach
    void twoAccounts() throws Exception {
        adminBucket = "admin-only-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/storage/buckets?name=" + adminBucket, null, loginAsSeededAdmin());
        assertTrue(created.getStatusCode().is2xxSuccessful(), created.getBody());

        String name = "other-" + UUID.randomUUID().toString().substring(0, 8);
        ResponseEntity<String> registered = restTemplate.postForEntity("/api/v1/auth/register",
                Map.of("username", name, "password", "other-password-1", "email", name + "@example.test"), String.class);
        assertEquals(HttpStatus.CREATED, registered.getStatusCode(), registered.getBody());

        ResponseEntity<String> login = restTemplate.postForEntity("/api/v1/auth/login",
                Map.of("username", name, "password", "other-password-1"), String.class);
        assertEquals(HttpStatus.OK, login.getStatusCode(), login.getBody());
        JsonNode data = json(login).path("data");
        assertNotEquals(ADMIN_ACCOUNT_ID, data.path("accountId").asText(), "Sign-up must create a new account");

        otherOwner = new HttpHeaders();
        otherOwner.setBearerAuth(data.path("token").asText());
        otherOwner.setContentType(MediaType.APPLICATION_JSON);
    }

    @Test
    void anotherAccountCannotReadOrDeleteTheBucketOverRest() {
        assertEquals(HttpStatus.FORBIDDEN,
                call(HttpMethod.GET, "/api/v1/storage/buckets/" + adminBucket + "/objects", null, otherOwner).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN,
                call(HttpMethod.DELETE, "/api/v1/storage/buckets/" + adminBucket, null, otherOwner).getStatusCode());
    }

    @Test
    void anotherAccountCannotMintAccessKeysForTheAdmin() {
        ResponseEntity<String> response = call(HttpMethod.POST, "/api/v1/iam/users/admin/access-keys", null, otherOwner);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), response.getBody());
    }

    @Test
    void anotherAccountsAccessKeyCannotTouchTheBucketOverTheS3Api() throws Exception {
        ResponseEntity<String> key = call(HttpMethod.POST, "/api/v1/iam/access-keys", null, otherOwner);
        assertEquals(HttpStatus.OK, key.getStatusCode(), key.getBody());
        String keyId = json(key).path("data").path("keyId").asText();
        String secret = json(key).path("data").path("secretKey").asText();

        for (String method : new String[]{"GET", "DELETE", "PUT"}) {
            String path = method.equals("PUT") ? "/s3/" + adminBucket + "/planted.txt" : "/s3/" + adminBucket;
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .method(method, HttpRequest.BodyPublishers.noBody());
            SigV4TestSigner.sign(method, path, null, "localhost:" + port, keyId, secret, Instant.now()).forEach(request::header);

            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, response.statusCode(), method + " " + path + ": " + response.body());
            assertTrue(response.body().contains("<Code>AccessDenied</Code>"), response.body());
        }

        // Still there for its owner.
        ResponseEntity<String> owner = call(HttpMethod.GET, "/api/v1/storage/buckets/" + adminBucket + "/objects", null, adminHeaders());
        assertEquals(HttpStatus.OK, owner.getStatusCode(), owner.getBody());
    }

    @Test
    void aTakenBucketNameIsAConflictNotATakeover() throws Exception {
        ResponseEntity<String> key = call(HttpMethod.POST, "/api/v1/iam/access-keys", null, otherOwner);
        String keyId = json(key).path("data").path("keyId").asText();
        String secret = json(key).path("data").path("secretKey").asText();

        String path = "/s3/" + adminBucket;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .PUT(HttpRequest.BodyPublishers.noBody());
        SigV4TestSigner.sign("PUT", path, null, "localhost:" + port, keyId, secret, Instant.now()).forEach(request::header);

        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(409, response.statusCode(), response.body());
        assertTrue(response.body().contains("BucketAlreadyExists"), response.body());
    }

    private HttpHeaders adminHeaders() {
        try {
            return loginAsSeededAdmin();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
