package com.minicloud.api.route;

import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class Route53Service {

    /** Record types this resolver serves. */
    public static final Set<String> TYPES = Set.of("A", "AAAA", "CNAME", "TXT", "MX");
    private static final int MAX_CNAME_HOPS = 8;
    private static final Pattern LABELS = Pattern.compile("(\\*\\.)?([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?\\.)+");

    private final HostedZoneRepository zoneRepository;
    private final DnsRecordRepository recordRepository;

    /** One answer of a lookup, as a DNS resolver would return it. */
    public record Answer(String name, String type, long ttl, String value) {}

    /**
     * The result of resolving a name in the caller's hosted zones.
     *
     * @param status NOERROR (answers found), NODATA (the name exists, but not with that type) or NXDOMAIN
     */
    public record Resolution(String name, String type, String status, List<Answer> answers) {}

    public HostedZone createZone(String name, String accountId, String comment) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Zone name is required");
        }
        String zoneName = fqdn(name);
        if (!LABELS.matcher(zoneName).matches() || zoneName.startsWith("*")) {
            throw new IllegalArgumentException("Invalid zone name: " + name);
        }
        if (zoneRepository.findByAccountId(accountId).stream().anyMatch(z -> z.getName().equalsIgnoreCase(zoneName))) {
            throw new IllegalStateException("A hosted zone named " + zoneName + " already exists in this account");
        }
        return zoneRepository.save(HostedZone.builder()
                .name(zoneName)
                .accountId(accountId)
                .comment(comment)
                .callerReference(UUID.randomUUID().toString())
                .createdAt(LocalDateTime.now())
                .build());
    }

    public List<HostedZone> getZones(String accountId) {
        return zoneRepository.findByAccountId(accountId);
    }

    /** The zone, when it belongs to the caller's account; otherwise 404 / 403. */
    public HostedZone getOwnedZone(UUID zoneId) {
        HostedZone zone = zoneRepository.findById(zoneId)
                .orElseThrow(() -> new ResourceNotFoundException("Hosted zone not found: " + zoneId));
        SecurityUtils.validateAccountOwnership(zone.getAccountId());
        return zone;
    }

    public DnsRecord createRecord(UUID zoneId, String name, String type, String value, Long ttl, String accountId) {
        HostedZone zone = getOwnedZone(zoneId);
        if (!zone.getAccountId().equals(accountId)) {
            throw new org.springframework.security.access.AccessDeniedException("Access denied: the zone belongs to another account");
        }
        String recordName = qualify(name, zone);
        String recordType = type.trim().toUpperCase(Locale.ROOT);
        String recordValue = recordType.equals("CNAME") ? cnameTarget(value, zone) : value.trim();
        validateRecord(zone, recordName, recordType, recordValue, ttl);
        List<DnsRecord> sameName = recordRepository.findByHostedZoneId(zone.getId()).stream()
                .filter(r -> r.getName().equalsIgnoreCase(recordName)).toList();
        if (recordType.equals("CNAME") ? !sameName.isEmpty() : sameName.stream().anyMatch(r -> r.getType().equals("CNAME"))) {
            throw new IllegalStateException("A CNAME record cannot share its name with any other record: " + recordName);
        }
        if (sameName.stream().anyMatch(r -> r.getType().equals(recordType) && r.getRecordValue().equalsIgnoreCase(recordValue))) {
            throw new IllegalStateException("That record already exists");
        }
        return recordRepository.save(DnsRecord.builder()
                .hostedZone(zone)
                .name(recordName)
                .type(recordType)
                .recordValue(recordValue)
                .ttl(ttl != null ? ttl : 300L)
                .accountId(accountId)
                .build());
    }

    public List<DnsRecord> getRecords(UUID zoneId) {
        getOwnedZone(zoneId);
        return recordRepository.findByHostedZoneId(zoneId);
    }

    @Transactional
    public void deleteZone(UUID zoneId) {
        HostedZone zone = getOwnedZone(zoneId);
        recordRepository.deleteAll(recordRepository.findByHostedZoneId(zoneId));
        zoneRepository.delete(zone);
    }

    /**
     * Resolves a name against the caller's hosted zones the way an authoritative server would:
     * the most specific zone that contains the name answers, an exact record beats a wildcard
     * ({@code *.example.com.}), and CNAMEs are followed (to at most {@value #MAX_CNAME_HOPS} hops).
     */
    @Transactional(readOnly = true)
    public Resolution resolve(String accountId, String name, String type) {
        String qtype = type == null || type.isBlank() ? "A" : type.trim().toUpperCase(Locale.ROOT);
        if (!TYPES.contains(qtype)) {
            throw new IllegalArgumentException("Unsupported record type: " + type + " (supported: " + new TreeSet<>(TYPES) + ")");
        }
        String qname = fqdn(name);
        List<HostedZone> zones = zoneRepository.findByAccountId(accountId);
        List<Answer> answers = new ArrayList<>();
        String current = qname;
        for (int hop = 0; hop <= MAX_CNAME_HOPS; hop++) {
            List<DnsRecord> records = recordsAt(zones, current);
            if (records == null) {
                // Out of our zones: a CNAME that points elsewhere ends the chain here.
                return new Resolution(qname, qtype, answers.isEmpty() ? "NXDOMAIN" : "NOERROR", answers);
            }
            List<DnsRecord> matching = records.stream().filter(r -> r.getType().equals(qtype)).toList();
            if (!matching.isEmpty()) {
                for (DnsRecord r : matching) {
                    answers.add(new Answer(current, r.getType(), r.getTtl(), r.getRecordValue()));
                }
                return new Resolution(qname, qtype, "NOERROR", answers);
            }
            Optional<DnsRecord> cname = records.stream().filter(r -> r.getType().equals("CNAME")).findFirst();
            if (cname.isEmpty()) {
                String status = !answers.isEmpty() ? "NOERROR" : records.isEmpty() ? "NXDOMAIN" : "NODATA";
                return new Resolution(qname, qtype, status, answers);
            }
            answers.add(new Answer(current, "CNAME", cname.get().getTtl(), cname.get().getRecordValue()));
            current = cname.get().getRecordValue();
        }
        throw new IllegalStateException("CNAME chain for " + qname + " is longer than " + MAX_CNAME_HOPS + " hops or loops");
    }

    /**
     * The address a host name has in the account's private zones, for the reverse proxy; empty
     * when no zone of the account covers the name, so the system resolver is used instead.
     */
    @Transactional(readOnly = true)
    public Optional<String> resolveAddress(String accountId, String host) {
        if (accountId == null || host == null || host.isBlank() || CidrMatcher.isValid(host.trim())) {
            return Optional.empty();
        }
        String fqdn = fqdn(host);
        if (findZone(zoneRepository.findByAccountId(accountId), fqdn).isEmpty()) {
            return Optional.empty();
        }
        for (String type : List.of("A", "AAAA")) {
            Resolution r = resolve(accountId, fqdn, type);
            Optional<String> address = r.answers().stream().filter(a -> a.type().equals(type)).map(Answer::value).findFirst();
            if (address.isPresent()) {
                return address;
            }
        }
        throw new IllegalArgumentException("Host " + host + " has no A or AAAA record in its hosted zone");
    }

    /** Records at a name (exact, else wildcard), an empty list when the zone has none, or null when no zone covers the name. */
    private List<DnsRecord> recordsAt(List<HostedZone> zones, String name) {
        Optional<HostedZone> zone = findZone(zones, name);
        if (zone.isEmpty()) {
            return null;
        }
        List<DnsRecord> all = recordRepository.findByHostedZoneId(zone.get().getId());
        List<DnsRecord> exact = all.stream().filter(r -> r.getName().equalsIgnoreCase(name)).toList();
        if (!exact.isEmpty() || name.equalsIgnoreCase(zone.get().getName())) {
            return exact;
        }
        String wildcard = "*." + name.substring(name.indexOf('.') + 1);
        return all.stream().filter(r -> r.getName().equalsIgnoreCase(wildcard)).toList();
    }

    private static Optional<HostedZone> findZone(List<HostedZone> zones, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return zones.stream()
                .filter(z -> lower.equals(z.getName().toLowerCase(Locale.ROOT))
                        || lower.endsWith("." + z.getName().toLowerCase(Locale.ROOT)))
                .max(Comparator.comparingInt(z -> z.getName().length()));
    }

    private static void validateRecord(HostedZone zone, String name, String type, String value, Long ttl) {
        if (!TYPES.contains(type)) {
            throw new IllegalArgumentException("Unsupported record type: " + type + " (supported: " + new TreeSet<>(TYPES) + ")");
        }
        if (!LABELS.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid record name: " + name);
        }
        String zoneName = zone.getName().toLowerCase(Locale.ROOT);
        if (!name.equals(zoneName) && !name.endsWith("." + zoneName)) {
            throw new IllegalArgumentException(name + " is not inside the zone " + zone.getName());
        }
        if (ttl != null && (ttl < 0 || ttl > 2_147_483_647L)) {
            throw new IllegalArgumentException("TTL must be between 0 and 2147483647 seconds");
        }
        boolean valid = switch (type) {
            case "A" -> !value.contains(":") && CidrMatcher.isValid(value) && !value.contains("/");
            case "AAAA" -> value.contains(":") && CidrMatcher.isValid(value) && !value.contains("/");
            case "CNAME" -> LABELS.matcher(fqdn(value)).matches() && !fqdn(value).equals(name);
            case "MX" -> value.matches("\\d{1,5} +\\S+");
            default -> !value.isEmpty() && value.length() <= 4000;
        };
        if (!valid) {
            throw new IllegalArgumentException("Invalid value for a " + type + " record: " + value);
        }
    }

    /**
     * A record name as given, made absolute: {@code @} is the zone apex, a name ending in a dot is
     * already absolute, and any other name outside the zone is taken as relative to it
     * ({@code www} in {@code example.com.} is {@code www.example.com.}).
     */
    private static String qualify(String name, HostedZone zone) {
        String zoneName = zone.getName().toLowerCase(Locale.ROOT);
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (n.equals("@")) {
            return zoneName;
        }
        if (n.endsWith(".")) {
            return n;
        }
        String absolute = n + ".";
        return absolute.equals(zoneName) || absolute.endsWith("." + zoneName) ? absolute : fqdn(n + "." + zoneName);
    }

    /** A CNAME target: a single label ({@code api}) is in the same zone, anything with a dot is absolute. */
    private static String cnameTarget(String value, HostedZone zone) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        String bare = v.endsWith(".") ? v.substring(0, v.length() - 1) : v;
        return !v.endsWith(".") && !bare.isEmpty() && !bare.contains(".") ? fqdn(bare + "." + zone.getName()) : fqdn(v);
    }

    private static String fqdn(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("A name is required");
        }
        String n = name.trim().toLowerCase(Locale.ROOT);
        return n.endsWith(".") ? n : n + ".";
    }

    public void deleteRecord(UUID recordId) {
        DnsRecord record = recordRepository.findById(recordId)
                .orElseThrow(() -> new ResourceNotFoundException("DNS record not found: " + recordId));
        SecurityUtils.validateAccountOwnership(record.getHostedZone().getAccountId());
        recordRepository.delete(record);
    }
}
