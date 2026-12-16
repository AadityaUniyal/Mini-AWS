package com.minicloud.api.route;

import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.domain.Route;
import com.minicloud.api.domain.RouteRepository;
import com.minicloud.api.domain.User;
import com.minicloud.api.domain.UserRepository;
import com.minicloud.api.dto.ApiResponse;
import com.minicloud.api.exception.ResourceNotFoundException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * RouteController — REST API for MiniRoute reverse proxy rules.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@Tag(name = "MiniRoute", description = "Reverse proxy and load balancing (AWS ALB equivalent)")
public class RouteController {

    private final RouteRepository routeRepository;
    private final ProxyService    proxyService;
    private final UserRepository  userRepository;
    private final com.minicloud.api.audit.AuditService auditService;
    private final ProxyTargetPolicy targetPolicy;

    /**
     * A request to {@code /proxy/...} uses this route when its Host header equals
     * {@code hostPattern}, or when the path after {@code /proxy} starts with {@code pathPrefix}.
     */
    public record CreateRouteRequest(
            String name,
            String hostPattern,
            String pathPrefix,
            String targetHost,
            int targetPort,
            String stripPrefix
    ) {}

    public record RouteResponse(
            String id,
            String name,
            String hostPattern,
            String pathPrefix,
            String targetHost,
            int targetPort,
            String stripPrefix,
            boolean enabled,
            String createdAt
    ) {}

    public record RouteStatusResponse(
            String id,
            String name,
            String hostPattern,
            String targetHost,
            int targetPort,
            boolean enabled,
            String healthStatus
    ) {}

    // ───────────────────── Route CRUD ────────────────────────────────

    @PostMapping("/routes")
    @SecurityRequirement(name = "BearerAuth")
    @Operation(summary = "Create a new routing rule")
    public ResponseEntity<ApiResponse<RouteResponse>> createRoute(
            @RequestBody CreateRouteRequest req,
            Authentication auth) {

        User user = getUser(auth);
        if (req.name() == null || req.name().isBlank()) {
            throw new IllegalArgumentException("Route name is required");
        }
        if (isBlank(req.hostPattern()) && isBlank(req.pathPrefix())) {
            throw new IllegalArgumentException("Give a hostPattern or a pathPrefix, or the route can never match");
        }
        if (!isBlank(req.pathPrefix()) && !req.pathPrefix().startsWith("/")) {
            throw new IllegalArgumentException("pathPrefix must start with /");
        }
        String targetHost = isBlank(req.targetHost()) ? "localhost" : req.targetHost().trim();
        targetPolicy.resolveAllowedTarget(targetHost, req.targetPort());   // 400 with the reason
        if (routeRepository.existsByName(req.name())) {
            throw new IllegalStateException("A route named " + req.name() + " already exists");
        }
        Route route = Route.builder()
                .userId(user.getId())
                .accountId(user.getAccountId())
                .name(req.name())
                .hostPattern(isBlank(req.hostPattern()) ? null : req.hostPattern().trim())
                .domainOrPath(isBlank(req.pathPrefix()) ? null : req.pathPrefix().trim())
                .targetHost(targetHost)
                .targetPort(req.targetPort())
                .stripPrefix(req.stripPrefix())
                .enabled(true)
                .build();

        Route saved = routeRepository.save(route);
        log.info("Route '{}' created: {} → {}:{}", saved.getName(),
                saved.getHostPattern(), saved.getTargetHost(), saved.getTargetPort());
        auditService.recordSuccess(user.getUsername(), "Route", "CreateRoute", saved.getName());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok("Route created", toResponse(saved)));
    }

    @GetMapping("/routes")
    @SecurityRequirement(name = "BearerAuth")
    @Operation(summary = "List all routes for the authenticated user/account")
    public ResponseEntity<ApiResponse<List<RouteResponse>>> listRoutes(Authentication auth) {
        User user = getUser(auth);
        List<Route> routes = user.getAccountId() != null
                ? routeRepository.findByAccountId(user.getAccountId())
                : routeRepository.findByUserId(user.getId());
        List<RouteResponse> list = routes.stream().map(this::toResponse).collect(Collectors.toList());
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    @DeleteMapping("/routes/{id}")
    @SecurityRequirement(name = "BearerAuth")
    @Operation(summary = "Delete a routing rule by ID")
    public ResponseEntity<ApiResponse<String>> deleteRoute(
            @PathVariable String id, Authentication auth) {

        Route route = routeRepository.findById(UUID.fromString(id))
                .orElseThrow(() -> new ResourceNotFoundException("Route not found: " + id));
        SecurityUtils.validateAccountOwnership(route.getAccountId());
        routeRepository.delete(route);
        auditService.recordSuccess(getUser(auth).getUsername(), "Route", "DeleteRoute", route.getName());
        return ResponseEntity.ok(ApiResponse.ok("Route deleted", id));
    }

    @PutMapping("/routes/{id}/enable")
    @SecurityRequirement(name = "BearerAuth")
    @Operation(summary = "Enable a routing rule")
    public ResponseEntity<ApiResponse<RouteResponse>> enableRoute(@PathVariable String id) {
        Route route = routeRepository.findById(UUID.fromString(id))
                .orElseThrow(() -> new ResourceNotFoundException("Route not found: " + id));
        SecurityUtils.validateAccountOwnership(route.getAccountId());
        route.setEnabled(true);
        return ResponseEntity.ok(ApiResponse.ok("Route enabled", toResponse(routeRepository.save(route))));
    }

    @PutMapping("/routes/{id}/disable")
    @SecurityRequirement(name = "BearerAuth")
    @Operation(summary = "Disable a routing rule (keeps the config, pauses forwarding)")
    public ResponseEntity<ApiResponse<RouteResponse>> disableRoute(@PathVariable String id) {
        Route route = routeRepository.findById(UUID.fromString(id))
                .orElseThrow(() -> new ResourceNotFoundException("Route not found: " + id));
        SecurityUtils.validateAccountOwnership(route.getAccountId());
        route.setEnabled(false);
        return ResponseEntity.ok(ApiResponse.ok("Route disabled", toResponse(routeRepository.save(route))));
    }

    @GetMapping("/routes/status")
    @SecurityRequirement(name = "BearerAuth")
    @Operation(summary = "Get all routes with their live health check status")
    public ResponseEntity<ApiResponse<List<RouteStatusResponse>>> getRoutesStatus(Authentication auth) {
        User user = getUser(auth);
        List<Route> routes = user.getAccountId() != null
                ? routeRepository.findByAccountId(user.getAccountId())
                : routeRepository.findByUserId(user.getId());

        List<RouteStatusResponse> list = routes.stream().map(route -> {
            boolean healthy = proxyService.isTargetHealthy(route.getTargetHost(), route.getTargetPort());
            return new RouteStatusResponse(
                    route.getId().toString(),
                    route.getName(),
                    route.getHostPattern(),
                    route.getTargetHost(),
                    route.getTargetPort(),
                    route.isEnabled(),
                    healthy ? "HEALTHY" : "UNHEALTHY"
            );
        }).collect(Collectors.toList());
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    // ───────────────────── Live Proxy Forwarding ──────────────────────

    @RequestMapping(
            value = {"/proxy", "/proxy/{*path}"},
            method = {
                    RequestMethod.GET,     RequestMethod.POST,
                    RequestMethod.PUT,     RequestMethod.DELETE,
                    RequestMethod.PATCH,   RequestMethod.HEAD,
                    RequestMethod.OPTIONS
            }
    )
    @Operation(summary = "Forward a live request through a matched routing rule (public proxy entrance)")
    public ResponseEntity<byte[]> proxyRequest(
            HttpServletRequest request,
            @RequestHeader HttpHeaders headers) throws IOException {

        String hostHeader = request.getHeader("Host");
        String entrance   = request.getContextPath() + "/proxy";
        String path       = request.getRequestURI().substring(Math.min(entrance.length(), request.getRequestURI().length()));
        String query      = request.getQueryString();
        byte[] body       = StreamUtils.copyToByteArray(request.getInputStream());

        Optional<Route> matchingRoute = proxyService.findMatchingRoute(
                SecurityUtils.getAuthenticatedAccountId(), hostHeader, path.isEmpty() ? "/" : path);
        if (matchingRoute.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body("No matching route found".getBytes());
        }

        Map<String, List<String>> headerMap = new HashMap<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        while (headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            headerMap.put(name, Collections.list(request.getHeaders(name)));
        }

        ProxyService.ProxyResponse resp = proxyService.forward(
                matchingRoute.get(),
                query == null ? path : path + "?" + query,
                request.getMethod(),
                headerMap,
                body,
                request.getRemoteAddr()
        );

        HttpHeaders responseHeaders = new HttpHeaders();
        resp.headers().forEach((name, values) -> {
            if (!ProxyService.DROPPED_RESPONSE_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
                responseHeaders.put(name, values);
            }
        });
        return ResponseEntity.status(resp.statusCode()).headers(responseHeaders).body(resp.body());
    }

    // ───────────────────── Helper ────────────────────────────────────

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private User getUser(Authentication auth) {
        if (auth == null) {
            throw new ResourceNotFoundException("No authentication context found");
        }
        return userRepository.findByUsername(auth.getName())
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + auth.getName()));
    }

    private RouteResponse toResponse(Route r) {
        return new RouteResponse(
                r.getId().toString(),
                r.getName(),
                r.getHostPattern(),
                r.getDomainOrPath(),
                r.getTargetHost(),
                r.getTargetPort(),
                r.getStripPrefix(),
                r.isEnabled(),
                r.getCreatedAt() != null ? r.getCreatedAt().toString() : null
        );
    }
}
