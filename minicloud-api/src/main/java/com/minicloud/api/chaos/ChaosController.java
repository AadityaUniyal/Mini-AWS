package com.minicloud.api.chaos;

import com.minicloud.api.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Chaos Monkey experiments on the caller's own instances.
 */
@RestController
@RequestMapping("/api/v1/chaos")
@RequiredArgsConstructor
@Tag(name = "Chaos Engineering", description = "Kill a random instance's process and watch Auto Scaling replace it")
@SecurityRequirement(name = "BearerAuth")
public class ChaosController {

    private final ChaosService chaosService;

    @PostMapping("/terminate-random-instance")
    @Operation(summary = "Kill the process of a random running instance, then report detection and replacement")
    public ResponseEntity<ApiResponse<ChaosResultDTO>> terminateRandomInstance(
            @Parameter(description = "Auto Scaling group name or id to pick from")
            @RequestParam(required = false) String autoScalingGroupId,
            @Parameter(description = "Same as autoScalingGroupId")
            @RequestParam(required = false) String groupName,
            @RequestBody(required = false) ChaosRequestDTO body) {

        String group = firstNonBlank(autoScalingGroupId, groupName,
                body != null ? body.getAutoScalingGroupId() : null,
                body != null ? body.getGroupName() : null);
        ChaosResultDTO result = chaosService.terminateRandomInstanceAndHeal(group);
        return ResponseEntity.ok(ApiResponse.ok("Chaos experiment executed", result));
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
