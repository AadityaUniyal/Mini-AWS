package com.minicloud.api.route;

import com.minicloud.api.domain.NetworkingAdvisor;
import com.minicloud.api.domain.SecurityGroup;
import com.minicloud.api.domain.SecurityGroupRule;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** CIDR matching as network ACLs and security groups use it, and security groups honouring it. */
class CidrMatcherTest {

    @Test
    void ipv4Ranges() {
        assertTrue(CidrMatcher.matches("10.0.0.0/16", "10.0.254.1"));
        assertFalse(CidrMatcher.matches("10.0.0.0/16", "10.1.0.1"));
        assertTrue(CidrMatcher.matches("10.0.0.5", "10.0.0.5"), "a bare address is a /32");
        assertFalse(CidrMatcher.matches("10.0.0.5", "10.0.0.6"));
        assertTrue(CidrMatcher.matches("0.0.0.0/0", "203.0.113.9"));
    }

    @Test
    void ipv6AndMappedAddresses() {
        assertTrue(CidrMatcher.matches("2001:db8::/32", "2001:db8:1::5"));
        assertFalse(CidrMatcher.matches("2001:db8::/32", "2001:db9::5"));
        assertTrue(CidrMatcher.matches("::1/128", "0:0:0:0:0:0:0:1"));
        assertTrue(CidrMatcher.matches("127.0.0.0/8", "::ffff:127.0.0.1"), "IPv4 client on a dual-stack socket");
        assertFalse(CidrMatcher.matches("10.0.0.0/8", "::1"));
        assertTrue(CidrMatcher.matches("0.0.0.0/0", "::1"), "the allow-all default covers IPv6 clients too");
    }

    @Test
    void invalidInputNeverMatchesAndIsNeverResolved() {
        assertNull(CidrMatcher.contains("10.0.0.0/33", "10.0.0.1"));
        assertNull(CidrMatcher.contains("10.0.0.0/8", "localhost"));
        assertNull(CidrMatcher.contains("10.0.0.0/8", "300.1.1.1"));
        assertFalse(CidrMatcher.matches("10.0.0.0/8", null));
        assertTrue(CidrMatcher.isValid("192.168.0.0/24"));
        assertTrue(CidrMatcher.isValid("2001:db8::/48"));
        assertFalse(CidrMatcher.isValid("192.168.0.0/40"));
        assertFalse(CidrMatcher.isValid("example.com/24"));
    }

    @Test
    void securityGroupsOnlyLetInTheirSourceRanges() {
        SecurityGroup sg = SecurityGroup.builder().name("web").rules(new ArrayList<>(List.of(
                SecurityGroupRule.builder().type(SecurityGroupRule.RuleType.INGRESS)
                        .protocol(SecurityGroupRule.Protocol.TCP).fromPort(80).toPort(80).cidrIp("0.0.0.0/0").build(),
                SecurityGroupRule.builder().type(SecurityGroupRule.RuleType.INGRESS)
                        .protocol(SecurityGroupRule.Protocol.TCP).fromPort(22).toPort(22).cidrIp("10.0.0.0/8").build(),
                SecurityGroupRule.builder().type(SecurityGroupRule.RuleType.EGRESS)
                        .protocol(SecurityGroupRule.Protocol.ALL).fromPort(-1).toPort(-1).cidrIp("0.0.0.0/0").build()
        ))).build();
        NetworkingAdvisor advisor = new NetworkingAdvisor();
        SecurityGroupRule.Protocol tcp = SecurityGroupRule.Protocol.TCP;

        assertTrue(advisor.isIngressAllowed(sg, 80, tcp, "203.0.113.9"));
        assertTrue(advisor.isIngressAllowed(sg, 22, tcp, "10.1.2.3"));
        assertFalse(advisor.isIngressAllowed(sg, 22, tcp, "203.0.113.9"), "SSH only from 10.0.0.0/8");
        assertFalse(advisor.isIngressAllowed(sg, 443, tcp, "10.1.2.3"), "no rule for 443; egress rules do not count");
        assertFalse(advisor.isIngressAllowed(sg, 80, SecurityGroupRule.Protocol.UDP, "10.1.2.3"));
    }
}
