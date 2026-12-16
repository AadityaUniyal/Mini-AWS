package com.minicloud.api.compute;

import com.minicloud.api.compute.event.InstanceFailedEvent;
import com.minicloud.api.compute.event.InstanceCpuSampledEvent;
import com.minicloud.api.compute.runtime.ComputeRuntime;
import com.minicloud.api.compute.runtime.RuntimeFactory;
import com.minicloud.api.compute.runtime.RuntimeHandle;
import com.minicloud.api.compute.runtime.RuntimeStatus;
import com.minicloud.api.domain.Instance;
import com.minicloud.api.domain.InstanceRepository;
import com.minicloud.api.domain.InstanceState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Compares what the database says is RUNNING with what the runtime actually runs.
 *
 * <p>An instance is its process (or container). When that process is gone the row must not keep
 * saying RUNNING, and must not keep being billed. A process that exited with status 0 shut the
 * instance down, so it becomes STOPPED, as an EC2 instance does when its OS shuts down; any other
 * end (crash, kill, non-zero exit, no process at all, as after a server restart) makes it FAILED.
 *
 * <p>The change is a compare-and-set from RUNNING, so it never overrides a stop, start or terminate
 * that another request is making at the same moment. It also samples each running process's CPU
 * for the Auto Scaling policies and the rightsizing advice.
 */
@Slf4j
@Component
public class InstanceHealthMonitor {

    private final InstanceRepository instanceRepository;
    private final RuntimeFactory runtimeFactory;
    private final ApplicationEventPublisher eventPublisher;
    private final InstanceCpuSampler cpuSampler;
    private final boolean enabled;

    public InstanceHealthMonitor(InstanceRepository instanceRepository,
                                 RuntimeFactory runtimeFactory,
                                 ApplicationEventPublisher eventPublisher,
                                 InstanceCpuSampler cpuSampler,
                                 @Value("${minicloud.compute.health-check.enabled:true}") boolean enabled) {
        this.instanceRepository = instanceRepository;
        this.runtimeFactory = runtimeFactory;
        this.eventPublisher = eventPublisher;
        this.cpuSampler = cpuSampler;
        this.enabled = enabled;
    }

    @Scheduled(initialDelayString = "${minicloud.compute.health-check-interval-ms:10000}",
               fixedDelayString = "${minicloud.compute.health-check-interval-ms:10000}")
    public void checkAll() {
        if (!enabled) {
            return;
        }
        for (Instance instance : instanceRepository.findByState(InstanceState.RUNNING)) {
            try {
                check(instance);
            } catch (Exception e) {
                log.warn("Health check of instance {} failed: {}", instance.getId(), e.getMessage());
            }
        }
    }

    /**
     * Checks one instance now.
     *
     * @return the state the instance was moved to, or empty when it is healthy (or not RUNNING)
     */
    public Optional<InstanceState> check(Instance instance) {
        if (instance.getState() != InstanceState.RUNNING) {
            return Optional.empty();
        }
        ComputeRuntime runtime = runtimeFactory.forInstance(instance);
        RuntimeHandle handle = RuntimeFactory.handleOf(instance);
        RuntimeStatus status = runtime.status(handle);
        if (status.isRunning()) {
            // A process is sampled from its CPU time; a container through docker stats.
            Optional<Double> sample = instance.getPid() != null ? cpuSampler.sample(instance) : runtime.cpuPercent(handle);
            sample.ifPresent(cpu -> {
                instanceRepository.recordUsage(instance.getId(), cpu, LocalDateTime.now());
                eventPublisher.publishEvent(new InstanceCpuSampledEvent(instance.getId(), instance.getAccountId(), cpu));
            });
            return Optional.empty();
        }

        Integer exit = status.getExitCode();
        InstanceState next = exit != null && exit == 0 ? InstanceState.STOPPED : InstanceState.FAILED;
        if (instanceRepository.compareAndSetState(instance.getId(), InstanceState.RUNNING, next) == 0) {
            return Optional.empty(); // someone else changed it first; their change wins
        }
        cpuSampler.forget(instance.getId());
        String reason = exit == null
                ? "its process is gone (killed, or the server restarted)"
                : "its process exited with status " + exit;
        log.warn("Instance {} ({}) is {}: {}", instance.getId(), instance.getName(), next, reason);
        Instance updated = instanceRepository.findById(instance.getId()).orElse(instance);
        updated.setPid(null);
        updated = instanceRepository.save(updated);
        if (next == InstanceState.FAILED) {
            eventPublisher.publishEvent(new InstanceFailedEvent(this, updated, "Health check: " + reason));
        }
        return Optional.of(next);
    }
}
