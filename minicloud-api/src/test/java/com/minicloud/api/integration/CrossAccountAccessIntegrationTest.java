package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.api.domain.Bucket;
import com.minicloud.api.domain.BucketRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What one account may and may not do with another account's buckets, websites, functions,
 * triggers and databases. Each check here was a real hole before it was closed.
 */
class CrossAccountAccessIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @LocalServerPort
    int port;

    @Autowired
    BucketRepository bucketRepository;

    private HttpHeaders admin;
    private HttpHeaders other;
    private String adminBucket;

    @BeforeEach
    void twoAccounts() throws Exception {
        admin = loginAsSeededAdmin();
        other = registerAndLogIn("xacct-" + suffix());
        adminBucket = "xacct-" + suffix();
        ok(call(HttpMethod.POST, "/api/v1/storage/buckets?name=" + adminBucket, null, admin));
        upload(admin, adminBucket, "index.html", "<h1>admin site</h1>");
    }

    @Test
    void onlyTheOwnerCanPublishABucketAsAWebsite_andAnyoneCanThenViewIt() throws Exception {
        ResponseEntity<String> hijack = call(HttpMethod.PUT, "/api/v1/site/" + adminBucket + "/config", null, other);
        assertEquals(HttpStatus.FORBIDDEN, hijack.getStatusCode(), hijack.getBody());

        HttpResponse<String> beforePublishing = anonymousGet("/api/v1/site/" + adminBucket + "/");
        assertEquals(404, beforePublishing.statusCode(), "a bucket is not a website until its owner says so");

        ok(call(HttpMethod.PUT, "/api/v1/site/" + adminBucket + "/config", null, admin));
        HttpResponse<String> site = anonymousGet("/api/v1/site/" + adminBucket + "/");
        assertEquals(200, site.statusCode(), site.body());
        assertEquals("<h1>admin site</h1>", site.body());
    }

    @Test
    void aPublicReadBucketCanBeReadButNotChangedByOtherAccounts() throws Exception {
        Bucket bucket = bucketRepository.findByName(adminBucket).orElseThrow();
        bucket.setPublicRead(true);
        bucketRepository.save(bucket);

        assertEquals(HttpStatus.OK, call(HttpMethod.GET, "/api/v1/storage/buckets/" + adminBucket + "/objects", null, other).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN,
                call(HttpMethod.DELETE, "/api/v1/storage/buckets/" + adminBucket + "/objects/index.html", null, other).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, call(HttpMethod.DELETE, "/api/v1/storage/buckets/" + adminBucket, null, other).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, uploadStatus(other, adminBucket, "planted.txt", "not yours"));
    }

    @Test
    void functionNamesBelongToTheirAccount() throws Exception {
        String name = "shared-name-" + suffix();
        createFunction(admin, name);

        ResponseEntity<String> stranger = call(HttpMethod.POST, "/api/v1/lambda/invoke/" + name, "{}", other);
        assertEquals(HttpStatus.NOT_FOUND, stranger.getStatusCode(), "another account's function must not run: " + stranger.getBody());

        createFunction(other, name);   // the same name in another account is fine, as on AWS
        ResponseEntity<String> own = call(HttpMethod.POST, "/api/v1/lambda/invoke/" + name, "{}", other);
        assertEquals(HttpStatus.OK, own.getStatusCode(), own.getBody());

        ResponseEntity<String> listed = call(HttpMethod.GET, "/api/v1/lambda", null, other);
        assertEquals(1, countByName(json(listed).path("data"), name), listed.getBody());
    }

    @Test
    void aTriggerCannotBeAttachedToAnotherAccountsBucket() throws Exception {
        String fn = "trigger-target-" + suffix();
        createFunction(other, fn);
        Map<String, Object> trigger = Map.of("bucketName", adminBucket, "functionName", fn);

        ResponseEntity<String> response = call(HttpMethod.POST, "/api/v1/lambda/triggers", trigger, other);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode(), response.getBody());
    }

    @Test
    void aDatabaseOnlyLetsInItsMasterUserAndCannotBeUsedToCreateOthers() throws Exception {
        String name = "xacct-db-" + suffix();
        ResponseEntity<String> launch = call(HttpMethod.POST, "/api/v1/rds", Map.of(
                "name", name, "engine", "h2", "databaseName", "appdb",
                "masterUsername", "owner", "masterPassword", "owner-password-1"), admin);
        assertTaskCompleted(waitForTaskToFinish(json(launch).path("data").path("id").asText(), admin));
        JsonNode db = findBy(ok(call(HttpMethod.GET, "/api/v1/rds", null, admin)).path("data"), "name", name);
        assertNotNull(db);
        assertEquals("RUNNING", db.path("status").asText());
        int dbPort = db.path("port").asInt();
        String url = "jdbc:h2:tcp://localhost:" + dbPort + "/appdb";

        try {
            try (Connection connection = DriverManager.getConnection(url, "owner", "owner-password-1")) {
                assertTrue(connection.isValid(5));
            }
            assertThrows(SQLException.class, () -> DriverManager.getConnection(url, "sa", "").close(),
                    "there is no sa user with an empty password");
            assertThrows(SQLException.class, () -> DriverManager.getConnection(url, "owner", "wrong-password").close());
            assertThrows(SQLException.class,
                    () -> DriverManager.getConnection("jdbc:h2:tcp://localhost:" + dbPort + "/brand_new", "x", "y").close(),
                    "clients must not be able to create databases on the server");

            ResponseEntity<String> stop = call(HttpMethod.POST, "/api/v1/rds/" + db.path("id").asText() + "/stop", null, other);
            assertEquals(HttpStatus.FORBIDDEN, stop.getStatusCode(), stop.getBody());
            assertTrue(call(HttpMethod.GET, "/api/v1/rds", null, other).getBody().contains("\"data\":[]"),
                    "another account sees none of the admin's databases");
        } finally {
            call(HttpMethod.DELETE, "/api/v1/rds/" + db.path("id").asText(), null, admin);
        }
    }

    @Test
    void aWeakMasterPasswordIsRejected() throws Exception {
        ResponseEntity<String> launch = call(HttpMethod.POST, "/api/v1/rds", Map.of(
                "name", "weak-" + suffix(), "engine", "h2", "masterUsername", "owner", "masterPassword", "short"), admin);
        JsonNode task = waitForTaskToFinish(json(launch).path("data").path("id").asText(), admin);
        assertEquals("FAILED", task.path("status").asText(), task.toString());
        assertTrue(task.toString().contains("at least 8"), task.toString());
    }

    private void createFunction(HttpHeaders who, String name) {
        String bucket = "fn-code-" + suffix();
        call(HttpMethod.POST, "/api/v1/storage/buckets?name=" + bucket, null, who);
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("runtime", "JAVA");
        body.put("s3Bucket", bucket);
        body.put("s3Key", "Main.java");
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/lambda", body, who);
        assertTrue(created.getStatusCode().is2xxSuccessful(), created.getBody());
    }

    private static long countByName(JsonNode array, String name) {
        long count = 0;
        for (JsonNode node : array) {
            if (name.equals(node.path("name").asText())) {
                count++;
            }
        }
        return count;
    }

    private void upload(HttpHeaders who, String bucket, String key, String text) throws Exception {
        ResponseEntity<String> response = uploadResponse(who, bucket, key, text);
        assertTaskCompleted(waitForTaskToFinish(ok(response).path("data").path("id").asText(), who));
    }

    private HttpStatus uploadStatus(HttpHeaders who, String bucket, String key, String text) {
        return HttpStatus.valueOf(uploadResponse(who, bucket, key, text).getStatusCode().value());
    }

    private ResponseEntity<String> uploadResponse(HttpHeaders who, String bucket, String key, String text) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(text.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return key;
            }
        });
        HttpHeaders multipart = new HttpHeaders();
        multipart.put(HttpHeaders.AUTHORIZATION, List.copyOf(who.get(HttpHeaders.AUTHORIZATION)));
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        return call(HttpMethod.POST, "/api/v1/storage/buckets/" + bucket + "/upload", form, multipart);
    }

    private HttpResponse<String> anonymousGet(String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpHeaders registerAndLogIn(String name) throws Exception {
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

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
