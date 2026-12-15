package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.MiniCloudCli;
import com.minicloud.cli.config.ConfigStore;
import com.minicloud.cli.http.ApiClient;
import com.minicloud.cli.http.ApiResponse;
import com.minicloud.cli.output.Printer;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.util.concurrent.Callable;

/**
 * Shared plumbing for every leaf command: the {@code --json} switch, access to the
 * config store and API client owned by {@link MiniCloudCli}, and turning a failed
 * response into a {@link CliException} with the server's own message.
 */
public abstract class BaseCommand implements Callable<Integer> {

    @Spec
    protected CommandSpec spec;

    @Option(names = "--json", description = "Print the raw JSON response instead of a formatted view.")
    protected boolean json;

    private Printer printer;

    @Override
    public final Integer call() throws Exception {
        run();
        return 0;
    }

    protected abstract void run() throws Exception;

    protected MiniCloudCli cli() {
        return (MiniCloudCli) spec.root().userObject();
    }

    protected ConfigStore configStore() {
        return cli().configStore();
    }

    protected ApiClient api() {
        return cli().apiClient();
    }

    protected Printer out() {
        if (printer == null) {
            printer = new Printer(spec.commandLine());
        }
        return printer;
    }

    /** Returns the response if it succeeded, otherwise fails the command with the server's reason. */
    protected ApiResponse expectSuccess(ApiResponse response, String action) {
        if (response.isSuccess()) {
            return response;
        }
        String loginHint = " Log in first with: minicloud auth login -u <username>";
        String hint = switch (response.status()) {
            case 401 -> loginHint;
            // Without a token the server's security chain answers 403, not 401.
            case 403 -> configStore().effective().isAuthenticated() ? " Your user is not allowed to do this." : " You are not logged in." + loginHint;
            case 429 -> " Too many requests; wait a minute and retry.";
            default -> "";
        };
        String reason = response.errorMessage();
        String detail = reason.equals("HTTP " + response.status()) ? "" : ": " + reason + ".";
        throw new CliException(action + " failed (HTTP " + response.status() + ")" + detail + hint);
    }

    /** Prints JSON when {@code --json} is set; returns true so callers can stop there. */
    protected boolean printedAsJson(Object value) {
        if (json) {
            out().json(value);
        }
        return json;
    }

    protected static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? "-" : value.asText();
    }

    /** Accepts both {@code my-bucket} and {@code s3://my-bucket/}. */
    protected static String bucketName(String value) {
        String name = value.startsWith("s3://") ? value.substring("s3://".length()) : value;
        while (name.endsWith("/")) {
            name = name.substring(0, name.length() - 1);
        }
        if (name.isBlank()) {
            throw new CliException("Bucket name is empty");
        }
        return name;
    }

    protected static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format("%.1f %s", value, units[unit]);
    }
}
