package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.http.ApiClient;
import com.minicloud.cli.http.ApiResponse;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

@Command(name = "bench", description = "Measure MiniCloud's performance on this machine.",
        subcommands = {BenchCommand.Server.class, BenchCommand.Http.class})
public class BenchCommand {

    @Command(name = "server", description = {
            "Ask the server to time its own components (JWT, SigV4, AES-GCM, queue, disk)",
            "and print the measured throughput and latency percentiles. Administrators only."})
    static class Server extends BaseCommand {

        @Option(names = {"-n", "--iterations"}, defaultValue = "2000",
                description = "Operations timed per component, 100 to 20000 (default: ${DEFAULT-VALUE}).")
        int iterations;

        @Override
        protected void run() {
            JsonNode report = expectSuccess(api().get("/api/v1/billing/benchmark?iterations=" + iterations), "Server benchmark").data();
            if (printedAsJson(report)) {
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode r : report.path("results")) {
                rows.add(List.of(text(r, "name"), String.format("%,.0f", r.path("opsPerSecond").asDouble()),
                        micros(r, "p50Micros"), micros(r, "p95Micros"), micros(r, "p99Micros"), micros(r, "maxMicros")));
            }
            out().table("Measured " + text(report, "measuredAt"),
                    List.of("OPERATION", "OPS/SEC", "P50", "P95", "P99", "MAX"), rows);
            JsonNode env = report.path("environment");
            out().line("");
            out().field("Machine", text(env, "os") + ", " + text(env, "availableProcessors") + " CPUs");
            out().field("JVM", text(env, "javaVm") + " " + text(env, "javaVersion") + ", max heap " + text(env, "maxHeapMb") + " MB");
            out().note(text(report, "method"));
        }

        private static String micros(JsonNode r, String field) {
            return String.format("%.1f us", r.path(field).asDouble());
        }
    }

    @Command(name = "http", description = {
            "Load-test one API endpoint end to end: send requests from several threads,",
            "then report throughput, latency percentiles and status codes.",
            "The server limits each client IP (120 requests/minute by default); start it with",
            "--minicloud.rate-limit.api-requests-per-minute=1000000 for a load test."})
    static class Http extends BaseCommand {

        @Option(names = {"-p", "--path"}, defaultValue = "/api/v1/compute/instances",
                description = "GET endpoint to call (default: ${DEFAULT-VALUE}).")
        String path;

        @Option(names = {"-c", "--concurrency"}, defaultValue = "8", description = "Parallel clients (default: ${DEFAULT-VALUE}).")
        int concurrency;

        @Option(names = {"-n", "--requests"}, defaultValue = "2000", description = "Measured requests (default: ${DEFAULT-VALUE}).")
        int requests;

        @Option(names = "--warmup", defaultValue = "200", description = "Unmeasured requests sent first (default: ${DEFAULT-VALUE}).")
        int warmup;

        @Override
        protected void run() throws Exception {
            if (concurrency < 1 || requests < 1 || warmup < 0) {
                throw new CliException("--concurrency and --requests must be positive, --warmup zero or more");
            }
            if (!path.startsWith("/")) {
                throw new CliException("--path must start with /");
            }
            ApiClient client = api();

            LoadResult warm = drive(client, warmup);
            LoadResult result = drive(client, requests);

            long[] sorted = result.latenciesNanos().clone();
            Arrays.sort(sorted);
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("endpoint", client.endpoint() + path);
            report.put("concurrency", concurrency);
            report.put("requests", requests);
            report.put("requestsPerSecond", Math.round(requests / (result.elapsedNanos() / 1e9) * 10) / 10.0);
            report.put("p50Ms", millis(percentile(sorted, 0.50)));
            report.put("p95Ms", millis(percentile(sorted, 0.95)));
            report.put("p99Ms", millis(percentile(sorted, 0.99)));
            report.put("maxMs", millis(sorted[sorted.length - 1]));
            report.put("statusCodes", result.statusCounts());
            report.put("warmupStatusCodes", warm.statusCounts());

            if (!printedAsJson(report)) {
                out().heading("GET " + report.get("endpoint"));
                out().field("Requests", requests + " measured after " + warmup + " warm-up, " + concurrency + " clients");
                out().field("Throughput", report.get("requestsPerSecond") + " requests/s");
                out().field("Latency p50", report.get("p50Ms") + " ms");
                out().field("Latency p95", report.get("p95Ms") + " ms");
                out().field("Latency p99", report.get("p99Ms") + " ms");
                out().field("Latency max", report.get("maxMs") + " ms");
                out().field("Status codes", result.statusCounts());
            }
            if (result.statusCounts().keySet().stream().anyMatch(code -> code < 200 || code >= 300)) {
                out().warning(result.statusCounts().containsKey(429)
                        ? "Some requests were rate limited (429), so these numbers measure the limiter, not the endpoint."
                        : "Some requests failed; the latency figures include those responses.");
                throw new CliException("Not every request succeeded: " + result.statusCounts());
            }
        }

        private record LoadResult(long[] latenciesNanos, long elapsedNanos, Map<Integer, Integer> statusCounts) {
        }

        /** Each worker claims the next request number until all are sent; every call is timed on its own. */
        private LoadResult drive(ApiClient client, int count) throws Exception {
            long[] latencies = new long[count];
            int[] statuses = new int[count];
            AtomicInteger next = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            long started = System.nanoTime();
            try {
                List<Future<?>> workers = new ArrayList<>();
                for (int w = 0; w < concurrency; w++) {
                    workers.add(pool.submit(() -> {
                        int i;
                        while ((i = next.getAndIncrement()) < count) {
                            long t0 = System.nanoTime();
                            ApiResponse response = client.get(path);
                            latencies[i] = System.nanoTime() - t0;
                            statuses[i] = response.status();
                        }
                        return null;
                    }));
                }
                for (Future<?> worker : workers) {
                    try {
                        worker.get();
                    } catch (java.util.concurrent.ExecutionException e) {
                        if (e.getCause() instanceof CliException cliException) {
                            throw cliException; // e.g. the server is unreachable
                        }
                        throw e;
                    }
                }
            } finally {
                pool.shutdownNow();
            }
            long elapsed = System.nanoTime() - started;
            Map<Integer, Integer> counts = new TreeMap<>();
            for (int status : statuses) {
                counts.merge(status, 1, Integer::sum);
            }
            return new LoadResult(latencies, elapsed, counts);
        }
    }

    /** Nearest-rank percentile of sorted values. */
    static long percentile(long[] sorted, double p) {
        int rank = (int) Math.ceil(p * sorted.length);
        return sorted[Math.max(0, Math.min(sorted.length - 1, rank - 1))];
    }

    private static double millis(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }
}
