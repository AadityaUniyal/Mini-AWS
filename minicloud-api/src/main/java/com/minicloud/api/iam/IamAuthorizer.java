package com.minicloud.api.iam;

import com.minicloud.api.audit.AuditService;
import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.auth.UserPrincipal;
import com.minicloud.api.domain.User;
import com.minicloud.api.domain.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * The one place a service asks "may the caller do this?" in IAM terms.
 *
 * <p>Account isolation is checked separately (another account's resource is 403 or 404 whatever
 * the policies say). This adds the IAM layer inside an account: the account's root user may do
 * anything, and every other user only what their attached and inline policies allow, evaluated by
 * {@link PolicyEvaluator} with the request's source IP and time. Calls made by the server itself
 * (scheduled jobs, Auto Scaling) carry no caller and are not checked here; they check the user
 * they act for themselves.
 */
@Component
@RequiredArgsConstructor
public class IamAuthorizer {

    public static final String REGION = "us-east-1";

    private final UserRepository userRepository;
    private final PolicyEvaluator policyEvaluator;
    private final AuditService auditService;

    /** @throws AccessDeniedException when the caller's policies do not allow {@code action} on {@code resource} */
    @Transactional(readOnly = true)
    public void require(String action, String resource) {
        Optional<UserPrincipal> principal = SecurityUtils.getOptionalPrincipal();
        if (principal.isEmpty() || principal.get().isRoot()) {
            return;
        }
        User user = principal.get().getUserId() == null ? null
                : userRepository.findById(principal.get().getUserId()).orElse(null);
        if (user == null) {
            throw new AccessDeniedException("Access Denied: unknown user for " + action);
        }
        if (!policyEvaluator.isAuthorized(user, action, resource)) {
            auditService.recordFailure(user.getUsername(), service(action), action, resource, "Access Denied by IAM policy");
            throw new AccessDeniedException("Access Denied: " + user.getUsername() + " is not allowed to perform "
                    + action + " on " + resource);
        }
    }

    private static String service(String action) {
        int colon = action.indexOf(':');
        return colon > 0 ? action.substring(0, colon).toUpperCase() : "IAM";
    }

    // ARN builders, so every service names its resources the way policies expect.

    public static String s3Bucket(String bucket) {
        return "arn:aws:s3:::" + bucket;
    }

    public static String s3Object(String bucket, String key) {
        String k = key == null ? "" : key.startsWith("/") ? key.substring(1) : key;
        return "arn:aws:s3:::" + bucket + "/" + k;
    }

    public static String lambdaFunction(String accountId, String name) {
        return "arn:aws:lambda:" + REGION + ":" + accountId + ":function:" + name;
    }

    public static String sqsQueue(String accountId, String name) {
        return "arn:aws:sqs:" + REGION + ":" + accountId + ":" + name;
    }

    public static String snsTopic(String accountId, String name) {
        return "arn:aws:sns:" + REGION + ":" + accountId + ":" + name;
    }

    public static String rdsInstance(String accountId, String name) {
        return "arn:aws:rds:" + REGION + ":" + accountId + ":db:" + name;
    }

    public static String ec2Instance(String accountId, Object instanceId) {
        return "arn:aws:ec2:" + REGION + ":" + accountId + ":instance/" + instanceId;
    }

    public static String autoScalingGroup(String accountId, String name) {
        return "arn:aws:autoscaling:" + REGION + ":" + accountId + ":autoScalingGroup:*:autoScalingGroupName/" + name;
    }
}
