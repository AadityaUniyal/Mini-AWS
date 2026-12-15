package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.api.auth.SigV4TestSigner;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The authentication rules, checked over real HTTP against the real security chain:
 * anonymous and forged requests get 401, and an S3 request signed with a MiniCloud access
 * key is accepted as that key's owner.
 */
class AuthenticationIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void anAnonymousApiRequestGets401NotAnEmptyList() throws Exception {
        ResponseEntity<String> response = call(HttpMethod.GET, "/api/v1/compute/instances", null, new HttpHeaders());

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode(), response.getBody());
        assertFalse(json(response).path("success").asBoolean(true));
        assertEquals("Bearer", response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE));
    }

    @Test
    void aWrongPasswordIs401NotAServerError() throws Exception {
        // java.net.http rather than TestRestTemplate: HttpURLConnection cannot read a 401 to a streamed POST.
        HttpResponse<String> response = login("{\"username\":\"admin\",\"password\":\"not-the-password\"}");
        assertEquals(401, response.statusCode(), response.body());
        assertEquals("Invalid credentials", objectMapper.readTree(response.body()).path("message").asText());

        HttpResponse<String> unknownUser = login("{\"username\":\"nobody\",\"password\":\"x\"}");
        assertEquals(401, unknownUser.statusCode(), unknownUser.body());
    }

    private HttpResponse<String> login(String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theS3WireApiIsNotPublic() throws Exception {
        HttpResponse<String> response = s3Get(Map.of());

        assertEquals(401, response.statusCode(), response.body());
        assertTrue(response.body().contains("<Code>InvalidAccessKeyId</Code>"), response.body());
    }

    @Test
    void aForgedSigV4HeaderIsRejected() throws Exception {
        // Before the fix any header starting with AWS4-HMAC-SHA256 was treated as the admin.
        HttpResponse<String> response = s3Get(Map.of("Authorization",
                "AWS4-HMAC-SHA256 Credential=AKIAFAKE/20260101/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=00"));

        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void aRequestSignedWithARealAccessKeyIsAccepted() throws Exception {
        ResponseEntity<String> created = call(HttpMethod.POST, "/api/v1/iam/access-keys", null, loginAsSeededAdmin());
        assertEquals(HttpStatus.OK, created.getStatusCode(), created.getBody());
        JsonNode key = json(created).path("data");
        String keyId = key.path("keyId").asText();
        String secret = key.path("secretKey").asText();

        HttpResponse<String> signed = s3Get(SigV4TestSigner.sign("GET", "/s3", null, "localhost:" + port, keyId, secret, Instant.now()));
        assertEquals(200, signed.statusCode(), signed.body());
        assertTrue(signed.body().contains("ListAllMyBucketsResult"), signed.body());

        HttpResponse<String> wrongSecret = s3Get(SigV4TestSigner.sign("GET", "/s3", null, "localhost:" + port, keyId,
                secret + "x", Instant.now()));
        assertEquals(401, wrongSecret.statusCode(), wrongSecret.body());

        HttpResponse<String> replayedLater = s3Get(SigV4TestSigner.sign("GET", "/s3", null, "localhost:" + port, keyId, secret,
                Instant.now().minus(Duration.ofMinutes(20))));
        assertEquals(401, replayedLater.statusCode(), replayedLater.body());
    }

    @Test
    void theTaskFeedNeedsAToken() {
        CompletionException failure = assertThrows(CompletionException.class, () -> http.newWebSocketBuilder()
                .buildAsync(URI.create("ws://localhost:" + port + "/ws-events/tasks"), new WebSocket.Listener() {
                })
                .orTimeout(10, TimeUnit.SECONDS)
                .join());

        WebSocketHandshakeException handshake = assertInstanceOf(WebSocketHandshakeException.class, failure.getCause());
        assertEquals(401, handshake.getResponse().statusCode());
    }

    @Test
    void theH2ConsoleIsOffByDefault() {
        ResponseEntity<String> response = call(HttpMethod.GET, "/h2-console/", null, new HttpHeaders());
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    private HttpResponse<String> s3Get(Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/s3")).GET();
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
