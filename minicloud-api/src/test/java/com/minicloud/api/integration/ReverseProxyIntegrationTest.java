package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reverse proxy against a real backend on a random local port: what it forwards, what it
 * keeps back, and which targets it refuses.
 */
class ReverseProxyIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @LocalServerPort
    int port;

    private HttpServer backend;
    private final AtomicReference<String> seenPath = new AtomicReference<>();
    private final AtomicReference<String> seenAuthorization = new AtomicReference<>();
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @BeforeEach
    void startBackend() throws Exception {
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/", exchange -> {
            seenPath.set(exchange.getRequestURI().toString());
            seenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (exchange.getRequestURI().getPath().equals("/go-away")) {
                exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
                exchange.sendResponseHeaders(302, -1);
            } else {
                byte[] reply = ("hello from backend " + exchange.getRequestMethod()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("X-Backend", "yes");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
            exchange.close();
        });
        backend.start();
    }

    @AfterEach
    void stopBackend() {
        backend.stop(0);
    }

    @Test
    void aPathRouteForwardsToItsBackendWithoutTheCallersToken() throws Exception {
        String prefix = "/app-" + UUID.randomUUID().toString().substring(0, 6);
        createRoute(loginAsSeededAdmin(), prefix, "127.0.0.1", backend.getAddress().getPort(), prefix);

        HttpResponse<String> response = proxy(prefix + "/hello?x=1", adminToken());

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("hello from backend GET", response.body());
        assertEquals("yes", response.headers().firstValue("X-Backend").orElse(null));
        assertEquals("/hello?x=1", seenPath.get(), "the /proxy entrance and the stripped prefix are not forwarded");
        assertNull(seenAuthorization.get(), "the caller's MiniCloud token must not reach the backend");
    }

    @Test
    void redirectsGoBackToTheClientInsteadOfBeingFollowed() throws Exception {
        String prefix = "/redir-" + UUID.randomUUID().toString().substring(0, 6);
        createRoute(loginAsSeededAdmin(), prefix, "127.0.0.1", backend.getAddress().getPort(), prefix);

        HttpResponse<String> response = proxy(prefix + "/go-away", adminToken());

        assertEquals(302, response.statusCode());
        assertEquals("http://169.254.169.254/latest/meta-data/", response.headers().firstValue("Location").orElse(null));
    }

    @Test
    void anotherAccountsRouteIsNeverUsed() throws Exception {
        String prefix = "/mine-" + UUID.randomUUID().toString().substring(0, 6);
        createRoute(loginAsSeededAdmin(), prefix, "127.0.0.1", backend.getAddress().getPort(), prefix);

        HttpResponse<String> response = proxy(prefix + "/hello", registerOtherAccount());

        assertEquals(404, response.statusCode(), response.body());
        assertNull(seenPath.get(), "the backend must not have been called");
    }

    @Test
    void targetsThatWouldBeServerSideRequestForgeryAreRejected() throws Exception {
        HttpHeaders admin = loginAsSeededAdmin();
        Map<String, Integer> forbidden = Map.of(
                "169.254.169.254", 80,     // cloud metadata service
                "0.0.0.0", 9000,           // unspecified address
                "127.0.0.1", port,         // MiniCloud itself: a request loop
                "localhost", port);
        for (Map.Entry<String, Integer> target : forbidden.entrySet()) {
            ResponseEntity<String> response = call(HttpMethod.POST, "/routes",
                    routeBody("/x-" + UUID.randomUUID().toString().substring(0, 6), target.getKey(), target.getValue(), null), admin);
            assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), target + " -> " + response.getBody());
            assertTrue(response.getBody().contains("not allowed"), response.getBody());
        }
    }

    @Test
    void aRouteThatCouldNeverMatchIsRejected() throws Exception {
        Map<String, Object> body = routeBody(null, "127.0.0.1", 9000, null);
        ResponseEntity<String> response = call(HttpMethod.POST, "/routes", body, loginAsSeededAdmin());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), response.getBody());
    }

    private void createRoute(HttpHeaders who, String pathPrefix, String host, int targetPort, String stripPrefix) throws Exception {
        ResponseEntity<String> created = call(HttpMethod.POST, "/routes", routeBody(pathPrefix, host, targetPort, stripPrefix), who);
        JsonNode data = ok(created).path("data");
        assertEquals(pathPrefix, data.path("pathPrefix").asText());
    }

    private static Map<String, Object> routeBody(String pathPrefix, String host, int targetPort, String stripPrefix) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", "route-" + UUID.randomUUID().toString().substring(0, 8));
        body.put("pathPrefix", pathPrefix);
        body.put("targetHost", host);
        body.put("targetPort", targetPort);
        body.put("stripPrefix", stripPrefix);
        return body;
    }

    private HttpResponse<String> proxy(String path, String token) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/proxy" + path))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String adminToken() throws Exception {
        return loginAsSeededAdmin().getFirst(HttpHeaders.AUTHORIZATION).substring("Bearer ".length());
    }

    private String registerOtherAccount() throws Exception {
        String name = "proxy-" + UUID.randomUUID().toString().substring(0, 8);
        HttpHeaders json = new HttpHeaders();
        json.setContentType(MediaType.APPLICATION_JSON);
        assertEquals(HttpStatus.CREATED, call(HttpMethod.POST, "/api/v1/auth/register",
                Map.of("username", name, "password", "other-password-1", "email", name + "@example.test"), json).getStatusCode());
        ResponseEntity<String> login = call(HttpMethod.POST, "/api/v1/auth/login",
                Map.of("username", name, "password", "other-password-1"), json);
        return ok(login).path("data").path("token").asText();
    }
}
