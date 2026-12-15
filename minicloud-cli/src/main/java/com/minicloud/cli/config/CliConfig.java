package com.minicloud.cli.config;

/**
 * Settings the CLI keeps between runs: which MiniCloud server to talk to and the
 * credentials from the last {@code auth login}.
 */
public record CliConfig(String endpoint, String token, String username, String accountId) {

    public static final String DEFAULT_ENDPOINT = "http://localhost:8080";

    public static CliConfig defaults() {
        return new CliConfig(DEFAULT_ENDPOINT, null, null, null);
    }

    public CliConfig {
        endpoint = normalizeEndpoint(endpoint);
    }

    public boolean isAuthenticated() {
        return token != null && !token.isBlank();
    }

    public CliConfig withEndpoint(String newEndpoint) {
        return new CliConfig(newEndpoint, token, username, accountId);
    }

    public CliConfig withToken(String newToken) {
        return new CliConfig(endpoint, newToken, username, accountId);
    }

    public CliConfig withLogin(String newToken, String newUsername, String newAccountId) {
        return new CliConfig(endpoint, newToken, newUsername, newAccountId);
    }

    public CliConfig withoutCredentials() {
        return new CliConfig(endpoint, null, null, null);
    }

    static String normalizeEndpoint(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_ENDPOINT;
        }
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
