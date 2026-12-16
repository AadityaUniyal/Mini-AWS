package com.minicloud.api.auth;

import com.minicloud.api.domain.User;
import com.minicloud.api.domain.UserRepository;
import com.minicloud.api.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * For endpoints that name a user (by id or username) rather than a resource: the user must be
 * in the caller's account, or the call fails with 404 / 403 like any other cross-account access.
 */
@Component
@RequiredArgsConstructor
public class AccountGuard {

    private final UserRepository userRepository;

    public User requireUserInCallerAccount(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));
        SecurityUtils.validateAccountOwnership(user.getAccountId());
        return user;
    }

    public User requireUserInCallerAccount(String username) {
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + username));
        SecurityUtils.validateAccountOwnership(user.getAccountId());
        return user;
    }
}
