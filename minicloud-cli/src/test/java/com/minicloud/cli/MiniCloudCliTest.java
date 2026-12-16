package com.minicloud.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.cli.FakeMiniCloud.Reply;
import com.minicloud.cli.config.CliConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiniCloudCliTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path home;

    private FakeMiniCloud server;
    private CliRunner cli;

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeMiniCloud();
        cli = new CliRunner(home.resolve(".minicloud"));
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private void loggedIn() {
        cli.store().save(new CliConfig(server.url(), "test-token", "alice", "123456789012"));
    }

    @Test
    void versionAndHelpWorkWithoutAServer() {
        CliRunner.Result version = cli.run("--version");
        assertEquals(0, version.exitCode(), version::toString);
        assertTrue(version.out().contains("MiniCloud CLI"), version::toString);

        CliRunner.Result help = cli.run("--help");
        assertEquals(0, help.exitCode(), help::toString);
        for (String command : new String[]{"config", "auth", "ec2", "s3", "lambda", "billing", "autoscaling", "chaos", "watch", "bench"}) {
            assertTrue(help.out().contains(command), "help should list " + command);
        }
    }

    @Test
    void groupWithoutSubcommandIsAUsageError() {
        CliRunner.Result result = cli.run("s3");
        assertEquals(2, result.exitCode(), result::toString);
        assertTrue(result.err().contains("Missing required subcommand"), result::toString);
    }

    @Test
    void setEndpointIsStoredAndTheTokenIsNeverPrinted() throws Exception {
        CliRunner.Result set = cli.run("config", "set-endpoint", "http://example.test:9090/", "--token", "secret-token-123");
        assertEquals(0, set.exitCode(), set::toString);

        CliConfig stored = cli.store().loadStored();
        assertEquals("http://example.test:9090", stored.endpoint(), "trailing slash is dropped");
        assertEquals("secret-token-123", stored.token());

        CliRunner.Result view = cli.run("config", "view");
        CliRunner.Result viewJson = cli.run("config", "view", "--json");
        assertFalse(view.out().contains("secret-token-123"), view::toString);
        assertFalse(viewJson.out().contains("secret-token-123"), viewJson::toString);
        assertTrue(MAPPER.readTree(viewJson.out()).path("authenticated").asBoolean());
    }

    @Test
    void loginPostsCredentialsAndStoresTheToken() throws Exception {
        cli.run("config", "set-endpoint", server.url());
        server.onJson("POST /api/v1/auth/login",
                "{\"success\":true,\"data\":{\"token\":\"jwt-abc\",\"accountId\":\"123456789012\",\"role\":\"ADMIN\"}}");

        CliRunner.Result result = cli.run("auth", "login", "-u", "alice", "-p", "pw-1");
        assertEquals(0, result.exitCode(), result::toString);

        JsonNode body = MAPPER.readTree(server.only("POST", "/api/v1/auth/login").bodyText());
        assertEquals("alice", body.path("username").asText());
        assertEquals("pw-1", body.path("password").asText());

        CliConfig stored = cli.store().loadStored();
        assertEquals("jwt-abc", stored.token());
        assertEquals("alice", stored.username());
        assertEquals("123456789012", stored.accountId());
        assertFalse(Files.readString(cli.store().file()).contains("pw-1"), "the password must never be written to disk");
    }

    @Test
    void failedLoginShowsTheServerReasonAndKeepsNoToken() {
        cli.run("config", "set-endpoint", server.url());
        server.on("POST /api/v1/auth/login", Reply.json(401, "{\"success\":false,\"message\":\"Invalid credentials\"}"));

        CliRunner.Result result = cli.run("auth", "login", "-u", "alice", "-p", "wrong");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("Invalid credentials"), result::toString);
        assertNull(cli.store().loadStored().token());
    }

    @Test
    void logoutForgetsTheToken() {
        loggedIn();
        CliRunner.Result result = cli.run("auth", "logout");
        assertEquals(0, result.exitCode(), result::toString);
        assertFalse(cli.store().loadStored().isAuthenticated());
    }

    @Test
    void ec2ListSendsTheBearerTokenAndPrintsATable() {
        loggedIn();
        server.onJson("GET /api/v1/compute/instances", "{\"success\":true,\"data\":[{\"id\":\"i-1\",\"name\":\"web-1\","
                + "\"type\":\"T2_MICRO\",\"state\":\"RUNNING\",\"privateIp\":\"10.0.1.5\",\"pid\":4242,\"uptimeSeconds\":75}]}");

        CliRunner.Result result = cli.run("ec2", "list");
        assertEquals(0, result.exitCode(), result::toString);
        assertEquals("Bearer test-token", server.only("GET", "/api/v1/compute/instances").header("Authorization"));
        assertTrue(result.out().contains("web-1") && result.out().contains("RUNNING") && result.out().contains("1m 15s"),
                result::toString);
    }

    @Test
    void ec2LaunchWaitsForTheTaskAndShowsTheInstance() throws Exception {
        loggedIn();
        server.on("POST /api/v1/compute/instances/launch",
                Reply.json(202, "{\"success\":true,\"data\":{\"id\":\"task-1\",\"status\":\"PENDING\"}}"));
        server.onJson("GET /api/v1/tasks", "{\"success\":true,\"data\":[{\"id\":\"task-1\",\"status\":\"COMPLETED\"}]}");
        server.onJson("GET /api/v1/compute/instances",
                "{\"success\":true,\"data\":[{\"id\":\"i-9\",\"name\":\"web-1\",\"state\":\"RUNNING\",\"pid\":7}]}");

        CliRunner.Result result = cli.run("ec2", "launch", "--name", "web-1", "--type", "T2_SMALL", "--command", "sleep 60");
        assertEquals(0, result.exitCode(), result::toString);
        assertTrue(result.out().contains("Launched web-1") && result.out().contains("i-9"), result::toString);

        JsonNode body = MAPPER.readTree(server.only("POST", "/api/v1/compute/instances/launch").bodyText());
        assertEquals("web-1", body.path("name").asText());
        assertEquals("T2_SMALL", body.path("type").asText());
        assertEquals("sleep 60", body.path("command").asText());
    }

    @Test
    void ec2LaunchReportsAFailedTask() {
        loggedIn();
        server.on("POST /api/v1/compute/instances/launch",
                Reply.json(202, "{\"success\":true,\"data\":{\"id\":\"task-2\",\"status\":\"PENDING\"}}"));
        server.onJson("GET /api/v1/tasks", "{\"success\":true,\"data\":[{\"id\":\"task-2\",\"status\":\"FAILED\","
                + "\"errorDetails\":\"Quota exceeded\"}]}");

        CliRunner.Result result = cli.run("ec2", "launch", "--name", "web-2");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("Quota exceeded"), result::toString);
    }

    @Test
    void ec2ExecPassesTheCommandsExitCodeThrough() {
        loggedIn();
        server.onJson("POST /api/v1/compute/instances/i-1/exec",
                "{\"success\":true,\"data\":{\"stdout\":\"hello\\n\",\"stderr\":\"\",\"exitCode\":3,\"timedOut\":false}}");

        CliRunner.Result result = cli.run("ec2", "exec", "i-1", "echo", "hello");
        assertEquals(3, result.exitCode(), result::toString);
        assertTrue(result.out().contains("hello"), result::toString);
    }

    @Test
    void s3MakeBucketSendsTheNameAsAQueryParameter() {
        loggedIn();
        server.on("POST /api/v1/storage/buckets", Reply.json(201, "{\"success\":true,\"data\":{\"name\":\"photos\"}}"));

        CliRunner.Result result = cli.run("s3", "mb", "s3://photos/", "--retention-days", "7");
        assertEquals(0, result.exitCode(), result::toString);
        assertEquals("name=photos&retentionDays=7", server.only("POST", "/api/v1/storage/buckets").query());
    }

    @Test
    void s3UploadSendsMultipartAndWaitsForTheTask() throws Exception {
        loggedIn();
        Path file = home.resolve("notes.txt");
        Files.writeString(file, "hello from the cli");
        server.on("POST /api/v1/storage/buckets/docs/upload",
                Reply.json(202, "{\"success\":true,\"data\":{\"id\":\"task-u\",\"status\":\"PENDING\"}}"));
        server.onJson("GET /api/v1/tasks", "{\"success\":true,\"data\":[{\"id\":\"task-u\",\"status\":\"COMPLETED\"}]}");

        CliRunner.Result result = cli.run("s3", "upload", "docs", file.toString(), "--key", "renamed.txt");
        assertEquals(0, result.exitCode(), result::toString);

        FakeMiniCloud.Recorded upload = server.only("POST", "/api/v1/storage/buckets/docs/upload");
        assertTrue(upload.header("Content-Type").startsWith("multipart/form-data; boundary="), upload.header("Content-Type"));
        String body = upload.bodyText();
        assertTrue(body.contains("name=\"file\"; filename=\"renamed.txt\""), body);
        assertTrue(body.contains("hello from the cli"), body);
    }

    @Test
    void s3DownloadWritesTheExactBytes() throws Exception {
        loggedIn();
        byte[] content = "line 1\nline 2\n".getBytes(StandardCharsets.UTF_8);
        server.on("GET /api/v1/storage/buckets/docs/objects/reports/2026/q4.txt",
                new Reply(200, new String(content, StandardCharsets.UTF_8), Map.of("Content-Type", "text/plain")));

        Path target = home.resolve("downloads");
        Files.createDirectories(target);
        CliRunner.Result result = cli.run("s3", "download", "docs", "reports/2026/q4.txt", "-o", target.toString());
        assertEquals(0, result.exitCode(), result::toString);
        assertArrayEquals(content, Files.readAllBytes(target.resolve("q4.txt")));
    }

    @Test
    void lambdaCreateUploadsTheCodeThenRegistersTheFunction() throws Exception {
        loggedIn();
        Path code = home.resolve("hello.py");
        Files.writeString(code, "print('hi')\n");
        server.on("POST /api/v1/storage/buckets/code/upload",
                Reply.json(202, "{\"success\":true,\"data\":{\"id\":\"task-c\",\"status\":\"PENDING\"}}"));
        server.onJson("GET /api/v1/tasks", "{\"success\":true,\"data\":[{\"id\":\"task-c\",\"status\":\"COMPLETED\"}]}");
        server.on("POST /api/v1/lambda", Reply.json(201, "{\"message\":\"Function registered\",\"data\":{\"name\":\"hello\"}}"));

        CliRunner.Result result = cli.run("lambda", "create", "--name", "hello", "--runtime", "python",
                "--bucket", "code", "--code-file", code.toString(), "--env", "STAGE=dev", "--memory", "256");
        assertEquals(0, result.exitCode(), result::toString);

        JsonNode body = MAPPER.readTree(server.only("POST", "/api/v1/lambda").bodyText());
        assertEquals("hello", body.path("name").asText());
        assertEquals("PYTHON", body.path("runtime").asText());
        assertEquals("code", body.path("s3Bucket").asText());
        assertEquals("hello.py", body.path("s3Key").asText());
        assertEquals("hello.py", body.path("handler").asText());
        assertEquals(256, body.path("memoryMb").asInt());
        assertEquals("STAGE=dev", body.path("environmentConfig").asText());
    }

    @Test
    void lambdaInvokeSendsThePayloadAndFailsWithTheFunctionsExitCode() {
        loggedIn();
        server.on("POST /api/v1/lambda/invoke/hello", new Reply(500, "boom",
                Map.of("Content-Type", "text/plain", "X-Lambda-Exit-Code", "4", "X-Lambda-Duration-Ms", "12")));

        CliRunner.Result result = cli.run("lambda", "invoke", "hello", "--payload", "{\"n\":1}");
        assertEquals(4, result.exitCode(), result::toString);
        assertEquals("{\"n\":1}", server.only("POST", "/api/v1/lambda/invoke/hello").bodyText());
        assertTrue(result.out().contains("boom"), result::toString);
    }

    @Test
    void billingEstimateShowsThePrices() {
        loggedIn();
        server.onJson("GET /api/v1/billing/estimate", "{\"success\":true,\"data\":{\"resourceType\":\"EC2\","
                + "\"instanceType\":\"T2_MICRO\",\"currency\":\"USD\",\"perMinute\":0.0002,\"perHour\":0.01,"
                + "\"perDay\":0.28,\"perMonth\":8.35}}");

        CliRunner.Result result = cli.run("billing", "estimate", "-t", "T2_MICRO");
        assertEquals(0, result.exitCode(), result::toString);
        assertEquals("resourceType=EC2&instanceType=T2_MICRO", server.only("GET", "/api/v1/billing/estimate").query());
        assertTrue(result.out().contains("8.35 USD"), result::toString);
    }

    @Test
    void unauthorisedRequestsSuggestLoggingIn() {
        loggedIn();
        server.on("GET /api/v1/storage/buckets", Reply.json(401, "{\"success\":false,\"message\":\"Token expired\"}"));

        CliRunner.Result result = cli.run("s3", "ls");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("Token expired") && result.err().contains("auth login"), result::toString);
    }

    @Test
    void benchHttpCountsEveryRequestAndReportsPercentiles() throws Exception {
        loggedIn();
        server.onJson("GET /api/v1/compute/instances", "{\"success\":true,\"data\":[]}");

        CliRunner.Result result = cli.run("bench", "http", "-c", "4", "-n", "50", "--warmup", "10", "--json");
        assertEquals(0, result.exitCode(), result::toString);
        JsonNode report = MAPPER.readTree(result.out());
        assertEquals(50, report.path("statusCodes").path("200").asInt(), result::toString);
        assertTrue(report.path("requestsPerSecond").asDouble() > 0);
        assertTrue(report.path("p50Ms").asDouble() <= report.path("p99Ms").asDouble());
        assertEquals(60, server.requests().size(), "50 measured + 10 warm-up");
    }

    @Test
    void benchHttpFailsWhenTheRateLimiterAnswers() {
        loggedIn();
        server.on("GET /api/v1/compute/instances", Reply.json(429, "{\"success\":false,\"message\":\"Rate limit exceeded\"}"));

        CliRunner.Result result = cli.run("bench", "http", "-n", "5", "--warmup", "0");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("rate limited"), result::toString);
    }

    @Test
    void benchServerPrintsTheMeasuredTable() {
        loggedIn();
        server.onJson("GET /api/v1/billing/benchmark", "{\"success\":true,\"data\":{\"measuredAt\":\"2026-12-15T00:00:00Z\","
                + "\"method\":\"m\",\"environment\":{\"os\":\"TestOS\",\"availableProcessors\":8},"
                + "\"results\":[{\"name\":\"sigv4.verify\",\"opsPerSecond\":123456.7,\"p50Micros\":7.5,"
                + "\"p95Micros\":9.1,\"p99Micros\":12.0,\"maxMicros\":80.2}]}}");

        CliRunner.Result result = cli.run("bench", "server", "-n", "500");
        assertEquals(0, result.exitCode(), result::toString);
        assertEquals("iterations=500", server.only("GET", "/api/v1/billing/benchmark").query());
        assertTrue(result.out().contains("sigv4.verify") && result.out().contains("123,457") && result.out().contains("9.1 us"),
                result::toString);
    }

    @Test
    void watchTasksNeedsALogin() {
        cli.run("config", "set-endpoint", server.url());
        CliRunner.Result result = cli.run("watch", "tasks", "--timeout", "1");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("Not logged in"), result::toString);
    }

    @Test
    void aForbiddenAnswerWithoutATokenSuggestsLoggingIn() {
        cli.run("config", "set-endpoint", server.url());
        server.on("GET /api/v1/compute/instances", new Reply(403, "", Map.of()));

        CliRunner.Result result = cli.run("ec2", "list");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("not logged in") && result.err().contains("auth login"), result::toString);
        assertFalse(result.err().contains("HTTP 403: HTTP 403"), result::toString);
    }

    @Test
    void anUnreachableServerGivesAClearMessage() {
        CliRunner.Result result = cli.run("--endpoint", "http://127.0.0.1:1", "ec2", "list");
        assertEquals(1, result.exitCode(), result::toString);
        assertTrue(result.err().contains("Cannot reach MiniCloud at http://127.0.0.1:1"), result::toString);
    }
}
