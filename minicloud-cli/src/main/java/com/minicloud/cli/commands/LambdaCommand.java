package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.http.ApiClient;
import com.minicloud.cli.http.ApiResponse;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Command(name = "lambda", description = "Deploy, invoke and inspect serverless functions.",
        subcommands = {LambdaCommand.ListFunctions.class, LambdaCommand.Create.class, LambdaCommand.Invoke.class,
                LambdaCommand.Logs.class, LambdaCommand.Delete.class, LambdaCommand.Enable.class,
                LambdaCommand.Disable.class, LambdaCommand.Trigger.class})
public class LambdaCommand {

    static final String BASE = "/api/v1/lambda";
    static final String TRIGGERS = "/api/v1/storage/triggers";

    /** The runtimes the server can run; it rejects anything else. */
    enum Runtime { PYTHON, NODE, JAVA, BASH, DOCKER }

    @Command(name = "list", description = "List functions.")
    static class ListFunctions extends BaseCommand {

        @Override
        protected void run() {
            JsonNode functions = expectSuccess(api().get(BASE), "Listing functions").data();
            if (printedAsJson(functions)) {
                return;
            }
            if (functions.isEmpty()) {
                out().line("No functions. Create one with: minicloud lambda create --name hello --code-file hello.py --bucket code");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode f : functions) {
                rows.add(List.of(text(f, "name"), text(f, "runtime"), text(f, "handler"), text(f, "memoryMb") + " MB",
                        text(f, "timeoutSec") + " s", out().state(text(f, "status")), text(f, "invocationCount")));
            }
            out().table("Functions", List.of("NAME", "RUNTIME", "HANDLER", "MEMORY", "TIMEOUT", "STATUS", "INVOCATIONS"), rows);
        }
    }

    @Command(name = "create", description = {
            "Register a function. Its code is an object in a bucket;",
            "with --code-file the file is uploaded to --bucket first."})
    static class Create extends BaseCommand {

        @Option(names = {"-n", "--name"}, required = true)
        String name;

        @Option(names = {"-r", "--runtime"}, defaultValue = "PYTHON",
                description = "One of: ${COMPLETION-CANDIDATES} (default: ${DEFAULT-VALUE}).")
        Runtime runtime;

        @Option(names = "--handler", description = "Entry file name (default: the code object's file name).")
        String handler;

        @Option(names = {"-b", "--bucket"}, required = true, description = "Bucket that holds (or will hold) the code.")
        String bucket;

        @Option(names = {"-k", "--key"}, description = "Object key of the code (default: the --code-file name).")
        String key;

        @Option(names = {"-f", "--code-file"}, paramLabel = "FILE", description = "Local source file to upload first.")
        Path codeFile;

        @Option(names = "--memory", defaultValue = "128", paramLabel = "MB", description = "Memory limit (default: ${DEFAULT-VALUE} MB).")
        int memoryMb;

        @Option(names = "--timeout", defaultValue = "30", paramLabel = "SECONDS", description = "Run time limit (default: ${DEFAULT-VALUE}s).")
        int timeoutSec;

        @Option(names = {"-d", "--description"})
        String description;

        @Option(names = {"-e", "--env"}, paramLabel = "KEY=VALUE", description = "Environment variable; repeat for more.")
        Map<String, String> environment;

        @Override
        protected void run() throws IOException {
            String bucketName = bucketName(bucket);
            String objectKey = key;
            if (codeFile != null) {
                if (!Files.isRegularFile(codeFile)) {
                    throw new CliException("No such file: " + codeFile);
                }
                objectKey = key != null ? key : codeFile.getFileName().toString();
                JsonNode task = expectSuccess(api().postFile(S3Command.BUCKETS + "/" + ApiClient.encode(bucketName) + "/upload",
                        codeFile, objectKey), "Uploading " + codeFile.getFileName()).data();
                TaskWaiter.waitForSuccess(api(), task.path("id").asText(), Duration.ofSeconds(60), "Upload of " + objectKey);
            } else if (objectKey == null) {
                throw new CliException("Give the code with --code-file FILE, or point at an uploaded object with --key KEY.");
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", name);
            body.put("description", description);
            body.put("runtime", runtime.name());
            body.put("handler", handler != null ? handler : objectKey);
            body.put("s3Bucket", bucketName);
            body.put("s3Key", objectKey);
            body.put("memoryMb", memoryMb);
            body.put("timeoutSec", timeoutSec);
            body.put("environmentConfig", environmentConfig());

            JsonNode created = expectSuccess(api().postJson(BASE, body), "Creating function " + name).data();
            if (!printedAsJson(created)) {
                out().success("Function " + name + " created (" + runtime + ", code s3://" + bucketName + "/" + objectKey + ").");
                out().line("Invoke it with: minicloud lambda invoke " + name + " --payload '{}'");
            }
        }

        private String environmentConfig() {
            if (environment == null || environment.isEmpty()) {
                return null;
            }
            List<String> pairs = new ArrayList<>();
            environment.forEach((k, v) -> {
                if (k.contains(",") || k.contains("=") || v.contains(",")) {
                    throw new CliException("Environment keys and values cannot contain ',' (and keys cannot contain '='): " + k);
                }
                pairs.add(k + "=" + v);
            });
            return String.join(",", pairs);
        }
    }

    @Command(name = "invoke", description = "Run a function and print what it wrote to stdout.")
    static class Invoke extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Option(names = {"-p", "--payload"}, description = "Text passed to the function on stdin, usually JSON.")
        String payload;

        @Option(names = "--payload-file", paramLabel = "FILE", description = "Read the payload from a file.")
        Path payloadFile;

        @Override
        protected void run() throws IOException {
            if (payload != null && payloadFile != null) {
                throw new CliException("Use either --payload or --payload-file, not both.");
            }
            String body = payloadFile != null ? Files.readString(payloadFile, StandardCharsets.UTF_8)
                    : payload != null ? payload : "{}";

            ApiResponse response = api().postText(BASE + "/invoke/" + ApiClient.encode(name), body, "application/json");
            String exitHeader = response.headers().firstValue("X-Lambda-Exit-Code").orElse(null);
            if (exitHeader == null) {
                // No exit code header: the function never ran (unknown name, disabled, rate limited ...).
                expectSuccess(response, "Invoking " + name);
            }
            int exitCode = exitHeader != null ? Integer.parseInt(exitHeader) : 0;
            long durationMs = response.headers().firstValue("X-Lambda-Duration-Ms").map(Long::parseLong).orElse(-1L);

            if (json) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("function", name);
                result.put("exitCode", exitCode);
                result.put("durationMs", durationMs);
                result.put("output", response.json().isMissingNode() ? response.bodyText() : response.json());
                out().json(result);
            } else {
                out().line(response.bodyText().stripTrailing());
                out().note(name + " exited with " + exitCode + " in " + durationMs + " ms");
            }
            if (exitCode != 0) {
                throw new CliException("Function " + name + " failed with exit code " + exitCode, exitCode);
            }
        }
    }

    @Command(name = "logs", description = "Show recent invocations of a function, newest first.")
    static class Logs extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Option(names = {"-n", "--limit"}, defaultValue = "20", description = "How many invocations (default: ${DEFAULT-VALUE}).")
        int limit;

        @Option(names = "--output", description = "Also print each invocation's output.")
        boolean showOutput;

        @Override
        protected void run() {
            JsonNode logs = expectSuccess(api().get(BASE + "/" + ApiClient.encode(name) + "/logs?size=" + limit),
                    "Reading logs of " + name).data();
            if (printedAsJson(logs)) {
                return;
            }
            if (logs.isEmpty()) {
                out().line(name + " has not been invoked yet.");
                return;
            }
            if (showOutput) {
                for (JsonNode log : logs) {
                    out().heading(text(log, "timestamp") + "  " + out().state(text(log, "status"))
                            + "  exit " + text(log, "exitCode") + "  " + text(log, "durationMs") + " ms");
                    printIfPresent(log.path("output").asText(""));
                    printIfPresent(log.path("errorOutput").asText(""));
                }
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode log : logs) {
                rows.add(List.of(text(log, "timestamp"), out().state(text(log, "status")), text(log, "exitCode"),
                        text(log, "durationMs") + " ms", firstLine(log.path("output").asText(""))));
            }
            out().table("Invocations of " + name, List.of("TIME", "STATUS", "EXIT", "DURATION", "OUTPUT"), rows);
        }

        private void printIfPresent(String text) {
            if (!text.isBlank()) {
                out().line(text.stripTrailing().indent(4).stripTrailing());
            }
        }

        private static String firstLine(String text) {
            String trimmed = text.strip();
            int newline = trimmed.indexOf('\n');
            return newline >= 0 ? trimmed.substring(0, newline) + " ..." : trimmed;
        }
    }

    @Command(name = "delete", description = "Delete a function.")
    static class Delete extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Override
        protected void run() {
            expectSuccess(api().delete(BASE + "/" + ApiClient.encode(name)), "Deleting " + name);
            if (!printedAsJson(Map.of("function", name, "deleted", true))) {
                out().success("Function " + name + " deleted.");
            }
        }
    }

    @Command(name = "enable", description = "Allow a disabled function to run again.")
    static class Enable extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Override
        protected void run() {
            expectSuccess(api().putJson(BASE + "/" + ApiClient.encode(name) + "/enable", Map.of()), "Enabling " + name);
            if (!printedAsJson(Map.of("function", name, "status", "ACTIVE"))) {
                out().success("Function " + name + " is " + out().state("ACTIVE"));
            }
        }
    }

    @Command(name = "disable", description = "Stop a function from being invoked.")
    static class Disable extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Override
        protected void run() {
            expectSuccess(api().putJson(BASE + "/" + ApiClient.encode(name) + "/disable", Map.of()), "Disabling " + name);
            if (!printedAsJson(Map.of("function", name, "status", "DISABLED"))) {
                out().success("Function " + name + " is " + out().state("DISABLED"));
            }
        }
    }

    @Command(name = "trigger", description = "Run a function automatically when objects land in a bucket.",
            subcommands = {TriggerAdd.class, TriggerList.class, TriggerDelete.class})
    static class Trigger {
    }

    @Command(name = "add", description = "Invoke FUNCTION for events in BUCKET.")
    static class TriggerAdd extends BaseCommand {

        @Parameters(index = "0", paramLabel = "BUCKET")
        String bucket;

        @Parameters(index = "1", paramLabel = "FUNCTION")
        String function;

        @Option(names = "--event", defaultValue = "s3:ObjectCreated:*", paramLabel = "EVENT",
                description = "S3 event pattern; repeat for more (default: ${DEFAULT-VALUE}).")
        List<String> events;

        @Override
        protected void run() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("bucketName", bucketName(bucket));
            body.put("functionName", function);
            body.put("events", events);
            body.put("enabled", true);
            JsonNode trigger = expectSuccess(api().postJson(TRIGGERS, body), "Creating trigger").data();
            if (!printedAsJson(trigger)) {
                out().success("Trigger " + text(trigger, "id") + ": s3://" + bucketName(bucket) + " " + events + " -> " + function);
            }
        }
    }

    @Command(name = "list", description = "List triggers, optionally for one bucket.")
    static class TriggerList extends BaseCommand {

        @Parameters(paramLabel = "BUCKET", arity = "0..1")
        String bucket;

        @Override
        protected void run() {
            String path = bucket == null ? TRIGGERS : TRIGGERS + "?bucketName=" + ApiClient.encode(bucketName(bucket));
            JsonNode triggers = expectSuccess(api().get(path), "Listing triggers").data();
            if (printedAsJson(triggers)) {
                return;
            }
            if (triggers.isEmpty()) {
                out().line("No triggers.");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode t : triggers) {
                List<String> events = new ArrayList<>();
                t.path("events").forEach(e -> events.add(e.asText()));
                rows.add(List.of(text(t, "id"), text(t, "bucketName"), text(t, "functionName"), String.join(",", events),
                        out().state(t.path("enabled").asBoolean() ? "ENABLED" : "DISABLED")));
            }
            out().table("Triggers", List.of("ID", "BUCKET", "FUNCTION", "EVENTS", "STATE"), rows);
        }
    }

    @Command(name = "delete", description = "Delete a trigger.")
    static class TriggerDelete extends BaseCommand {

        @Parameters(paramLabel = "TRIGGER_ID")
        String id;

        @Override
        protected void run() {
            expectSuccess(api().delete(TRIGGERS + "/" + ApiClient.encode(id)), "Deleting trigger " + id);
            if (!printedAsJson(Map.of("triggerId", id, "deleted", true))) {
                out().success("Trigger " + id + " deleted.");
            }
        }
    }
}
