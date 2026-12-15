package com.minicloud.api.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Per-client rate limiting with a {@link TokenBucket} per IP address, one bucket for the
 * login/register endpoints and one for the rest of the API.
 *
 * <p>The client is the TCP peer address. {@code X-Forwarded-For} is honoured only when that
 * peer is a configured trusted proxy ({@code minicloud.rate-limit.trusted-proxies}); then
 * the right-most address in the header that is not itself a trusted proxy is used. Trusting
 * the header from anyone would let every request claim a new address and skip the limit.
 */
@Component
@Order(1)
public class RateLimitFilter extends OncePerRequestFilter {

    private final int maxRequestsPerMinute;
    private final int authMaxRequestsPerMinute;
    private final Set<String> trustedProxies;

    private final Cache<String, TokenBucket> buckets = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(5))
            .maximumSize(100_000)
            .build();

    public RateLimitFilter(@Value("${minicloud.rate-limit.api-requests-per-minute:120}") int maxRequestsPerMinute,
                           @Value("${minicloud.rate-limit.auth-requests-per-minute:15}") int authMaxRequestsPerMinute,
                           @Value("${minicloud.rate-limit.trusted-proxies:}") String trustedProxies) {
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.authMaxRequestsPerMinute = authMaxRequestsPerMinute;
        this.trustedProxies = Arrays.stream(trustedProxies.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean authPath = request.getRequestURI().startsWith("/api/v1/auth/");
        int limit = authPath ? authMaxRequestsPerMinute : maxRequestsPerMinute;
        String key = clientIp(request.getRemoteAddr(), request.getHeader("X-Forwarded-For")) + (authPath ? ":auth" : ":api");

        TokenBucket bucket = buckets.get(key, k -> new TokenBucket(limit, System::nanoTime));
        if (!bucket.tryConsume()) {
            response.setStatus(429);
            response.setContentType("application/json");
            response.setHeader("Retry-After", String.valueOf(bucket.secondsUntilNextToken()));
            response.getWriter().write("{\"success\":false,\"message\":\"Rate limit exceeded. Try again later.\",\"data\":null}");
            return;
        }

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(bucket.remaining()));
        filterChain.doFilter(request, response);
    }

    /** The address to limit: the peer, or the closest untrusted hop when the peer is a trusted proxy. */
    String clientIp(String remoteAddr, String forwardedFor) {
        if (forwardedFor == null || forwardedFor.isBlank() || !trustedProxies.contains(remoteAddr)) {
            return remoteAddr;
        }
        List<String> hops = Arrays.stream(forwardedFor.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (int i = hops.size() - 1; i >= 0; i--) {
            if (!trustedProxies.contains(hops.get(i))) {
                return hops.get(i);
            }
        }
        return remoteAddr;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/") || path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs");
    }
}
