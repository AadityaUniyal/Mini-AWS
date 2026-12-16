package com.minicloud.api.iam;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.api.domain.Policy;
import com.minicloud.api.domain.User;
import com.minicloud.api.route.CidrMatcher;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Evaluates IAM identity policies the way AWS does for a single account:
 * <ol>
 *   <li>an explicit {@code Deny} in any statement wins;</li>
 *   <li>otherwise an explicit {@code Allow} grants access;</li>
 *   <li>otherwise access is denied (implicit deny).</li>
 * </ol>
 * Statements support {@code Action}/{@code NotAction}, {@code Resource}/{@code NotResource}, the
 * {@code *} and {@code ?} wildcards, policy variables ({@code ${aws:username}} and others), and
 * these condition operators, each optionally with the {@code IfExists} suffix: the String
 * operators, {@code IpAddress}/{@code NotIpAddress} (real CIDR matching, IPv4 and IPv6),
 * {@code Bool}, {@code Date*} and {@code Numeric*}.
 *
 * <p>Context keys: {@code aws:username}, {@code aws:userid}, {@code aws:PrincipalAccount},
 * {@code aws:SourceIp} (the client address of the current request), {@code aws:CurrentTime},
 * {@code aws:EpochTime}, {@code aws:SecureTransport} and {@code aws:RequestedRegion}.
 *
 * <p>The evaluator fails closed: a policy document that cannot be parsed, or a condition operator
 * it does not know, counts as a Deny, so a broken Deny never turns into access. {@link #validate}
 * lets callers refuse such documents before they are saved.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PolicyEvaluator {

    private static final Set<String> CONDITION_OPERATORS = Set.of(
            "StringEquals", "StringNotEquals", "StringEqualsIgnoreCase", "StringNotEqualsIgnoreCase",
            "StringLike", "StringNotLike", "IpAddress", "NotIpAddress", "Bool",
            "DateEquals", "DateNotEquals", "DateLessThan", "DateLessThanEquals", "DateGreaterThan", "DateGreaterThanEquals",
            "NumericEquals", "NumericNotEquals", "NumericLessThan", "NumericLessThanEquals",
            "NumericGreaterThan", "NumericGreaterThanEquals");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)}");

    private final ObjectMapper mapper;

    /** The facts a policy can test, besides the action and resource. */
    public record RequestContext(String sourceIp, boolean secureTransport, Instant time) {

        /** The current HTTP request's client address and scheme, or no address outside a request. */
        public static RequestContext current() {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                HttpServletRequest request = attrs.getRequest();
                return new RequestContext(request.getRemoteAddr(), request.isSecure(), Instant.now());
            }
            return new RequestContext(null, false, Instant.now());
        }
    }

    private enum Decision { ALLOW, DENY, NEUTRAL }

    private enum ConditionResult { MATCH, NO_MATCH, UNKNOWN }

    public boolean isAuthorized(User user, String action, String resource) {
        return isAuthorized(user, action, resource, RequestContext.current());
    }

    public boolean isAuthorized(User user, String action, String resource, RequestContext context) {
        if (Boolean.TRUE.equals(user.getRootUser())) {
            return true; // the account's root user is not subject to identity policies
        }
        List<String> documents = new ArrayList<>();
        if (user.getInlinePolicy() != null && !user.getInlinePolicy().isBlank()) {
            documents.add(user.getInlinePolicy());
        }
        if (user.getPolicies() != null) {
            for (Policy policy : user.getPolicies()) {
                documents.add(policy.getDocument());
            }
        }
        boolean allowed = false;
        for (String document : documents) {
            Decision decision = evaluateDocument(document, action, resource, user, context);
            if (decision == Decision.DENY) {
                return false;
            }
            allowed |= decision == Decision.ALLOW;
        }
        return allowed;
    }

    /**
     * Checks that a policy document is something this evaluator understands.
     *
     * @throws IllegalArgumentException describing the first problem found
     */
    public void validate(String document) {
        JsonNode root;
        try {
            root = mapper.readTree(document);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("Policy is not valid JSON: " + e.getOriginalMessage());
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Policy must be a JSON object");
        }
        JsonNode statements = root.get("Statement");
        if (statements == null || !(statements.isObject() || statements.isArray())) {
            throw new IllegalArgumentException("Policy needs a Statement object or array");
        }
        for (JsonNode stmt : statements.isArray() ? statements : List.of(statements)) {
            String effect = stmt.path("Effect").asText("");
            if (!effect.equals("Allow") && !effect.equals("Deny")) {
                throw new IllegalArgumentException("Effect must be \"Allow\" or \"Deny\", not \"" + effect + "\"");
            }
            if (stmt.has("Action") == stmt.has("NotAction")) {
                throw new IllegalArgumentException("Each statement needs exactly one of Action and NotAction");
            }
            if (stmt.has("Resource") == stmt.has("NotResource")) {
                throw new IllegalArgumentException("Each statement needs exactly one of Resource and NotResource");
            }
            JsonNode condition = stmt.get("Condition");
            if (condition != null) {
                if (!condition.isObject()) {
                    throw new IllegalArgumentException("Condition must be an object");
                }
                for (Iterator<String> ops = condition.fieldNames(); ops.hasNext(); ) {
                    String op = ops.next();
                    if (!CONDITION_OPERATORS.contains(baseOperator(op))) {
                        throw new IllegalArgumentException("Unsupported condition operator: " + op);
                    }
                    if (!condition.get(op).isObject()) {
                        throw new IllegalArgumentException("Condition " + op + " must map keys to values");
                    }
                }
            }
        }
    }

    // ── Evaluation ───────────────────────────────────────────────────────────

    private Decision evaluateDocument(String document, String action, String resource, User user, RequestContext context) {
        JsonNode statements;
        try {
            statements = mapper.readTree(document).get("Statement");
        } catch (Exception e) {
            log.error("Policy of user {} cannot be parsed; treating it as Deny: {}", user.getUsername(), e.getMessage());
            return Decision.DENY;
        }
        if (statements == null || !(statements.isObject() || statements.isArray())) {
            log.error("Policy of user {} has no Statement; treating it as Deny", user.getUsername());
            return Decision.DENY;
        }
        Decision result = Decision.NEUTRAL;
        for (JsonNode stmt : statements.isArray() ? statements : List.of(statements)) {
            Decision decision = evaluateStatement(stmt, action, resource, user, context);
            if (decision == Decision.DENY) {
                return Decision.DENY;
            }
            if (decision == Decision.ALLOW) {
                result = Decision.ALLOW;
            }
        }
        return result;
    }

    private Decision evaluateStatement(JsonNode stmt, String action, String resource, User user, RequestContext context) {
        boolean deny = "Deny".equals(stmt.path("Effect").asText());
        if (!deny && !"Allow".equals(stmt.path("Effect").asText())) {
            return deny(user, "a statement has an unknown Effect");
        }

        boolean actionMatch = stmt.has("Action") ? anyMatches(stmt.get("Action"), action, true, user)
                : stmt.has("NotAction") && !anyMatches(stmt.get("NotAction"), action, true, user);
        boolean resourceMatch = stmt.has("Resource") ? anyMatches(stmt.get("Resource"), resource, false, user)
                : stmt.has("NotResource") && !anyMatches(stmt.get("NotResource"), resource, false, user);
        if (!actionMatch || !resourceMatch) {
            return Decision.NEUTRAL;
        }

        ConditionResult conditions = evaluateConditions(stmt.get("Condition"), user, context);
        if (conditions == ConditionResult.UNKNOWN) {
            // Fail closed: an Allow we cannot check does not apply, a Deny we cannot check does.
            return deny ? deny(user, "a Deny statement has a condition that cannot be evaluated") : Decision.NEUTRAL;
        }
        if (conditions == ConditionResult.NO_MATCH) {
            return Decision.NEUTRAL;
        }
        return deny ? Decision.DENY : Decision.ALLOW;
    }

    private Decision deny(User user, String why) {
        log.warn("Policy of user {}: {}; treating it as Deny", user.getUsername(), why);
        return Decision.DENY;
    }

    private ConditionResult evaluateConditions(JsonNode conditions, User user, RequestContext context) {
        if (conditions == null || conditions.isNull()) {
            return ConditionResult.MATCH;
        }
        if (!conditions.isObject()) {
            return ConditionResult.UNKNOWN;
        }
        // Operators are ANDed, keys within an operator are ANDed, values for one key are ORed.
        for (Iterator<Map.Entry<String, JsonNode>> ops = conditions.fields(); ops.hasNext(); ) {
            Map.Entry<String, JsonNode> op = ops.next();
            String operator = op.getKey();
            boolean ifExists = operator.endsWith("IfExists");
            String base = baseOperator(operator);
            if (!CONDITION_OPERATORS.contains(base) || !op.getValue().isObject()) {
                return ConditionResult.UNKNOWN;
            }
            for (Iterator<Map.Entry<String, JsonNode>> keys = op.getValue().fields(); keys.hasNext(); ) {
                Map.Entry<String, JsonNode> key = keys.next();
                String actual = contextValue(key.getKey(), user, context);
                if (actual == null) {
                    // As in AWS: a missing key satisfies ...IfExists and the negated operators.
                    if (ifExists || isNegated(base)) continue;
                    return ConditionResult.NO_MATCH;
                }
                List<String> expected = new ArrayList<>();
                if (key.getValue().isArray()) {
                    key.getValue().forEach(v -> expected.add(substitute(v.asText(), user)));
                } else {
                    expected.add(substitute(key.getValue().asText(), user));
                }
                Boolean matched = matchesCondition(base, expected, actual);
                if (matched == null) {
                    return ConditionResult.UNKNOWN;
                }
                if (!matched) {
                    return ConditionResult.NO_MATCH;
                }
            }
        }
        return ConditionResult.MATCH;
    }

    private static boolean isNegated(String operator) {
        return operator.startsWith("StringNot") || operator.equals("NotIpAddress") || operator.endsWith("NotEquals");
    }

    private static String baseOperator(String operator) {
        return operator.endsWith("IfExists") ? operator.substring(0, operator.length() - "IfExists".length()) : operator;
    }

    /** @return whether the condition holds, or null when a value cannot be interpreted */
    private static Boolean matchesCondition(String operator, List<String> expected, String actual) {
        // Negated operators hold when the value matches none of the listed values.
        return switch (operator) {
            case "StringEquals" -> expected.stream().anyMatch(actual::equals);
            case "StringNotEquals" -> expected.stream().noneMatch(actual::equals);
            case "StringEqualsIgnoreCase" -> expected.stream().anyMatch(actual::equalsIgnoreCase);
            case "StringNotEqualsIgnoreCase" -> expected.stream().noneMatch(actual::equalsIgnoreCase);
            case "StringLike" -> expected.stream().anyMatch(p -> wildcard(p, actual, false));
            case "StringNotLike" -> expected.stream().noneMatch(p -> wildcard(p, actual, false));
            case "Bool" -> expected.stream().anyMatch(v -> v.equalsIgnoreCase(actual));
            case "IpAddress", "NotIpAddress" -> {
                boolean any = false;
                for (String cidr : expected) {
                    Boolean in = inCidr(actual, cidr);
                    if (in == null) yield null;
                    any |= in;
                }
                yield operator.equals("IpAddress") == any;
            }
            default -> operator.startsWith("Date") ? compare(operator.substring(4), expected, actual, true)
                    : compare(operator.substring(7), expected, actual, false);
        };
    }

    private static Boolean compare(String relation, List<String> expected, String actual, boolean dates) {
        try {
            double a = dates ? epochMillis(actual) : Double.parseDouble(actual);
            boolean negated = relation.equals("NotEquals");
            boolean any = false;
            for (String e : expected) {
                double x = dates ? epochMillis(e) : Double.parseDouble(e);
                int c = Double.compare(a, x);
                any |= switch (relation) {
                    case "Equals", "NotEquals" -> c == 0;
                    case "LessThan" -> c < 0;
                    case "LessThanEquals" -> c <= 0;
                    case "GreaterThan" -> c > 0;
                    case "GreaterThanEquals" -> c >= 0;
                    default -> throw new IllegalArgumentException(relation);
                };
            }
            return negated != any;   // NotEquals holds when the value equals none of them
        } catch (NumberFormatException | DateTimeParseException e) {
            return null;
        }
    }

    private static double epochMillis(String value) {
        if (value.chars().allMatch(Character::isDigit)) {
            return Long.parseLong(value) * 1000.0; // aws:EpochTime style seconds
        }
        return OffsetDateTime.parse(value).toInstant().toEpochMilli();
    }

    /** @return whether {@code ip} is inside {@code cidr} (or equal to a bare address), or null if either is invalid */
    static Boolean inCidr(String ip, String cidr) {
        if ("0.0.0.0/0".equals(cidr.trim())) {
            // In a policy this is "any IPv4 client", unlike the allow-all default of network rules.
            Boolean lowerHalf = CidrMatcher.contains("0.0.0.0/1", ip);
            return lowerHalf == null ? null : lowerHalf || CidrMatcher.matches("128.0.0.0/1", ip);
        }
        return CidrMatcher.contains(cidr, ip);
    }

    private static String contextValue(String key, User user, RequestContext context) {
        return switch (key.toLowerCase(Locale.ROOT)) {
            case "aws:username" -> user.getUsername();
            case "aws:userid" -> user.getId() != null ? user.getId().toString() : null;
            case "aws:principalaccount" -> user.getAccountId();
            case "aws:sourceip" -> context.sourceIp();
            case "aws:securetransport" -> String.valueOf(context.secureTransport());
            case "aws:currenttime" -> context.time().toString();
            case "aws:epochtime" -> String.valueOf(context.time().getEpochSecond());
            case "aws:requestedregion" -> "us-east-1";
            default -> null;
        };
    }

    // ── Matching ─────────────────────────────────────────────────────────────

    private boolean anyMatches(JsonNode patterns, String value, boolean ignoreCase, User user) {
        if (value == null) {
            return false;
        }
        if (patterns.isTextual()) {
            return wildcard(substitute(patterns.asText(), user), value, ignoreCase);
        }
        if (patterns.isArray()) {
            for (JsonNode p : patterns) {
                if (wildcard(substitute(p.asText(), user), value, ignoreCase)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Replaces policy variables inside one value; unknown variables are left as they are. */
    private static String substitute(String value, User user) {
        if (!value.contains("${")) {
            return value;
        }
        return VARIABLE.matcher(value).replaceAll(m -> {
            String v = contextValue(m.group(1), user, new RequestContext(null, false, Instant.now()));
            return java.util.regex.Matcher.quoteReplacement(v != null ? v : m.group());
        });
    }

    /** IAM wildcards: {@code *} is any run of characters, {@code ?} is one; everything else is literal. */
    static boolean wildcard(String pattern, String value, boolean ignoreCase) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '*' || c == '?') {
                if (!literal.isEmpty()) {
                    regex.append(Pattern.quote(literal.toString()));
                    literal.setLength(0);
                }
                regex.append(c == '*' ? ".*" : ".");
            } else {
                literal.append(c);
            }
        }
        if (!literal.isEmpty()) {
            regex.append(Pattern.quote(literal.toString()));
        }
        int flags = Pattern.DOTALL | (ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
        return Pattern.compile(regex.toString(), flags).matcher(value).matches();
    }
}
