package com.minicloud.api.monitoring;

import com.minicloud.api.compute.ComputeService;
import com.minicloud.api.compute.InstanceHealthMonitor;
import com.minicloud.api.domain.*;
import com.minicloud.api.dto.InstanceResponse;
import com.minicloud.api.exception.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * EC2 Auto Scaling for MiniCloud: groups of real instances kept at a desired size.
 *
 * <p>Each pass over a group (every {@code minicloud.autoscaling.eval-interval-ms}, and right after
 * any change to the group) does what the AWS service does:
 * <ol>
 *   <li><b>Health:</b> every RUNNING member is checked against the runtime. A member whose process
 *       died, or that was stopped, is unhealthy: it is terminated and replaced.</li>
 *   <li><b>Scaling policy:</b> when the members' average CPU is above {@code scaleUpCpu}, the desired
 *       capacity grows by one (up to max). When it stays below {@code scaleDownCpu} for
 *       {@code minicloud.autoscaling.scale-down-cooldown-samples} passes in a row, it shrinks by one
 *       (down to min): growing is quick, shrinking is cautious.</li>
 *   <li><b>Capacity:</b> instances are launched or the newest ones terminated until the group has
 *       exactly the desired number of healthy members.</li>
 * </ol>
 * Every launch and termination goes through {@link ComputeService}, so it starts or kills a real
 * process, is checked against the group user's IAM policies, is billed, and is audited.
 */
@Slf4j
@Service
public class AutoScalingService {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,100}");
    static final int MAX_GROUP_SIZE = 20;

    private final AutoScalingGroupRepository groupRepository;
    private final InstanceRepository instanceRepository;
    private final ComputeService computeService;
    private final InstanceHealthMonitor healthMonitor;
    private final int scaleDownCooldownSamples;

    private final Map<UUID, Integer> lowCpuStreak = new ConcurrentHashMap<>();
    private final Map<UUID, Object> locks = new ConcurrentHashMap<>();
    private final List<ScalingActivity> activities = new CopyOnWriteArrayList<>();

    public AutoScalingService(AutoScalingGroupRepository groupRepository,
                              InstanceRepository instanceRepository,
                              ComputeService computeService,
                              InstanceHealthMonitor healthMonitor,
                              @Value("${minicloud.autoscaling.scale-down-cooldown-samples:10}") int scaleDownCooldownSamples) {
        this.groupRepository = groupRepository;
        this.instanceRepository = instanceRepository;
        this.computeService = computeService;
        this.healthMonitor = healthMonitor;
        this.scaleDownCooldownSamples = Math.max(1, scaleDownCooldownSamples);
    }

    /** One thing the scaling loop did, kept for the activity history. */
    public record ScalingActivity(UUID groupId, String groupName, String accountId, String action,
                                  String instanceId, String reason, LocalDateTime timestamp) {
    }

    /** What one pass over a group changed. */
    public record ReconcileResult(List<UUID> replacedUnhealthy, List<UUID> launched, List<UUID> terminated) {
    }

    public record CreateGroupRequest(String name, String instanceType, String command, UUID subnetId,
                                     UUID securityGroupId, Integer minSize, Integer maxSize, Integer desiredCapacity,
                                     Double scaleUpCpu, Double scaleDownCpu) {
    }

    // ── Groups ───────────────────────────────────────────────────────────────

    public AutoScalingGroup createGroup(String accountId, UUID userId, CreateGroupRequest req) {
        if (req.name() == null || !NAME.matcher(req.name()).matches()) {
            throw new IllegalArgumentException("Group name must be 1-100 letters, digits, '-' or '_'");
        }
        InstanceType type;
        try {
            type = req.instanceType() == null ? InstanceType.T2_MICRO
                    : InstanceType.valueOf(req.instanceType().toUpperCase(Locale.ROOT).replace(".", "_"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown instance type: " + req.instanceType());
        }
        int min = req.minSize() == null ? 1 : req.minSize();
        int max = req.maxSize() == null ? Math.max(min, 1) : req.maxSize();
        int desired = req.desiredCapacity() == null ? min : req.desiredCapacity();
        validateSizes(min, max, desired);
        if (req.scaleUpCpu() != null && req.scaleDownCpu() != null && req.scaleDownCpu() >= req.scaleUpCpu()) {
            throw new IllegalArgumentException("scaleDownCpu must be below scaleUpCpu");
        }
        if (groupRepository.existsByAccountIdAndName(accountId, req.name())) {
            throw new IllegalStateException("Auto Scaling group already exists: " + req.name());
        }
        AutoScalingGroup group = groupRepository.save(AutoScalingGroup.builder()
                .accountId(accountId)
                .userId(userId)
                .name(req.name())
                .instanceType(type)
                .command(req.command())
                .subnetId(req.subnetId())
                .securityGroupId(req.securityGroupId())
                .minSize(min)
                .maxSize(max)
                .desiredCapacity(desired)
                .scaleUpCpu(req.scaleUpCpu())
                .scaleDownCpu(req.scaleDownCpu())
                .build());
        record(group, "CREATE_GROUP", null, "min " + min + ", desired " + desired + ", max " + max);
        reconcile(group);
        return group;
    }

    public List<AutoScalingGroup> listGroups(String accountId) {
        return groupRepository.findByAccountId(accountId);
    }

    public AutoScalingGroup getGroup(String accountId, String name) {
        return groupRepository.findByAccountIdAndName(accountId, name)
                .orElseThrow(() -> new ResourceNotFoundException("Auto Scaling group not found: " + name));
    }

    public List<Instance> members(AutoScalingGroup group) {
        return instanceRepository.findByAutoScalingGroupIdAndStateNot(group.getId(), InstanceState.TERMINATED);
    }

    /** Changes the size limits and/or the desired capacity, then brings the group to that size. */
    public AutoScalingGroup updateCapacity(String accountId, String name, Integer minSize, Integer maxSize, Integer desired) {
        AutoScalingGroup group = getGroup(accountId, name);
        int min = minSize != null ? minSize : group.getMinSize();
        int max = maxSize != null ? maxSize : group.getMaxSize();
        int want = desired != null ? desired : Math.min(Math.max(group.getDesiredCapacity(), min), max);
        validateSizes(min, max, want);
        group.setMinSize(min);
        group.setMaxSize(max);
        group.setDesiredCapacity(want);
        group = groupRepository.save(group);
        record(group, "SET_CAPACITY", null, "min " + min + ", desired " + want + ", max " + max);
        reconcile(group);
        return group;
    }

    /** Terminates every member, then deletes the group. */
    public void deleteGroup(String accountId, String name) {
        AutoScalingGroup group = getGroup(accountId, name);
        synchronized (lockFor(group)) {
            for (Instance member : members(group)) {
                computeService.terminateInstance(member.getId());
                record(group, "TERMINATE", member.getId(), "group deleted");
            }
            groupRepository.delete(group);
        }
        lowCpuStreak.remove(group.getId());
        locks.remove(group.getId());
    }

    private static void validateSizes(int min, int max, int desired) {
        if (min < 0 || max < 1 || max > MAX_GROUP_SIZE) {
            throw new IllegalArgumentException("Sizes must satisfy 0 <= min, 1 <= max <= " + MAX_GROUP_SIZE);
        }
        if (min > max || desired < min || desired > max) {
            throw new IllegalArgumentException("Sizes must satisfy min <= desired <= max (got "
                    + min + " <= " + desired + " <= " + max + ")");
        }
    }

    // ── The scaling loop ─────────────────────────────────────────────────────

    @Scheduled(initialDelayString = "${minicloud.autoscaling.eval-interval-ms:15000}",
               fixedDelayString = "${minicloud.autoscaling.eval-interval-ms:15000}")
    public void evaluateAllGroups() {
        for (AutoScalingGroup group : groupRepository.findAll()) {
            try {
                applyScalingPolicy(group);
                reconcile(groupRepository.findById(group.getId()).orElse(group));
            } catch (Exception e) {
                log.warn("Auto Scaling pass over group {} failed: {}", group.getName(), e.getMessage());
            }
        }
    }

    /**
     * Moves the desired capacity by one step when the members' average CPU is outside the
     * thresholds. Members without a CPU sample yet (just launched) are not averaged.
     *
     * @return the average CPU used, or empty when the group has no policy or no samples yet
     */
    public Optional<Double> applyScalingPolicy(AutoScalingGroup group) {
        if (group.getScaleUpCpu() == null && group.getScaleDownCpu() == null) {
            return Optional.empty();
        }
        OptionalDouble avg = members(group).stream()
                .filter(i -> i.getState() == InstanceState.RUNNING && i.getLastHeartbeat() != null)
                .mapToDouble(Instance::getCpuUsage)
                .average();
        if (avg.isEmpty()) {
            return Optional.empty();
        }
        double cpu = avg.getAsDouble();
        int desired = group.getDesiredCapacity();
        if (group.getScaleUpCpu() != null && cpu > group.getScaleUpCpu()) {
            lowCpuStreak.remove(group.getId());
            if (desired < group.getMaxSize()) {
                setDesired(group, desired + 1, String.format("average CPU %.1f%% > %.1f%%", cpu, group.getScaleUpCpu()));
            }
        } else if (group.getScaleDownCpu() != null && cpu < group.getScaleDownCpu()) {
            int streak = lowCpuStreak.merge(group.getId(), 1, Integer::sum);
            if (streak >= scaleDownCooldownSamples && desired > group.getMinSize()) {
                lowCpuStreak.remove(group.getId());
                setDesired(group, desired - 1, String.format("average CPU %.1f%% < %.1f%% for %d checks",
                        cpu, group.getScaleDownCpu(), streak));
            }
        } else {
            lowCpuStreak.remove(group.getId());
        }
        return Optional.of(cpu);
    }

    private void setDesired(AutoScalingGroup group, int desired, String reason) {
        int before = group.getDesiredCapacity();
        group.setDesiredCapacity(desired);
        try {
            groupRepository.save(group);
            record(group, desired > before ? "SCALE_OUT" : "SCALE_IN", null, before + " -> " + desired + ": " + reason);
        } catch (OptimisticLockingFailureException e) {
            log.info("Group {} changed while scaling; the next pass will decide again", group.getName());
        }
    }

    /** Replaces unhealthy members, then launches or terminates until the group is at its desired size. */
    public ReconcileResult reconcile(AutoScalingGroup group) {
        synchronized (lockFor(group)) {
            List<UUID> replaced = new ArrayList<>();
            List<UUID> launched = new ArrayList<>();
            List<UUID> terminated = new ArrayList<>();

            List<Instance> healthy = new ArrayList<>();
            for (Instance member : members(group)) {
                InstanceState state = healthMonitor.check(member).orElse(member.getState());
                if (state == InstanceState.RUNNING || state == InstanceState.PENDING) {
                    healthy.add(member);
                } else if (state != InstanceState.STOPPING) {
                    // FAILED or STOPPED: an Auto Scaling group replaces it rather than restarting it.
                    computeService.terminateInstance(member.getId());
                    replaced.add(member.getId());
                    record(group, "TERMINATE_UNHEALTHY", member.getId(), "instance was " + state);
                }
            }

            int missing = group.getDesiredCapacity() - healthy.size();
            for (int i = 0; i < missing; i++) {
                String name = group.getName() + "-" + UUID.randomUUID().toString().substring(0, 8);
                try {
                    InstanceResponse launchedInstance = computeService.launchIntoGroup(group, name);
                    UUID id = UUID.fromString(launchedInstance.getId());
                    launched.add(id);
                    record(group, "LAUNCH", id, replaced.isEmpty() ? "below desired capacity" : "replacing an unhealthy instance");
                } catch (RuntimeException e) {
                    // Stop here: launching again right away would most likely fail the same way.
                    record(group, "LAUNCH_FAILED", null, e.getMessage());
                    break;
                }
            }

            if (missing < 0) {
                healthy.sort(Comparator.comparing(Instance::getCreatedAt,
                        Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder())).reversed());
                for (Instance extra : healthy.subList(0, -missing)) {
                    computeService.terminateInstance(extra.getId());
                    terminated.add(extra.getId());
                    record(group, "TERMINATE", extra.getId(), "above desired capacity");
                }
            }
            return new ReconcileResult(replaced, launched, terminated);
        }
    }

    private Object lockFor(AutoScalingGroup group) {
        return locks.computeIfAbsent(group.getId(), k -> new Object());
    }

    // ── Activity history ─────────────────────────────────────────────────────

    private void record(AutoScalingGroup group, String action, UUID instanceId, String reason) {
        activities.add(new ScalingActivity(group.getId(), group.getName(), group.getAccountId(), action,
                instanceId == null ? null : instanceId.toString(), reason, LocalDateTime.now()));
        while (activities.size() > 1000) {
            activities.remove(0);
        }
        log.info("Auto Scaling {} {}{}: {}", group.getName(), action,
                instanceId == null ? "" : " " + instanceId, reason);
    }

    public List<ScalingActivity> activities(String accountId, String groupName, int limit) {
        List<ScalingActivity> mine = new ArrayList<>();
        for (ScalingActivity a : activities) {
            if (a.accountId().equals(accountId) && (groupName == null || a.groupName().equals(groupName))) {
                mine.add(a);
            }
        }
        Collections.reverse(mine);
        return mine.subList(0, Math.min(Math.max(limit, 1), mine.size()));
    }
}
