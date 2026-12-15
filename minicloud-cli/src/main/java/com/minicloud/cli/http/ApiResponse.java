package com.minicloud.cli.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.net.http.HttpHeaders;

/**
 * An HTTP response from the MiniCloud API. Most endpoints wrap their payload as
 * {@code {"success": ..., "message": ..., "data": ...}}; {@link #data()} unwraps it.
 *
 * @param status HTTP status code
 * @param json   parsed body, or a missing node when the body is not JSON
 * @param body   raw body bytes (used for downloads)
 */
public record ApiResponse(int status, JsonNode json, byte[] body, HttpHeaders headers) {

    public boolean isSuccess() {
        return status >= 200 && status < 300;
    }

    /** The {@code data} field when present, otherwise the whole JSON body. */
    public JsonNode data() {
        if (json.isObject() && json.has("data")) {
            return json.get("data");
        }
        return json;
    }

    public String bodyText() {
        return new String(body, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The server's own explanation of a failure, or a generic one. */
    public String errorMessage() {
        for (String field : new String[]{"message", "error", "detail"}) {
            JsonNode node = json.path(field);
            if (node.isTextual() && !node.asText().isBlank()) {
                return node.asText();
            }
        }
        String text = bodyText().strip();
        if (!text.isEmpty() && text.length() <= 300) {
            return text;
        }
        return "HTTP " + status;
    }

    static JsonNode missing() {
        return MissingNode.getInstance();
    }
}
