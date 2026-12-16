package com.minicloud.api.compute;

import com.minicloud.api.domain.Instance;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Measures how busy an instance's process is: the CPU time it and its child processes used since
 * the previous sample, divided by the wall-clock time in between. 100 means one core fully busy.
 *
 * <p>This needs a host process id, so it works for the LOCAL runtime. Containers have no host pid
 * here and are not sampled.
 */
@Component
public class InstanceCpuSampler {

    private record Sample(long cpuNanos, long wallNanos) {
    }

    private final Map<UUID, Sample> previous = new ConcurrentHashMap<>();

    /** @return CPU percent since the previous call for this instance; empty on the first call. */
    public Optional<Double> sample(Instance instance) {
        if (instance.getPid() == null) {
            return Optional.empty();
        }
        Optional<ProcessHandle> handle = ProcessHandle.of(instance.getPid());
        if (handle.isEmpty()) {
            return Optional.empty();
        }
        long cpu = cpuNanos(handle.get());
        if (cpu < 0) {
            return Optional.empty();
        }
        long now = System.nanoTime();
        Sample before = previous.put(instance.getId(), new Sample(cpu, now));
        if (before == null || now <= before.wallNanos() || cpu < before.cpuNanos()) {
            return Optional.empty();
        }
        double percent = 100.0 * (cpu - before.cpuNanos()) / (now - before.wallNanos());
        return Optional.of(Math.round(percent * 10) / 10.0);
    }

    public void forget(UUID instanceId) {
        previous.remove(instanceId);
    }

    private static long cpuNanos(ProcessHandle process) {
        long total = process.info().totalCpuDuration().map(Duration::toNanos).orElse(-1L);
        if (total < 0) {
            return -1;
        }
        // The command runs under a shell; the real work is usually done by its children.
        for (ProcessHandle child : process.descendants().toList()) {
            total += child.info().totalCpuDuration().map(Duration::toNanos).orElse(0L);
        }
        return total;
    }
}
