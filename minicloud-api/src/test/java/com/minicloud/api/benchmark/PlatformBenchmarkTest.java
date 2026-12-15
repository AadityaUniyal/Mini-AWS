package com.minicloud.api.benchmark;

import com.minicloud.api.auth.JwtUtil;
import com.minicloud.api.auth.SecretCipher;
import com.minicloud.api.auth.ServerSecrets;
import com.minicloud.api.storage.StorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the real benchmark against real components (no mocks) with a small iteration count. */
class PlatformBenchmarkTest {

    @TempDir
    Path dir;

    private PlatformBenchmark benchmark() {
        ServerSecrets secrets = new ServerSecrets(dir.resolve("secrets").toString(), "", "");
        StorageService storage = new StorageService();
        ReflectionTestUtils.setField(storage, "basePath", dir.resolve("storage").toString());
        storage.init();
        return new PlatformBenchmark(new JwtUtil(secrets, 60_000), new SecretCipher(secrets), storage);
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyOperationIsMeasured() throws Exception {
        Map<String, Object> report = benchmark().run(200).orElseThrow();

        List<PlatformBenchmark.Measurement> results = (List<PlatformBenchmark.Measurement>) report.get("results");
        assertEquals(List.of("jwt.issue-and-verify", "sigv4.verify", "secret.encrypt-and-decrypt",
                "queue.offer-and-poll", "storage.put-get-delete-4kib"),
                results.stream().map(PlatformBenchmark.Measurement::name).toList());
        for (PlatformBenchmark.Measurement m : results) {
            assertEquals(200, m.iterations(), m.name());
            assertTrue(m.opsPerSecond() > 0, m.name());
            assertTrue(m.p50Micros() <= m.p95Micros() && m.p95Micros() <= m.p99Micros() && m.p99Micros() <= m.maxMicros(),
                    m.name() + " percentiles out of order: " + m);
        }
        assertTrue(report.containsKey("environment") && report.containsKey("measuredAt"));
    }

    @Test
    void theStorageBenchmarkLeavesNoFilesBehind() throws Exception {
        benchmark().run(100);
        try (Stream<Path> files = Files.walk(dir.resolve("storage"))) {
            assertEquals(0, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void iterationsAreClampedToASafeRange() throws Exception {
        PlatformBenchmark.Measurement m = PlatformBenchmark.measure("noop", "", 1000, () -> { });
        assertEquals(1000, m.iterations());
        assertEquals(PlatformBenchmark.MIN_ITERATIONS, benchmarkIterations(benchmark().run(1).orElseThrow()));
    }

    @Test
    void nearestRankPercentiles() {
        long[] sorted = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        assertEquals(5, PlatformBenchmark.percentile(sorted, 0.50));
        assertEquals(10, PlatformBenchmark.percentile(sorted, 0.95));
        assertEquals(1, PlatformBenchmark.percentile(sorted, 0.0));
    }

    @SuppressWarnings("unchecked")
    private static int benchmarkIterations(Map<String, Object> report) {
        return ((List<PlatformBenchmark.Measurement>) report.get("results")).get(0).iterations();
    }
}
