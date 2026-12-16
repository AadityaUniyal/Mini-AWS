package com.minicloud.api.monitoring;

import com.minicloud.api.iam.IamAuthorizer;
import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.auth.UserPrincipal;
import com.minicloud.api.domain.AutoScalingGroup;
import com.minicloud.api.domain.Instance;
import com.minicloud.api.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** EC2 Auto Scaling groups of the caller's account. */
@RestController
@RequestMapping("/api/v1/autoscaling/groups")
@RequiredArgsConstructor
@Tag(name = "Auto Scaling", description = "Groups of instances kept at a desired size, replaced when unhealthy, scaled on CPU")
@SecurityRequirement(name = "BearerAuth")
public class AutoScalingController {

    private final IamAuthorizer iam;

    private final AutoScalingService autoScalingService;

    public record CapacityRequest(Integer minSize, Integer maxSize, Integer desiredCapacity) {
    }

    @PostMapping
    @Operation(summary = "Create an Auto Scaling group; its instances are launched at once")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@RequestBody AutoScalingService.CreateGroupRequest request) {
        iam.require("autoscaling:CreateAutoScalingGroup", IamAuthorizer.autoScalingGroup(SecurityUtils.getAuthenticatedAccountId(), request.name()));
        UserPrincipal caller = SecurityUtils.getAuthenticatedPrincipal();
        AutoScalingGroup group = autoScalingService.createGroup(caller.getAccountId(), caller.getUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok("Auto Scaling group created", view(group)));
    }

    @GetMapping
    @Operation(summary = "List the account's Auto Scaling groups")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list() {
        iam.require("autoscaling:DescribeAutoScalingGroups", "*");
        List<Map<String, Object>> groups = autoScalingService.listGroups(SecurityUtils.getAuthenticatedAccountId())
                .stream().map(this::view).toList();
        return ResponseEntity.ok(ApiResponse.ok(groups));
    }

    @GetMapping("/{name}")
    @Operation(summary = "Describe an Auto Scaling group and its instances")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get(@PathVariable String name) {
        iam.require("autoscaling:DescribeAutoScalingGroups", IamAuthorizer.autoScalingGroup(SecurityUtils.getAuthenticatedAccountId(), name));
        return ResponseEntity.ok(ApiResponse.ok(view(autoScalingService.getGroup(SecurityUtils.getAuthenticatedAccountId(), name))));
    }

    @PutMapping("/{name}/capacity")
    @Operation(summary = "Change min, max or desired capacity; instances are launched or terminated to match")
    public ResponseEntity<ApiResponse<Map<String, Object>>> setCapacity(@PathVariable String name, @RequestBody CapacityRequest request) {
        iam.require("autoscaling:UpdateAutoScalingGroup", IamAuthorizer.autoScalingGroup(SecurityUtils.getAuthenticatedAccountId(), name));
        AutoScalingGroup group = autoScalingService.updateCapacity(SecurityUtils.getAuthenticatedAccountId(), name,
                request.minSize(), request.maxSize(), request.desiredCapacity());
        return ResponseEntity.ok(ApiResponse.ok("Capacity updated", view(group)));
    }

    @PostMapping("/{name}/reconcile")
    @Operation(summary = "Run a health check and capacity pass over the group now")
    public ResponseEntity<ApiResponse<AutoScalingService.ReconcileResult>> reconcile(@PathVariable String name) {
        iam.require("autoscaling:UpdateAutoScalingGroup", IamAuthorizer.autoScalingGroup(SecurityUtils.getAuthenticatedAccountId(), name));
        AutoScalingGroup group = autoScalingService.getGroup(SecurityUtils.getAuthenticatedAccountId(), name);
        return ResponseEntity.ok(ApiResponse.ok(autoScalingService.reconcile(group)));
    }

    @GetMapping("/{name}/activities")
    @Operation(summary = "Recent launches, terminations and scaling decisions of the group")
    public ResponseEntity<ApiResponse<List<AutoScalingService.ScalingActivity>>> activities(
            @PathVariable String name, @RequestParam(defaultValue = "50") int limit) {
        iam.require("autoscaling:DescribeScalingActivities", IamAuthorizer.autoScalingGroup(SecurityUtils.getAuthenticatedAccountId(), name));
        String accountId = SecurityUtils.getAuthenticatedAccountId();
        autoScalingService.getGroup(accountId, name);
        return ResponseEntity.ok(ApiResponse.ok(autoScalingService.activities(accountId, name, limit)));
    }

    @DeleteMapping("/{name}")
    @Operation(summary = "Terminate the group's instances and delete the group")
    public ResponseEntity<ApiResponse<String>> delete(@PathVariable String name) {
        iam.require("autoscaling:DeleteAutoScalingGroup", IamAuthorizer.autoScalingGroup(SecurityUtils.getAuthenticatedAccountId(), name));
        autoScalingService.deleteGroup(SecurityUtils.getAuthenticatedAccountId(), name);
        return ResponseEntity.ok(ApiResponse.ok("Auto Scaling group deleted", name));
    }

    private Map<String, Object> view(AutoScalingGroup group) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", group.getId().toString());
        v.put("name", group.getName());
        v.put("instanceType", group.getInstanceType().name());
        v.put("minSize", group.getMinSize());
        v.put("maxSize", group.getMaxSize());
        v.put("desiredCapacity", group.getDesiredCapacity());
        v.put("scaleUpCpu", group.getScaleUpCpu());
        v.put("scaleDownCpu", group.getScaleDownCpu());
        List<Map<String, Object>> instances = autoScalingService.members(group).stream().map(i -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i.getId().toString());
            m.put("name", i.getName());
            m.put("state", i.getState().name());
            m.put("cpuUsage", i.getCpuUsage());
            return m;
        }).toList();
        v.put("instances", instances);
        v.put("runningCount", autoScalingService.members(group).stream()
                .filter(i -> i.getState() == com.minicloud.api.domain.InstanceState.RUNNING).count());
        return v;
    }
}
