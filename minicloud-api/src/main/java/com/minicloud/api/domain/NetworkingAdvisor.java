package com.minicloud.api.domain;

import com.minicloud.api.route.CidrMatcher;
import org.springframework.stereotype.Component;

import java.util.Random;

/**
 * NetworkingAdvisor: instance IP assignment and security group evaluation.
 */
@Component
public class NetworkingAdvisor {

    private final Random random = new Random();

    public String assignPrivateIp() {
        return "172.31." + random.nextInt(255) + "." + random.nextInt(255);
    }

    public String assignPublicIp() {
        return "54.210." + random.nextInt(255) + "." + random.nextInt(255);
    }

    /**
     * Security groups are allow-lists: traffic is let in only when some ingress rule covers its
     * protocol, port and source address. A resource without a security group is not filtered.
     *
     * @param sourceIp the client's address; a rule's CIDR must contain it
     */
    public boolean isIngressAllowed(SecurityGroup sg, int port, SecurityGroupRule.Protocol protocol, String sourceIp) {
        if (sg == null) return true;
        return sg.getRules().stream()
                .filter(r -> r.getType() == SecurityGroupRule.RuleType.INGRESS)
                .filter(r -> r.getProtocol() == protocol || r.getProtocol() == SecurityGroupRule.Protocol.ALL)
                .filter(r -> r.getFromPort() == -1 || (port >= r.getFromPort() && port <= r.getToPort()))
                .anyMatch(r -> CidrMatcher.matches(r.getCidrIp() == null ? "0.0.0.0/0" : r.getCidrIp(), sourceIp));
    }
}
