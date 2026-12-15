package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.MiniCloudCli;
import com.minicloud.cli.config.ConfigStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import picocli.CommandLine;
import picocli.CommandLine.Help.Ansi;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real {@code minicloud} CLI in-process against the real server on its random
 * port, so a change to either side that breaks the other fails the build. Each test uses
 * its own CLI config directory and logs in through the CLI itself.
 */
class CliAgainstRunningServerIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @LocalServerPort
    int port;

    @TempDir
    Path workDir;

    private ConfigStore store;

    record Run(int exitCode, String out, String err) {
        @Override
        public String toString() {
            return "exit=" + exitCode + "\n--- out ---\n" + out + "--- err ---\n" + err;
        }
    }

    @BeforeEach
    void logInThroughTheCli() {
        store = new ConfigStore(workDir.resolve("cli-config"), Map.of());
        Run endpoint = cli("config", "set-endpoint", "http://localhost:" + port);
        assertEquals(0, endpoint.exitCode(), endpoint::toString);
        Run login = cli("auth", "login", "-u", "admin", "-p", "admin123");
        assertEquals(0, login.exitCode(), login::toString);
    }

    private Run cli(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = MiniCloudCli.commandLine(store);
        commandLine.setColorScheme(CommandLine.Help.defaultColorScheme(Ansi.OFF));
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        int exitCode = commandLine.execute(args);
        return new Run(exitCode, out.toString(), err.toString());
    }

    @Test
    void whoamiReportsTheSeededAdmin() throws Exception {
        Run whoami = cli("auth", "whoami", "--json");
        assertEquals(0, whoami.exitCode(), whoami::toString);
        JsonNode me = objectMapper.readTree(whoami.out());
        assertEquals("admin", me.path("username").asText(), whoami::toString);
        assertEquals(ADMIN_ACCOUNT_ID, me.path("accountId").asText(), whoami::toString);
    }

    @Test
    void s3RoundTripThroughTheCli() throws Exception {
        String bucket = "cli-" + UUID.randomUUID().toString().substring(0, 8);
        byte[] content = ("hello from the java cli " + bucket).getBytes(StandardCharsets.UTF_8);
        Path file = workDir.resolve("greeting.txt");
        Files.write(file, content);

        assertSucceeded(cli("s3", "mb", bucket));
        assertSucceeded(cli("s3", "upload", bucket, file.toString()));

        Run objects = cli("s3", "ls", bucket);
        assertSucceeded(objects);
        assertTrue(objects.out().contains("greeting.txt"), objects::toString);

        Path downloaded = workDir.resolve("back.txt");
        assertSucceeded(cli("s3", "download", bucket, "greeting.txt", "-o", downloaded.toString()));
        assertArrayEquals(content, Files.readAllBytes(downloaded));

        Run removeNonEmpty = cli("s3", "rb", bucket);
        assertEquals(1, removeNonEmpty.exitCode(), "a bucket with objects must not be removable: " + removeNonEmpty);

        assertSucceeded(cli("s3", "rm", bucket, "greeting.txt"));
        assertSucceeded(cli("s3", "rb", bucket));
        Run buckets = cli("s3", "ls");
        assertSucceeded(buckets);
        assertTrue(!buckets.out().contains(bucket), buckets::toString);
    }

    @Test
    void ec2LifecycleThroughTheCli() throws Exception {
        String name = "cli-vm-" + UUID.randomUUID().toString().substring(0, 6);
        String workload = System.getProperty("os.name").toLowerCase().contains("win") ? "ping -n 60 127.0.0.1" : "sleep 60";

        Run launch = cli("ec2", "launch", "--name", name, "--command", workload, "--json");
        assertSucceeded(launch);
        JsonNode instance = objectMapper.readTree(launch.out());
        assertEquals("RUNNING", instance.path("state").asText(), launch::toString);
        String id = instance.path("id").asText();

        Run list = cli("ec2", "list");
        assertSucceeded(list);
        assertTrue(list.out().contains(name), list::toString);

        assertSucceeded(cli("ec2", "terminate", id));
        Run describe = cli("ec2", "describe", id, "--json");
        assertSucceeded(describe);
        assertEquals("TERMINATED", objectMapper.readTree(describe.out()).path("state").asText(), describe::toString);
    }

    @Test
    void aJavaFunctionRunsWithItsInputExitCodeAndLargeOutput() throws Exception {
        String name = "cli-java-" + UUID.randomUUID().toString().substring(0, 6);
        String bucket = "cli-code-" + UUID.randomUUID().toString().substring(0, 6);
        Path code = Files.writeString(workDir.resolve("Shout.java"), """
                public class Shout {
                    public static void main(String[] args) throws Exception {
                        String input = new String(System.in.readAllBytes());
                        System.out.println("z".repeat(300_000));
                        System.out.println("input=" + input);
                        System.exit(7);
                    }
                }
                """);
        assertSucceeded(cli("s3", "mb", bucket));
        assertSucceeded(cli("lambda", "create", "--name", name, "--runtime", "JAVA", "--bucket", bucket,
                "--code-file", code.toString()));

        Run invoke = cli("lambda", "invoke", name, "--payload", "{\"n\":42}");
        assertEquals(7, invoke.exitCode(), () -> invoke.toString().substring(0, Math.min(2000, invoke.toString().length())));
        assertTrue(invoke.out().contains("input={\"n\":42}"), "the function's own output should come back");
        assertTrue(invoke.out().contains("z".repeat(300_000)), "large output must not be cut off or hang");

        assertSucceeded(cli("lambda", "delete", name));
    }

    @Test
    void aRuntimeTheServerCannotRunIsRejected() throws Exception {
        ResponseEntity<String> response = call(HttpMethod.POST, "/api/v1/lambda",
                Map.of("name", "ruby-fn", "runtime", "RUBY", "s3Bucket", "b", "s3Key", "main.rb"), loginAsSeededAdmin());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode(), response.getBody());
        assertTrue(response.getBody().contains("Supported: [JAVA, NODE, PYTHON, BASH, DOCKER]"), response.getBody());
    }

    @Test
    void aDisabledFunctionIsNotReportedAsSuccessful() {
        String name = "cli-fn-" + UUID.randomUUID().toString().substring(0, 6);
        String bucket = "cli-code-" + UUID.randomUUID().toString().substring(0, 6);
        assertSucceeded(cli("s3", "mb", bucket));
        assertSucceeded(cli("lambda", "create", "--name", name, "--bucket", bucket, "--key", "main.py"));
        assertSucceeded(cli("lambda", "disable", name));

        Run invoke = cli("lambda", "invoke", name);
        assertTrue(invoke.exitCode() != 0, "invoking a disabled function must fail: " + invoke);
        assertTrue(invoke.out().contains("DISABLED"), invoke::toString);

        assertSucceeded(cli("lambda", "enable", name));
        Run list = cli("lambda", "list");
        assertSucceeded(list);
        assertTrue(list.out().contains(name) && list.out().contains("ACTIVE"), list::toString);
        assertSucceeded(cli("lambda", "delete", name));
        assertSucceeded(cli("s3", "rb", bucket));
    }

    @Test
    void billingAndMetricsThroughTheCli() throws Exception {
        Run estimate = cli("billing", "estimate", "-t", "T2_MICRO", "--json");
        assertSucceeded(estimate);
        assertTrue(objectMapper.readTree(estimate.out()).path("perHour").asDouble() > 0, estimate::toString);

        assertSucceeded(cli("billing", "summary"));
        assertSucceeded(cli("billing", "recommendations"));

        Run metrics = cli("watch", "metrics", "--count", "1");
        assertSucceeded(metrics);
        assertTrue(metrics.out().contains("CPU"), metrics::toString);
    }

    @Test
    void benchmarksAreMeasuredNotMadeUp() throws Exception {
        Run server = cli("bench", "server", "-n", "100", "--json");
        assertSucceeded(server);
        JsonNode results = objectMapper.readTree(server.out()).path("results");
        assertEquals(5, results.size(), server::toString);
        for (JsonNode measurement : results) {
            assertTrue(measurement.path("opsPerSecond").asDouble() > 0, server::toString);
            assertTrue(measurement.path("p50Micros").asDouble() <= measurement.path("p99Micros").asDouble(), server::toString);
        }

        Run http = cli("bench", "http", "-c", "2", "-n", "40", "--warmup", "5", "--json");
        assertSucceeded(http);
        assertEquals(40, objectMapper.readTree(http.out()).path("statusCodes").path("200").asInt(), http::toString);
    }

    @Test
    void watchTasksStreamsAnUploadOverTheWebSocket() throws Exception {
        String bucket = "watch-" + UUID.randomUUID().toString().substring(0, 8);
        assertSucceeded(cli("s3", "mb", bucket));
        Path file = workDir.resolve("watched.txt");
        Files.writeString(file, "watched");

        CompletableFuture<Run> watcher = CompletableFuture.supplyAsync(
                () -> cli("watch", "tasks", "--max-events", "1", "--timeout", "30", "--json"));

        // The watcher connects asynchronously; keep generating task events until it has seen one.
        for (int i = 0; i < 20 && !watcher.isDone(); i++) {
            assertSucceeded(cli("s3", "upload", bucket, file.toString(), "--key", "watched-" + i + ".txt"));
            Thread.sleep(500);
        }
        Run watched = watcher.get(30, TimeUnit.SECONDS);
        assertSucceeded(watched);
        JsonNode event = objectMapper.readTree(watched.out().lines().findFirst().orElse("{}"));
        assertEquals("S3_UPLOAD", event.path("type").asText(), watched::toString);
    }

    private static void assertSucceeded(Run run) {
        assertEquals(0, run.exitCode(), run::toString);
    }
}
