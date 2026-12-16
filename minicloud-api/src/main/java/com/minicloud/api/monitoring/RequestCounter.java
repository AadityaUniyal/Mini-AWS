package com.minicloud.api.monitoring;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the API requests the server answers and how many of them failed with a 5xx status,
 * so the system metrics table records real traffic instead of zeros.
 */
@Component
public class RequestCounter extends OncePerRequestFilter {

    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong serverErrors = new AtomicLong();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean failed = true;
        try {
            chain.doFilter(request, response);
            failed = response.getStatus() >= 500;
        } finally {
            requests.incrementAndGet();
            if (failed) {
                serverErrors.incrementAndGet();
            }
        }
    }

    /** Requests and 5xx answers counted since the previous call, which resets both. */
    public long[] drain() {
        return new long[] {requests.getAndSet(0), serverErrors.getAndSet(0)};
    }
}
