package com.minicloud.api.route;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;

/**
 * Decides which hosts the reverse proxy may forward to, so a route cannot turn MiniCloud
 * into a tool for reaching things its users should not (server-side request forgery).
 *
 * <p>MiniCloud instances are local processes, so loopback and private addresses must stay
 * reachable. What is blocked:
 * <ul>
 *   <li>link-local addresses, which include the {@code 169.254.169.254} cloud metadata service;</li>
 *   <li>the unspecified address ({@code 0.0.0.0}, {@code ::}) and multicast addresses;</li>
 *   <li>MiniCloud's own port on this machine, which would loop requests back into the API.</li>
 * </ul>
 * The host is resolved once and the proxy connects to that exact address, so a DNS name that
 * changes its answer between the check and the request (DNS rebinding) cannot slip through.
 */
@Component
public class ProxyTargetPolicy {

    private volatile int serverPort;

    public ProxyTargetPolicy(@Value("${server.port:8080}") int configuredPort) {
        this.serverPort = configuredPort;
    }

    @EventListener
    public void onServerStarted(WebServerInitializedEvent event) {
        serverPort = event.getWebServer().getPort();   // the real port, also when it is random
    }

    /**
     * @return the address to connect to
     * @throws IllegalArgumentException with the reason, when the target is not allowed
     */
    public InetAddress resolveAllowedTarget(String host, int port) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Target host is required");
        }
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("Target port must be between 1 and 65535, not " + port);
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host.trim());
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Target host " + host + " does not resolve");
        }
        for (InetAddress address : addresses) {
            String why = blockedReason(address, port);
            if (why != null) {
                throw new IllegalArgumentException("Target " + host + " (" + address.getHostAddress() + ") is not allowed: " + why);
            }
        }
        return addresses[0];
    }

    private String blockedReason(InetAddress address, int port) {
        if (address.isLinkLocalAddress()) {
            return "link-local addresses, including the cloud metadata service, are blocked";
        }
        if (address.isAnyLocalAddress()) {
            return "the unspecified address is blocked";
        }
        if (address.isMulticastAddress()) {
            return "multicast addresses are blocked";
        }
        if (port == serverPort && isThisMachine(address)) {
            return "that is MiniCloud's own port, so the request would loop back into the API";
        }
        return null;
    }

    private static boolean isThisMachine(InetAddress address) {
        if (address.isLoopbackAddress()) {
            return true;
        }
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException e) {
            return false;
        }
    }
}
