package com.minicloud.api.compute;

import com.minicloud.api.audit.AuditService;
import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.auth.UserPrincipal;
import com.minicloud.api.compute.event.*;
import com.minicloud.api.compute.runtime.*;
import com.minicloud.api.domain.*;
import com.minicloud.api.dto.ExecRequest;
import com.minicloud.api.dto.ExecResponse;
import com.minicloud.api.dto.InstanceResponse;
import com.minicloud.api.exception.ResourceNotFoundException;
import com.minicloud.api.iam.PolicyEvaluator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ComputeService {

    private final InstanceRepository instanceRepository;
    private final SecurityGroupRepository securityGroupRepository;
    private final SubnetRepository subnetRepository;
    private final RuntimeFactory runtimeFactory;
    private final NetworkingAdvisor networkingAdvisor;
    private final AuditService auditService;
    private final UserRepository userRepository;
    private final PolicyEvaluator policyEvaluator;
    private final ApplicationEventPublisher eventPublisher;

    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    /** Keeps an instance alive for an hour; Windows has no sleep command. */
    public static final String DEFAULT_COMMAND =
            System.getProperty("os.name", "").toLowerCase().contains("win") ? "ping -n 3601 127.0.0.1" : "sleep 3600";

    /**
     * Not @Transactional: the PENDING row is committed before the process starts, so a failed
     * launch leaves a FAILED instance behind. Inside one transaction the exception rolled the
     * row back, and the FAILED state the code saved was never seen.
     */
    public InstanceResponse launchInstance(UUID userId, String accountId, String name, String typeStr, UUID subnetId, UUID securityGroupId, String command) {
        return launchInstance(userId, accountId, name, typeStr, subnetId, securityGroupId, command, null);
    }

    /** As above, with a port the instance listens on; in Docker it is published on 127.0.0.1. */
    public InstanceResponse launchInstance(UUID userId, String accountId, String name, String typeStr, UUID subnetId,
                                           UUID securityGroupId, String command, Integer port) {
        return launch(userId, accountId, name, typeStr, subnetId, securityGroupId, command, port, null);
    }

    /** Launches one instance of an Auto Scaling group, as the group's user and with its settings. */
    public InstanceResponse launchIntoGroup(AutoScalingGroup group, String name) {
        return launch(group.getUserId(), group.getAccountId(), name, group.getInstanceType().name(),
                group.getSubnetId(), group.getSecurityGroupId(), group.getCommand(), null, group.getId());
    }

    private InstanceResponse launch(UUID userId, String accountId, String name, String typeStr, UUID subnetId,
                                    UUID securityGroupId, String command, Integer port, UUID autoScalingGroupId) {
        checkPermission(userId, "ec2:RunInstances", "arn:aws:ec2:*:*:instance/*");
        
        InstanceType type = InstanceType.T2_MICRO;
        if (typeStr != null) {
            try {
                type = InstanceType.valueOf(typeStr.toUpperCase().replace(".", "_"));
            } catch (Exception e) {
                type = InstanceType.T2_MICRO;
            }
        }

        // The runtime is chosen once, here, and recorded: every later action on this instance
        // goes to the same runtime even if Docker comes or goes in between.
        ComputeRuntime runtime = runtimeFactory.getComputeRuntime();
        if (command == null || command.isBlank()) {
            command = "DOCKER".equals(runtime.getRuntimeType()) ? DockerComputeRuntime.IDLE_COMMAND : DEFAULT_COMMAND;
        }

        if (subnetId == null) {
            List<Subnet> subnets = subnetRepository.findByAccountId(accountId);
            if (!subnets.isEmpty()) {
                subnetId = subnets.get(0).getId();
            }
        }

        if (securityGroupId == null) {
            List<SecurityGroup> sgs = securityGroupRepository.findByAccountId(accountId);
            if (!sgs.isEmpty()) {
                securityGroupId = sgs.get(0).getId();
            } else {
                SecurityGroup sg = SecurityGroup.builder()
                        .name("default")
                        .description("Default security group")
                        .userId(userId)
                        .accountId(accountId)
                        .build();
                SecurityGroup savedSg = securityGroupRepository.save(sg);
                securityGroupId = savedSg.getId();
            }
        }

        // Leave the id unset: it is @GeneratedValue and the entity is @Version-ed, so a
        // pre-assigned id makes Hibernate treat this new row as a detached entity.
        Instance instance = Instance.builder()
                .userId(userId)
                .accountId(accountId)
                .name(name)
                .type(type)
                .state(InstanceState.PENDING)
                .privateIp(networkingAdvisor.assignPrivateIp())
                .publicIp(networkingAdvisor.assignPublicIp())
                .subnetId(subnetId)
                .securityGroupId(securityGroupId)
                .autoScalingGroupId(autoScalingGroupId)
                .command(command)
                .runtimeType(runtime.getRuntimeType())
                .port(port)
                .cpuCores(type.getVcpus())
                .ramMb(type.getMemoryMb())
                .diskGb(10)
                .createdAt(LocalDateTime.now())
                .build();
        
        Instance saved = instanceRepository.save(instance);
        UUID instanceId = saved.getId();

        // Launch in compute runtime
        try {
            RuntimeHandle handle = runtime.launch(specOf(saved, null));
            saved.setPid(handle.getPid());
            saved.setContainerId(handle.getContainerId());
            saved.setHostPort(handle.getHostPort());
            saved.setState(InstanceState.RUNNING);
            saved.setLaunchedAt(LocalDateTime.now());
            saved = instanceRepository.save(saved);

            eventPublisher.publishEvent(new InstanceStartedEvent(this, saved));
        } catch (Exception e) {
            log.error("Failed to launch instance {} on compute runtime: {}", instanceId, e.getMessage());
            saved.setState(InstanceState.FAILED);
            saved = instanceRepository.save(saved);
            eventPublisher.publishEvent(new InstanceFailedEvent(this, saved, e.getMessage()));
            throw new RuntimeException("Compute runtime launch failed: " + e.getMessage(), e);
        }
        
        String username = userRepository.findById(userId).map(User::getUsername).orElse(userId.toString());
        auditService.recordSuccess(username, "EC2", "RunInstances", saved.getName());
        
        return toResponse(saved);
    }

    /*
     * Start, stop and terminate are deliberately not @Transactional. Each first moves the
     * instance to an in-between state with a compare-and-set UPDATE that commits at once
     * (STOPPED -> PENDING, RUNNING -> STOPPING, ... -> TERMINATED). A second request for the
     * same instance then sees that state and is refused with 409 before it can start or stop a
     * process. Checking the state and saving at the end, as before, let two requests both pass
     * the check and both launch a process, and the loser's process was left running untracked.
     */

    public void terminateInstance(UUID instanceId) {
        Instance instance = loadForAction(instanceId, "ec2:TerminateInstances");
        if (instance.getState() == InstanceState.TERMINATED) {
            return;                                   // already gone: nothing to do, as on AWS
        }
        claim(instance, InstanceState.TERMINATED);
        try {
            runtimeFactory.forInstance(instance).terminate(RuntimeFactory.handleOf(instance));
        } finally {
            Instance terminated = reload(instanceId);
            terminated.setPid(null);
            terminated.setHostPort(null);
            instance = instanceRepository.save(terminated);
        }
        eventPublisher.publishEvent(new InstanceTerminatedEvent(this, instance));
        auditService.recordSuccess(callerName(instance), "EC2", "TerminateInstances", instance.getName());
    }

    public InstanceResponse startInstance(UUID instanceId) {
        Instance instance = loadForAction(instanceId, "ec2:StartInstances");
        if (instance.getState() == InstanceState.RUNNING) {
            return toResponse(instance);              // starting a running instance changes nothing
        }
        claim(instance, InstanceState.PENDING);

        // A stopped container is started again, keeping its filesystem, as an EBS-backed EC2
        // instance keeps its disk across a stop and start.
        LaunchSpec spec = specOf(instance, instance.getContainerId());
        RuntimeHandle handle;
        try {
            handle = runtimeFactory.forInstance(instance).launch(spec);
        } catch (RuntimeException e) {
            Instance failed = reload(instanceId);
            failed.setState(InstanceState.FAILED);
            failed = instanceRepository.save(failed);
            eventPublisher.publishEvent(new InstanceFailedEvent(this, failed, e.getMessage()));
            throw new RuntimeException("Compute runtime launch failed: " + e.getMessage(), e);
        }

        Instance started = reload(instanceId);
        started.setState(InstanceState.RUNNING);
        started.setLaunchedAt(LocalDateTime.now());
        started.setPid(handle.getPid());
        started.setContainerId(handle.getContainerId());
        started.setHostPort(handle.getHostPort());
        Instance saved = instanceRepository.save(started);

        eventPublisher.publishEvent(new InstanceStartedEvent(this, saved));
        auditService.recordSuccess(callerName(saved), "EC2", "StartInstances", saved.getName());
        return toResponse(saved);
    }

    public InstanceResponse stopInstance(UUID instanceId) {
        Instance instance = loadForAction(instanceId, "ec2:StopInstances");
        if (instance.getState() == InstanceState.STOPPED) {
            return toResponse(instance);              // stopping a stopped instance changes nothing
        }
        claim(instance, InstanceState.STOPPING);
        try {
            runtimeFactory.forInstance(instance).stop(RuntimeFactory.handleOf(instance));
        } catch (RuntimeException e) {
            Instance failed = reload(instanceId);
            failed.setState(InstanceState.FAILED);    // the process may still run: say so
            instanceRepository.save(failed);
            throw new RuntimeException("Compute runtime stop failed: " + e.getMessage(), e);
        }

        Instance stopped = reload(instanceId);
        stopped.setState(InstanceState.STOPPED);
        stopped.setPid(null);
        stopped.setHostPort(null);                   // Docker picks a new one on the next start
        Instance saved = instanceRepository.save(stopped);

        eventPublisher.publishEvent(new InstanceStoppedEvent(this, saved));
        auditService.recordSuccess(callerName(saved), "EC2", "StopInstances", saved.getName());
        return toResponse(saved);
    }

    /** Loads an instance the caller owns and may act on, or throws 404 / 403. */
    private Instance loadForAction(UUID instanceId, String action) {
        Instance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new ResourceNotFoundException("Instance not found: " + instanceId));
        SecurityUtils.validateAccountOwnership(instance.getAccountId());
        // The caller's policies decide, not the owner's: a restricted IAM user must not be able
        // to stop an instance just because the root user who launched it could.
        UUID caller = SecurityUtils.getOptionalPrincipal().map(UserPrincipal::getUserId).orElse(instance.getUserId());
        checkPermission(caller, action, "arn:aws:ec2:*:*:instance/" + instanceId);
        return instance;
    }

    /** Moves the instance from the state it was read in to {@code to}, or fails with 409. */
    private void claim(Instance instance, InstanceState to) {
        // Already in the in-between state means another request owns this change. The state
        // machine treats X -> X as allowed, and a PENDING -> PENDING compare-and-set would succeed
        // and launch a second process, so refuse it here.
        if (instance.getState() == to) {
            throw new IllegalStateException("Instance " + instance.getId() + " is already " + to
                    + " because of another request; try again when it has finished");
        }
        InstanceStateMachine.validateTransition(instance.getState(), to);
        if (instanceRepository.compareAndSetState(instance.getId(), instance.getState(), to) == 0) {
            throw new IllegalStateException("Instance " + instance.getId()
                    + " is being changed by another request; try again when it is no longer PENDING or STOPPING");
        }
    }

    private Instance reload(UUID instanceId) {
        return instanceRepository.findById(instanceId)
                .orElseThrow(() -> new ResourceNotFoundException("Instance not found: " + instanceId));
    }

    /** What the runtime needs to run {@code instance}, sized by its instance type. */
    private static LaunchSpec specOf(Instance instance, String existingContainerId) {
        return LaunchSpec.builder()
                .instanceId(instance.getId())
                .instanceName(instance.getName())
                .accountId(instance.getAccountId())
                .userId(instance.getUserId())
                .instanceType(instance.getType().name())
                .cpuCores(instance.getType().getVcpus())
                .ramMb(instance.getType().getMemoryMb())
                .diskGb(instance.getDiskGb())
                .command(instance.getCommand())
                .existingContainerId(existingContainerId)
                .port(instance.getPort())
                .build();
    }

    private String callerName(Instance instance) {
        return SecurityUtils.getOptionalPrincipal().map(UserPrincipal::getUsername)
                .orElseGet(() -> userRepository.findById(instance.getUserId()).map(User::getUsername).orElse("system"));
    }

    public ExecResponse execCommand(UUID instanceId, ExecRequest request) {
        Instance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new ResourceNotFoundException("Instance not found: " + instanceId));

        SecurityUtils.validateAccountOwnership(instance.getAccountId());
        if (instance.getState() != InstanceState.RUNNING) {
            throw new IllegalStateException("Cannot execute command on non-running instance (state=" + instance.getState() + ")");
        }

        ComputeRuntime runtime = runtimeFactory.forInstance(instance);
        RuntimeHandle handle = RuntimeFactory.handleOf(instance);

        CommandSpec spec = CommandSpec.builder()
                .command(request.getCommand())
                .timeoutSeconds(request.getTimeoutSeconds() > 0 ? request.getTimeoutSeconds() : 30)
                .maxOutputBytes(request.getMaxOutputBytes() > 0 ? request.getMaxOutputBytes() : 65536)
                .build();

        CommandResult result = runtime.exec(handle, spec);

        String username = SecurityUtils.getAuthenticatedUsername();
        auditService.recordSuccess(username, "EC2", "ExecCommand", instance.getName() + " -> " + request.getCommand());

        return ExecResponse.builder()
                .instanceId(instanceId.toString())
                .exitCode(result.getExitCode())
                .stdout(result.getStdout() != null ? result.getStdout() : "")
                .stderr(result.getStderr() != null ? result.getStderr() : "")
                .durationMs(result.getDurationMs())
                .timedOut(result.isTimedOut())
                .build();
    }

    public InstanceResponse getInstance(UUID instanceId) {
        Instance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new ResourceNotFoundException("Instance not found: " + instanceId));
        SecurityUtils.validateAccountOwnership(instance.getAccountId());
        return toResponse(instance);
    }

    public List<InstanceResponse> getInstancesForAccount(String accountId) {
        SecurityUtils.validateAccountOwnership(accountId);
        return instanceRepository.findByAccountId(accountId).stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public List<InstanceResponse> getActiveInstances() {
        UserPrincipal principal = SecurityUtils.getAuthenticatedPrincipal();
        if (principal.getAccountId() != null) {
            return instanceRepository.findByAccountIdAndStateNot(principal.getAccountId(), InstanceState.TERMINATED).stream()
                    .map(this::toResponse)
                    .collect(Collectors.toList());
        }
        return instanceRepository.findByStateNot(InstanceState.TERMINATED).stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    private InstanceResponse toResponse(Instance instance) {
        long uptime = 0;
        if (instance.getLaunchedAt() != null && instance.getState() == InstanceState.RUNNING) {
            uptime = ChronoUnit.SECONDS.between(instance.getLaunchedAt(), LocalDateTime.now());
        }

        String sgName = null;
        if (instance.getSecurityGroupId() != null) {
            sgName = securityGroupRepository.findById(instance.getSecurityGroupId())
                    .map(SecurityGroup::getName)
                    .orElse("Unknown");
        }

        return InstanceResponse.builder()
                .id(instance.getId().toString())
                .name(instance.getName())
                .type(instance.getType().name())
                .state(instance.getState().name())
                .accountId(instance.getAccountId())
                .subnetId(instance.getSubnetId() != null ? instance.getSubnetId().toString() : null)
                .privateIp(instance.getPrivateIp())
                .publicIp(instance.getPublicIp())
                .pid(instance.getPid() != null ? instance.getPid().intValue() : null)
                .uptimeSeconds(uptime)
                .launchedAt(instance.getLaunchedAt() != null ? instance.getLaunchedAt().format(FMT) : "")
                .securityGroupId(instance.getSecurityGroupId() != null ? instance.getSecurityGroupId().toString() : null)
                .securityGroupName(sgName)
                .runtimeType(instance.getRuntimeType())
                .containerId(instance.getContainerId())
                .port(instance.getPort())
                .hostPort(instance.getHostPort())
                .build();
    }

    private void checkPermission(UUID userId, String action, String resource) {
        User user = userId == null ? null : userRepository.findById(userId).orElse(null);
        if (user == null) {
            throw new AccessDeniedException("Access Denied: unknown user for " + action);
        }
        if (!policyEvaluator.isAuthorized(user, action, resource)) {
            auditService.recordFailure(user.getUsername(), "EC2", action, resource, "Access Denied");
            throw new AccessDeniedException("Access Denied: " + action + " on " + resource);
        }
    }
}
