package com.minicloud.api.config;

import java.util.Arrays;
import java.util.List;

/** Parses the {@code minicloud.cors.allowed-origins} setting shared by CORS and WebSockets. */
final class AllowedOrigins {

    static final String LOCALHOST = "http://localhost:*,http://127.0.0.1:*";

    private AllowedOrigins() {
    }

    /** Splits a comma-separated list; a blank setting allows no browser origin at all. */
    static List<String> parse(String setting) {
        if (setting == null || setting.isBlank()) {
            return List.of();
        }
        return Arrays.stream(setting.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
    }
}
