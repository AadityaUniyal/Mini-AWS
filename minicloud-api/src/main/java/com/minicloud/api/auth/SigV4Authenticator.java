package com.minicloud.api.auth;

import com.minicloud.api.domain.AccessKey;
import com.minicloud.api.domain.AccessKeyRepository;
import com.minicloud.api.domain.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Authenticates AWS-SDK/CLI requests signed with an IAM access key. The signature is
 * checked with {@link SigV4Verifier}; on success the caller acts as the key's owner, with
 * that user's own account and role.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SigV4Authenticator {

    private final AccessKeyRepository accessKeyRepository;
    private final SecretCipher secretCipher;
    private final Clock clock = Clock.systemUTC();

    public Optional<UserPrincipal> authenticate(HttpServletRequest request) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name.toLowerCase(Locale.ROOT), String.join(",", Collections.list(request.getHeaders(name))));
        }
        SigV4Verifier.SignedRequest signed = new SigV4Verifier.SignedRequest(
                request.getMethod(), request.getRequestURI(), request.getQueryString(), headers);

        Map<String, AccessKey> found = new LinkedHashMap<>();
        SigV4Verifier.Result result = SigV4Verifier.verify(signed, keyId -> lookupSecret(keyId, found), clock.instant());

        if (result instanceof SigV4Verifier.Verified verified) {
            User user = found.get(verified.accessKeyId()).getUser();
            return Optional.of(new UserPrincipal(user.getUsername(), user.getId(), user.getAccountId(),
                    user.getRole() != null ? user.getRole().name() : null, Boolean.TRUE.equals(user.getRootUser())));
        }
        log.warn("Rejected SigV4 request {} {}: {}", request.getMethod(), request.getRequestURI(),
                ((SigV4Verifier.Rejected) result).reason());
        return Optional.empty();
    }

    private Optional<String> lookupSecret(String keyId, Map<String, AccessKey> found) {
        return accessKeyRepository.findWithUserByKeyId(keyId)
                .filter(AccessKey::isActive)
                .filter(key -> key.getUser().isEnabled())
                .filter(key -> key.getSecretKeyEncrypted() != null)
                .map(key -> {
                    found.put(keyId, key);
                    return secretCipher.decrypt(key.getSecretKeyEncrypted());
                });
    }
}
