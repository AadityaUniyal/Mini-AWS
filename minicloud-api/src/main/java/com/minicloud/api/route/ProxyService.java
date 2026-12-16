package com.minicloud.api.route;

import com.minicloud.api.domain.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * MiniRoute: forwards {@code /proxy/**} requests to the backend of one of the caller's routes,
 * the way an application load balancer does.
 *
 * <p>Every forward goes through, in order: the account's own routes only, {@link ProxyTargetPolicy}
 * (no metadata service, no loop back into MiniCloud), the subnet's network ACL, and the
 * instance's security group. The caller's MiniCloud credentials are never passed on.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProxyService {

    private final RouteRepository routeRepository;
    private final InstanceRepository instanceRepository;
    private final RdsRepository rdsRepository;
    private final SecurityGroupRepository securityGroupRepository;
    private final NetworkingAdvisor networkingAdvisor;
    private final NetworkAclService networkAclService;
    private final ProxyTargetPolicy targetPolicy;
    private final Route53Service route53Service;

    private static final int HEALTH_TIMEOUT_MS  = 3_000;
    private static final int FORWARD_TIMEOUT_MS = 30_000;

    /** Redirects go back to the client: following them here would skip the target check. */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(FORWARD_TIMEOUT_MS))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /**
     * Request headers not passed to the backend: hop-by-hop headers, headers the JDK client sets
     * itself, and the caller's MiniCloud credentials, which belong to MiniCloud, not to the backend.
     */
    private static final Set<String> DROPPED_REQUEST_HEADERS = Set.of(
            "host", "content-length", "transfer-encoding", "connection", "keep-alive", "upgrade",
            "expect", "te", "trailer", "proxy-connection", "proxy-authorization",
            "authorization", "cookie");

    /** Response headers the servlet container computes itself. */
    static final Set<String> DROPPED_RESPONSE_HEADERS = Set.of(
            "content-length", "transfer-encoding", "connection", "keep-alive");

    /**
     * The caller's enabled route for this request: a route whose host pattern equals the Host
     * header (port ignored), else the one with the longest path prefix that matches.
     */
    public Optional<Route> findMatchingRoute(String accountId, String hostHeader, String path) {
        List<Route> routes = routeRepository.findByAccountIdAndEnabledTrue(accountId);
        String host = hostWithoutPort(hostHeader);
        Optional<Route> byHost = routes.stream()
                .filter(r -> r.getHostPattern() != null && !r.getHostPattern().isBlank())
                .filter(r -> r.getHostPattern().equalsIgnoreCase(host))
                .findFirst();
        if (byHost.isPresent()) {
            return byHost;
        }
        String requestPath = path == null || path.isEmpty() ? "/" : path;
        return routes.stream()
                .filter(r -> r.getDomainOrPath() != null && !r.getDomainOrPath().isBlank())
                .filter(r -> requestPath.startsWith(r.getDomainOrPath()))
                .max(Comparator.comparingInt(r -> r.getDomainOrPath().length()));
    }

    /**
     * @param path the request path after {@code /proxy}, with its query string
     */
    public ProxyResponse forward(Route route, String path, String method,
                                 Map<String, List<String>> incomingHeaders, byte[] body, String clientIp) {
        InetAddress target;
        try {
            // A name in one of the route owner's hosted zones resolves through Route 53 first.
            String host = route53Service.resolveAddress(route.getAccountId(), route.getTargetHost())
                    .orElse(route.getTargetHost());
            target = targetPolicy.resolveAllowedTarget(host, route.getTargetPort());
        } catch (IllegalArgumentException e) {
            log.warn("Proxy blocked for route '{}': {}", route.getName(), e.getMessage());
            return ProxyResponse.error(403, "Forbidden: " + e.getMessage());
        }

        UUID subnetId = route.getEc2InstanceId() == null ? null
                : instanceRepository.findById(route.getEc2InstanceId()).map(Instance::getSubnetId).orElse(null);
        if (subnetId != null && !networkAclService.isTrafficAllowed(subnetId, route.getTargetPort(), "TCP", clientIp)) {
            log.warn("Proxy blocked by network ACL for route '{}' to {}:{}",
                    route.getName(), route.getTargetHost(), route.getTargetPort());
            return ProxyResponse.error(403, "Forbidden: blocked by the subnet's network ACL");
        }
        if (!isAllowedBySecurityGroup(route, clientIp)) {
            log.warn("Proxy blocked by security group for route '{}' to {}:{}",
                    route.getName(), route.getTargetHost(), route.getTargetPort());
            return ProxyResponse.error(403, "Forbidden: blocked by the security group");
        }

        String forwardPath = path == null || path.isEmpty() ? "/" : path;
        String strip = route.getStripPrefix();
        if (strip != null && !strip.isBlank() && forwardPath.startsWith(strip)) {
            forwardPath = forwardPath.substring(strip.length());
        }
        if (!forwardPath.startsWith("/")) {
            forwardPath = "/" + forwardPath;
        }
        URI uri = URI.create("http://" + literal(target) + ":" + route.getTargetPort() + forwardPath);
        log.debug("Proxying {} {} -> {}", method, path, uri);

        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(FORWARD_TIMEOUT_MS));
            if (incomingHeaders != null) {
                incomingHeaders.forEach((name, values) -> {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (!DROPPED_REQUEST_HEADERS.contains(lower) && !lower.startsWith("x-amz-")) {
                        values.forEach(value -> request.header(name, value));
                    }
                });
            }
            request.header("X-Forwarded-By", "MiniRoute");
            request.header("X-Forwarded-Host", route.getTargetHost());
            request.method(method == null ? "GET" : method, body == null || body.length == 0
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body));

            HttpResponse<byte[]> response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            routeRepository.incrementRequestCount(route.getId());
            return new ProxyResponse(response.statusCode(), response.headers().map(), response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProxyResponse.error(502, "Bad Gateway: interrupted");
        } catch (Exception e) {
            log.warn("Proxy forward failed for route '{}': {}", route.getName(), e.toString());
            return ProxyResponse.error(502, "Bad Gateway: backend unreachable");
        }
    }

    @Scheduled(fixedDelay = 30_000)
    public void runHealthChecks() {
        for (Route route : routeRepository.findAllByEnabledTrue()) {
            boolean nowHealthy = isTargetHealthy(route.getTargetHost(), route.getTargetPort());
            if (route.isHealthy() != nowHealthy) {
                log.warn("Route '{}' is now {}", route.getName(), nowHealthy ? "HEALTHY" : "UNHEALTHY");
            }
            // A targeted update: saving the whole entity would race with request counting.
            routeRepository.updateHealth(route.getId(), nowHealthy, LocalDateTime.now());
        }
    }

    /** A TCP connect to an allowed target; a target the policy blocks is never contacted. */
    public boolean isTargetHealthy(String host, int port) {
        InetAddress target;
        try {
            target = targetPolicy.resolveAllowedTarget(host, port);
        } catch (IllegalArgumentException e) {
            return false;
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(target, port), HEALTH_TIMEOUT_MS);
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private boolean isAllowedBySecurityGroup(Route route, String clientIp) {
        SecurityGroup sg = null;
        if (route.getEc2InstanceId() != null) {
            sg = instanceRepository.findById(route.getEc2InstanceId())
                    .flatMap(i -> i.getSecurityGroupId() != null ? securityGroupRepository.findById(i.getSecurityGroupId()) : Optional.empty())
                    .orElse(null);
        }
        if (sg == null) {
            sg = rdsRepository.findByPort(route.getTargetPort())
                    .filter(db -> route.getAccountId() != null && route.getAccountId().equals(db.getAccountId()))
                    .flatMap(db -> db.getSecurityGroupId() != null ? securityGroupRepository.findById(db.getSecurityGroupId()) : Optional.empty())
                    .orElse(null);
        }
        return sg == null || networkingAdvisor.isIngressAllowed(sg, route.getTargetPort(), SecurityGroupRule.Protocol.TCP, clientIp);
    }

    private static String hostWithoutPort(String hostHeader) {
        if (hostHeader == null) {
            return "";
        }
        if (hostHeader.startsWith("[")) {                       // [::1]:8080
            int end = hostHeader.indexOf(']');
            return end > 0 ? hostHeader.substring(1, end) : hostHeader;
        }
        int colon = hostHeader.indexOf(':');
        return colon >= 0 ? hostHeader.substring(0, colon) : hostHeader;
    }

    private static String literal(InetAddress address) {
        return address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
    }

    public record ProxyResponse(int statusCode, Map<String, List<String>> headers, byte[] body) {
        public static ProxyResponse error(int code, String message) {
            return new ProxyResponse(code, Map.of("Content-Type", List.of("text/plain; charset=utf-8")),
                    message.getBytes(StandardCharsets.UTF_8));
        }
    }
}
