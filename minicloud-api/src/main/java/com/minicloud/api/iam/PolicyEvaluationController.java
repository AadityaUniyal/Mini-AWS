package com.minicloud.api.iam;

import com.minicloud.api.auth.AccountGuard;
import com.minicloud.api.dto.ApiResponse;
import com.minicloud.api.domain.*;
import com.minicloud.api.iam.PolicyEvaluator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Internal endpoint for other microservices to evaluate IAM policies.
 * Called by the API Gateway or other services to check authorization.
 */
@RestController
@RequestMapping("/api/v1/iam/evaluate")
@RequiredArgsConstructor
@Tag(name = "Policy Evaluation", description = "Internal policy evaluation endpoint for service-to-service calls")
@SecurityRequirement(name = "BearerAuth")
public class PolicyEvaluationController {

    private final PolicyEvaluator policyEvaluator;
    private final AccountGuard accountGuard;

    @GetMapping
    @Operation(summary = "Evaluate whether a user is authorized for an action on a resource")
    public ResponseEntity<ApiResponse<Boolean>> evaluate(
            @RequestParam String username,
            @RequestParam String action,
            @RequestParam String resource) {

        // Only users of the caller's own account can be evaluated; others are 404 / 403.
        User user = accountGuard.requireUserInCallerAccount(username);
        boolean authorized = policyEvaluator.isAuthorized(user, action, resource);
        return ResponseEntity.ok(ApiResponse.ok(authorized));
    }
}

