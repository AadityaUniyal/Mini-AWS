package com.minicloud.api.route;

import java.net.InetAddress;
import java.util.Arrays;

/**
 * CIDR matching for network ACLs, security groups and IAM {@code aws:SourceIp} conditions.
 *
 * <p>Works on IPv4 and IPv6 literals; an IPv4-mapped IPv6 address ({@code ::ffff:10.0.0.1}, how an
 * IPv4 client looks through a dual-stack socket) counts as its IPv4 address. Host names are never
 * resolved, so matching cannot trigger a DNS lookup. {@code 0.0.0.0/0} and {@code *} match every
 * address, IPv6 included, the way MiniCloud's default "allow all" rules are meant.
 */
public final class CidrMatcher {

    private CidrMatcher() {}

    /** @return whether {@code ip} is inside {@code cidr}; false when either is not a valid literal */
    public static boolean matches(String cidr, String ip) {
        return Boolean.TRUE.equals(contains(cidr, ip));
    }

    /**
     * @return whether {@code ip} is inside {@code cidr} (a bare address means a single host), or null
     *         when either is not a valid IP literal or the prefix length is out of range
     */
    public static Boolean contains(String cidr, String ip) {
        if (cidr == null || ip == null || cidr.isBlank() || ip.isBlank()) {
            return null;
        }
        cidr = cidr.trim();
        byte[] address = literalAddress(ip.trim());
        if (address == null) {
            return null;
        }
        if ("0.0.0.0/0".equals(cidr) || "*".equals(cidr)) {
            return true;
        }
        String[] parts = cidr.split("/", 2);
        byte[] network = literalAddress(parts[0]);
        if (network == null) {
            return null;
        }
        int bits;
        try {
            bits = parts.length == 2 ? Integer.parseInt(parts[1]) : network.length * 8;
        } catch (NumberFormatException e) {
            return null;
        }
        if (bits < 0 || bits > network.length * 8) {
            return null;
        }
        if (network.length != address.length) {
            return false; // an IPv4 range never contains an IPv6 client, and vice versa
        }
        for (int i = 0; i < bits; i++) {
            int mask = 0x80 >>> (i % 8);
            if ((network[i / 8] & mask) != (address[i / 8] & mask)) {
                return false;
            }
        }
        return true;
    }

    /** @return whether {@code cidr} is a valid IPv4 or IPv6 CIDR block (or a bare address) */
    public static boolean isValid(String cidr) {
        if (cidr == null || cidr.isBlank()) {
            return false;
        }
        String[] parts = cidr.trim().split("/", 2);
        return contains(cidr, parts[0]) != null;
    }

    /** Parses an IP literal without ever doing a DNS lookup; null if it is not one. */
    static byte[] literalAddress(String text) {
        boolean v6 = text.contains(":");
        if (text.isEmpty() || !(v6 ? text.matches("[0-9a-fA-F:.]+") : text.matches("\\d{1,3}(\\.\\d{1,3}){3}"))) {
            return null;
        }
        try {
            byte[] bytes = InetAddress.getByName(text).getAddress();
            if (bytes.length == 16 && isV4Mapped(bytes)) {
                return Arrays.copyOfRange(bytes, 12, 16);
            }
            return bytes;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return b[10] == (byte) 0xff && b[11] == (byte) 0xff;
    }
}
