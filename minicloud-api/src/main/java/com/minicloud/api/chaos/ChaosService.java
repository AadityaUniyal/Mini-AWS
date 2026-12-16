package com.minicloud.api.chaos;

import com.minicloud.api.audit.AuditService;
import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.auth.UserPrincipal;
import com.minicloud.api.compute.InstanceHealthMonitor;
import com.minicloud.api.compute.runtime.RuntimeFactory;
import com.minicloud.api.compute.runtime.RuntimeHandle;
import com.minicloud.api.domain.*;
import com.minicloud.api.monitoring.AutoScalingService;
import com.minicloud.api.service.TaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Chaos Monkey: crash one random running instance, then show what heals it.
 *
 * <p>The experiment kills the instance's real process from outside MiniCloud, the way a crash or
 * an out-of-memory kill would, and does not touch the database. Recovery is then left to the
 * normal machinery: the {@link InstanceHealthMonitor} finds the process gone and marks the
 * instance FAILED, and if the instance belongs to an Auto Scaling group, the group's pass
 * terminates it and launches a replacement. An instance outside any group stays FAILED, because
 * nothing is responsible for replacing it, which is also how EC2 behaves.
 *
 * <p>Both steps run before the response is returned, so the result reports what actually
 * happened rather than what was meant to happen.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChaosService {

    private final InstanceRepository instanceRepository;
    private final AutoScalingGroupRepository groupRepository;
    private final AutoScalingService autoScalingService;
    private final InstanceHealthMonitor healthMonitor;
    private final RuntimeFactory runtimeFactory;
    private final TaskService taskService;
    private final AuditService auditService;

    private final Random random = new SecureRandom();

    /**
     * @param group optional Auto Scaling group name or id in the caller's account; without it any
     *              running instance of the account may be picked
     */
    public ChaosResultDTO terminateRandomInstanceAndHeal(String group) {
        UserPrincipal caller = SecurityUtils.getAuthenticatedPrincipal();
        String accountId = caller.getAccountId();

        AutoScalingGroup asg = group == null || group.isBlank() ? null : findGroup(accountId, group.trim());
        List<Instance> candidates = asg != null
                ? autoScalingService.members(asg)
                : instanceRepository.findByAccountIdAndState(accountId, InstanceState.RUNNING);
        candidates = candidates.stream().filter(i -> i.getState() == InstanceState.RUNNING).toList();
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException(asg != null
                    ? "Auto Scaling group " + asg.getName() + " has no running instances"
                    : "No running compute instances found to terminate");
        }

        Instance victim = candidates.get(random.nextInt(candidates.size()));
        if (asg == null && victim.getAutoScalingGroupId() != null) {
            asg = groupRepository.findById(victim.getAutoScalingGroupId()).orElse(null);
        }
        log.info("Chaos Monkey kills the process of instance {} ({})", victim.getId(), victim.getName());

        // 1. Crash it: kill the process behind the instance, leaving MiniCloud to notice.
        crash(victim);
        auditService.recordSuccess(caller.getUsername(), "ChaosMonkey", "KillInstanceProcess", victim.getName());

        // 2. Detection: the health check sees the process is gone.
        Instance seen = instanceRepository.findById(victim.getId()).orElse(victim);
        InstanceState detected = healthMonitor.check(seen).orElseGet(
                () -> instanceRepository.findById(victim.getId()).map(Instance::getState).orElse(InstanceState.FAILED));

        // 3. Recovery: only an Auto Scaling group replaces instances.
        AutoScalingService.ReconcileResult healing = asg != null ? autoScalingService.reconcile(asg) : null;
        Optional<Instance> replacement = healing == null || healing.launched().isEmpty()
                ? Optional.empty()
                : instanceRepository.findById(healing.launched().get(0));
        String victimFinalState = instanceRepository.findById(victim.getId())
                .map(i -> i.getState().name()).orElse(detected.name());

        String status;
        if (asg == null) {
            status = "NO_AUTO_SCALING_GROUP";
        } else if (replacement.isPresent() && replacement.get().getState() == InstanceState.RUNNING) {
            status = "SELF_HEALING_COMPLETED";
        } else {
            status = "SELF_HEALING_FAILED";
        }

        Task task = taskService.createTask("CHAOS_EXPERIMENT",
                String.format("Chaos Monkey killed %s; detected as %s; %s", victim.getName(), detected,
                        replacement.map(r -> "replaced by " + r.getName()).orElse("not replaced")),
                caller.getUserId(), accountId);
        taskService.updateProgress(task.getId(), 100, "SELF_HEALING_FAILED".equals(status) ? "FAILED" : "COMPLETED", null);

        String now = Instant.now().toString();
        return ChaosResultDTO.builder()
                .chaosAction("KILL_INSTANCE_PROCESS")
                .action("KILL_INSTANCE_PROCESS")
                .terminatedInstanceId(victim.getId().toString())
                .autoScalingGroupId(asg != null ? asg.getName() : null)
                .previousState(InstanceState.RUNNING.name())
                .currentState(victimFinalState)
                .deficitDetected(detected != InstanceState.RUNNING)
                .replacementInstanceId(replacement.map(r -> r.getId().toString()).orElse(null))
                .replacementState(replacement.map(r -> r.getState().name()).orElse(null))
                .status(status)
                .timestamp(now)
                .terminatedInstance(ChaosResultDTO.TerminatedInstanceDetails.builder()
                        .id(victim.getId().toString())
                        .name(victim.getName())
                        .type(victim.getType() != null ? victim.getType().name() : null)
                        .previousState(InstanceState.RUNNING.name())
                        .newState(victimFinalState)
                        .accountId(victim.getAccountId())
                        .terminatedAt(now)
                        .build())
                .selfHealing(ChaosResultDTO.SelfHealingDetails.builder()
                        .replenishmentTriggered(healing != null)
                        .replenishedInstanceId(replacement.map(r -> r.getId().toString()).orElse(null))
                        .replenishedInstanceName(replacement.map(Instance::getName).orElse(null))
                        .status(replacement.map(r -> r.getState().name()).orElse("NONE"))
                        .build())
                .build();
    }

    private AutoScalingGroup findGroup(String accountId, String nameOrId) {
        Optional<AutoScalingGroup> byName = groupRepository.findByAccountIdAndName(accountId, nameOrId);
        if (byName.isPresent()) {
            return byName.get();
        }
        try {
            return groupRepository.findById(UUID.fromString(nameOrId))
                    .filter(g -> g.getAccountId().equals(accountId))
                    .orElseThrow();
        } catch (IllegalArgumentException | NoSuchElementException e) {
            throw new com.minicloud.api.exception.ResourceNotFoundException("Auto Scaling group not found: " + nameOrId);
        }
    }

    /** Kills the instance's process tree (or container) and waits for it to be gone. */
    private void crash(Instance victim) {
        if (victim.getPid() == null) {
            runtimeFactory.getComputeRuntime().terminate(RuntimeHandle.builder()
                    .instanceId(victim.getId()).containerId(victim.getContainerId()).build());
            return;
        }
        ProcessHandle.of(victim.getPid()).ifPresent(process -> {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            try {
                process.onExit().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("Process {} of instance {} did not exit within 5 seconds", victim.getPid(), victim.getId());
            }
        });
    }
}
