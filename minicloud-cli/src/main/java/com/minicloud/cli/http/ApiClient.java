package com.minicloud.cli.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.cli.CliException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Thin client for the MiniCloud REST API on top of the JDK's {@link HttpClient}.
 * Every call sends the bearer token when one is configured and returns the response
 * as-is; callers decide what a failure means for their command.
 */
public class ApiClient {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final String endpoint;
    private final String token;

    public ApiClient(HttpClient http, ObjectMapper mapper, String endpoint, String token) {
        this.http = http;
        this.mapper = mapper;
        this.endpoint = endpoint;
        this.token = token;
    }

    public String endpoint() {
        return endpoint;
    }

    public String token() {
        return token;
    }

    public ApiResponse get(String path) {
        return send(request(path).GET());
    }

    public ApiResponse delete(String path) {
        return send(request(path).DELETE());
    }

    public ApiResponse post(String path) {
        return send(request(path).POST(HttpRequest.BodyPublishers.noBody()));
    }

    public ApiResponse postJson(String path, Object body) {
        return send(request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body))));
    }

    public ApiResponse putJson(String path, Object body) {
        return send(request(path)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(toJson(body))));
    }

    /** Sends a raw text body, e.g. a Lambda payload that should reach the function untouched. */
    public ApiResponse postText(String path, String body, String contentType) {
        return send(request(path)
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    /** Uploads a local file as the multipart form field {@code file}. */
    public ApiResponse postFile(String path, Path file, String fileName) {
        String boundary = "minicloud-" + UUID.randomUUID();
        List<byte[]> parts = new ArrayList<>();
        try {
            parts.add(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName.replace("\"", "") + "\"\r\n"
                    + "Content-Type: " + contentTypeOf(file) + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            parts.add(Files.readAllBytes(file));
            parts.add(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new CliException("Could not read " + file + ": " + e.getMessage());
        }
        return send(request(path)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArrays(parts)));
    }

    /** Percent-encodes one path segment or query value. */
    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json");
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        return builder;
    }

    private ApiResponse send(HttpRequest.Builder builder) {
        HttpRequest request = builder.build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return new ApiResponse(response.statusCode(), parse(response.body()), response.body(), response.headers());
        } catch (ConnectException | HttpConnectTimeoutException e) {
            throw new CliException("Cannot reach MiniCloud at " + endpoint
                    + ". Is the server running? Start it with: java -jar minicloud-api/target/minicloud-api-1.0.0.jar --mode=WEB");
        } catch (HttpTimeoutException e) {
            throw new CliException("MiniCloud did not answer " + request.method() + " " + request.uri().getPath()
                    + " within " + REQUEST_TIMEOUT.toSeconds() + "s");
        } catch (IOException e) {
            throw new CliException("Request to " + request.uri() + " failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CliException("Interrupted while waiting for MiniCloud");
        }
    }

    private JsonNode parse(byte[] body) {
        if (body == null || body.length == 0) {
            return ApiResponse.missing();
        }
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            return ApiResponse.missing();
        }
    }

    private String toJson(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new CliException("Could not encode request body: " + e.getMessage());
        }
    }

    private static String contentTypeOf(Path file) {
        try {
            String probed = Files.probeContentType(file);
            if (probed != null) {
                return probed;
            }
        } catch (IOException ignored) {
            // fall through to the generic type
        }
        return "application/octet-stream";
    }
}
