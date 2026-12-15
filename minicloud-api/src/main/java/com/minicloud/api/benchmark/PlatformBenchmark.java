package com.minicloud.api.benchmark;

import com.minicloud.api.auth.JwtUtil;
import com.minicloud.api.auth.SecretCipher;
import com.minicloud.api.auth.SigV4Verifier;
import com.minicloud.api.messaging.LockFreeRingBufferQueue;
import com.minicloud.api.storage.StorageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Times real MiniCloud components in-process: every number in the report is measured
 * when the benchmark runs, on the machine it runs on.
 *
 * <p>Method: each operation is warmed up (so the JIT has compiled it), then run
 * {@code iterations} times on one thread with each call timed by {@link System#nanoTime()}.
 * Throughput is operations divided by total measured time; latencies are percentiles of
 * the individual timings. These are single-threaded, in-process costs of the operations
 * themselves, not HTTP round trips; the CLI's {@code minicloud bench} measures those.
 */
@Service
@RequiredArgsConstructor
public class PlatformBenchmark {

    public static final int MIN_ITERATIONS = 100;
    public static final int MAX_ITERATIONS = 20_000;

    /** The GET Object example from AWS's SigV4 documentation; it verifies, so the verifier runs its full path. */
    private static final SigV4Verifier.SignedRequest SIGNED_REQUEST = new SigV4Verifier.SignedRequest("GET", "/test.txt", null, Map.of(
            "authorization", "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,"
                    + "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date,"
                    + "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
            "host", "examplebucket.s3.amazonaws.com",
            "range", "bytes=0-9",
            "x-amz-content-sha256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "x-amz-date", "20130524T000000Z"));
    private static final Instant SIGNED_AT = Instant.parse("2013-05-24T00:00:00Z");

    private final JwtUtil jwtUtil;
    private final SecretCipher secretCipher;
    private final StorageService storageService;

    private final ReentrantLock running = new ReentrantLock();

    /** A named operation to time. Throwing fails the benchmark rather than skewing it. */
    interface Operation {
        void run() throws Exception;
    }

    public record Measurement(String name, String description, int iterations, double opsPerSecond,
                              double p50Micros, double p95Micros, double p99Micros, double maxMicros) {
    }

    /**
     * Runs the benchmark, or returns empty if one is already running (they would distort
     * each other's timings).
     */
    public Optional<Map<String, Object>> run(int requestedIterations) throws Exception {
        if (!running.tryLock()) {
            return Optional.empty();
        }
        try {
            int iterations = Math.max(MIN_ITERATIONS, Math.min(MAX_ITERATIONS, requestedIterations));
            List<Measurement> results = new ArrayList<>();
            results.add(jwt(iterations));
            results.add(sigV4(iterations));
            results.add(secretEncryption(iterations));
            results.add(queue(iterations));
            results.add(storage(Math.min(iterations, 2_000)));

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("measuredAt", Instant.now().toString());
            report.put("method", "Single thread, in process. Warm-up of 20% of the iterations, then each operation timed "
                    + "with System.nanoTime(). Throughput = operations / measured time. Not HTTP latency.");
            report.put("environment", environment());
            report.put("results", results);
            return Optional.of(report);
        } finally {
            running.unlock();
        }
    }

    Measurement jwt(int iterations) throws Exception {
        String[] token = new String[1];
        return measure("jwt.issue-and-verify", "Sign a JWT with HS256 and verify it", iterations, () -> {
            token[0] = jwtUtil.generateToken("bench", "DEVELOPER", UUID.randomUUID().toString(), "000000000000", false);
            if (!jwtUtil.validateToken(token[0])) {
                throw new IllegalStateException("token did not verify");
            }
        });
    }

    Measurement sigV4(int iterations) throws Exception {
        return measure("sigv4.verify", "Verify an AWS SigV4-signed S3 request (canonical request + 5 HMACs)", iterations, () -> {
            var result = SigV4Verifier.verify(SIGNED_REQUEST,
                    id -> Optional.of("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"), SIGNED_AT);
            if (!(result instanceof SigV4Verifier.Verified)) {
                throw new IllegalStateException("signature did not verify: " + result);
            }
        });
    }

    Measurement secretEncryption(int iterations) throws Exception {
        return measure("secret.encrypt-and-decrypt", "AES-256-GCM encrypt and decrypt an access-key secret", iterations, () -> {
            if (!"benchmark-secret".equals(secretCipher.decrypt(secretCipher.encrypt("benchmark-secret")))) {
                throw new IllegalStateException("round trip failed");
            }
        });
    }

    Measurement queue(int iterations) throws Exception {
        LockFreeRingBufferQueue<Integer> ring = new LockFreeRingBufferQueue<>(1024);
        Integer item = 42;
        return measure("queue.offer-and-poll", "Offer and poll one message on the lock-free ring buffer", iterations, () -> {
            if (!ring.offer(item) || ring.poll() == null) {
                throw new IllegalStateException("queue round trip failed");
            }
        });
    }

    Measurement storage(int iterations) throws Exception {
        UUID owner = new UUID(0, 0xBE7C);
        String bucket = "benchmark-" + UUID.randomUUID().toString().substring(0, 8);
        byte[] payload = new byte[4096];
        Arrays.fill(payload, (byte) 'x');
        int[] counter = new int[1];
        try {
            return measure("storage.put-get-delete-4kib", "Write a 4 KiB object to disk, read it back and delete it", iterations, () -> {
                String path = storageService.writeObject(owner, bucket, "obj-" + (counter[0]++), new ByteArrayInputStream(payload));
                if (storageService.readObjectFromDisk(path).length != payload.length) {
                    throw new IllegalStateException("short read");
                }
                storageService.deleteObject(path);
            });
        } finally {
            storageService.deleteBucketDirectory(owner, bucket);
        }
    }

    static Measurement measure(String name, String description, int iterations, Operation operation) throws Exception {
        int warmup = Math.max(10, iterations / 5);
        for (int i = 0; i < warmup; i++) {
            operation.run();
        }
        long[] timings = new long[iterations];
        long started = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            long t0 = System.nanoTime();
            operation.run();
            timings[i] = System.nanoTime() - t0;
        }
        long total = System.nanoTime() - started;
        Arrays.sort(timings);
        return new Measurement(name, description, iterations,
                round(iterations / (total / 1e9)),
                micros(percentile(timings, 0.50)), micros(percentile(timings, 0.95)),
                micros(percentile(timings, 0.99)), micros(timings[timings.length - 1]));
    }

    /** Nearest-rank percentile of sorted values. */
    static long percentile(long[] sorted, double p) {
        int rank = (int) Math.ceil(p * sorted.length);
        return sorted[Math.max(0, Math.min(sorted.length - 1, rank - 1))];
    }

    private static double micros(long nanos) {
        return round(nanos / 1_000.0);
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static Map<String, Object> environment() {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("javaVersion", System.getProperty("java.version"));
        env.put("javaVm", System.getProperty("java.vm.name"));
        env.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " (" + System.getProperty("os.arch") + ")");
        env.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        env.put("maxHeapMb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
        env.put("jvmUptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        return env;
    }
}
