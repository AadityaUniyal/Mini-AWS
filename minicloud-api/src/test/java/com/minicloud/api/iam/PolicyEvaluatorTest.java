package com.minicloud.api.iam;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.api.domain.Policy;
import com.minicloud.api.domain.User;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for the IAM policy language as {@link PolicyEvaluator} implements it. */
class PolicyEvaluatorTest {

    private final PolicyEvaluator evaluator = new PolicyEvaluator(new ObjectMapper());

    private static final PolicyEvaluator.RequestContext FROM_LOOPBACK =
            new PolicyEvaluator.RequestContext("127.0.0.1", false, Instant.parse("2026-06-01T12:00:00Z"));

    private static User user(String inline, String... attached) {
        Set<Policy> policies = new HashSet<>();
        for (String doc : attached) {
            policies.add(Policy.builder().name("p" + policies.size()).document(doc).build());
        }
        return User.builder().id(UUID.randomUUID()).username("alice").accountId("111122223333")
                .rootUser(false).inlinePolicy(inline).policies(policies).build();
    }

    private static String statement(String body) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + body + "]}";
    }

    private boolean allowed(User user, String action, String resource) {
        return evaluator.isAuthorized(user, action, resource, FROM_LOOPBACK);
    }

    @Test
    void nothingIsAllowedWithoutAPolicy() {
        assertFalse(allowed(user(null), "s3:GetObject", "arn:aws:s3:::b/k"));
    }

    @Test
    void theRootUserIsNotSubjectToPolicies() {
        User root = user(statement("{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\"}"));
        root.setRootUser(true);
        assertTrue(allowed(root, "s3:DeleteBucket", "arn:aws:s3:::b"));
    }

    @Test
    void anExplicitDenyBeatsAnAllowInAnotherPolicy() {
        User u = user(statement("{\"Effect\":\"Deny\",\"Action\":\"s3:DeleteObject\",\"Resource\":\"*\"}"),
                statement("{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}"));
        assertTrue(allowed(u, "s3:GetObject", "arn:aws:s3:::b/k"));
        assertFalse(allowed(u, "s3:DeleteObject", "arn:aws:s3:::b/k"));
    }

    @Test
    void wildcardsMatchStarAndQuestionMarkOnly() {
        User u = user(statement("{\"Effect\":\"Allow\",\"Action\":\"s3:Get*\",\"Resource\":\"arn:aws:s3:::logs-202?/*\"}"));
        assertTrue(allowed(u, "s3:GetObject", "arn:aws:s3:::logs-2026/a/b.txt"));
        assertTrue(allowed(u, "S3:getobject", "arn:aws:s3:::logs-2026/x"), "actions are case-insensitive");
        assertFalse(allowed(u, "s3:GetObject", "arn:aws:s3:::logs-20260/x"), "? is exactly one character");
        assertFalse(allowed(u, "s3:PutObject", "arn:aws:s3:::logs-2026/x"));
    }

    @Test
    void regexCharactersInPatternsAreLiteral() {
        assertTrue(PolicyEvaluator.wildcard("arn:aws:s3:::a.b/*", "arn:aws:s3:::a.b/k", false));
        assertFalse(PolicyEvaluator.wildcard("arn:aws:s3:::a.b/*", "arn:aws:s3:::aXb/k", false));
        assertFalse(PolicyEvaluator.wildcard("a+", "aa", false));
        assertTrue(PolicyEvaluator.wildcard("(x)[y]", "(x)[y]", false));
    }

    @Test
    void notActionAndNotResourceInvertTheMatch() {
        User u = user(statement("{\"Effect\":\"Allow\",\"NotAction\":\"iam:*\",\"NotResource\":\"arn:aws:s3:::secret*\"}"));
        assertTrue(allowed(u, "s3:GetObject", "arn:aws:s3:::public/k"));
        assertFalse(allowed(u, "iam:CreateUser", "*"));
        assertFalse(allowed(u, "s3:GetObject", "arn:aws:s3:::secret/k"));
    }

    @Test
    void policyVariablesAreSubstitutedPerValue() {
        User u = user(statement("{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"arn:aws:s3:::home/${aws:username}/*\"}"));
        assertTrue(allowed(u, "s3:PutObject", "arn:aws:s3:::home/alice/notes.txt"));
        assertFalse(allowed(u, "s3:PutObject", "arn:aws:s3:::home/bob/notes.txt"));
    }

    @Test
    void ipAddressConditionsUseRealCidrMatching() {
        User office = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":[\"10.0.0.0/8\"]}}}"));
        User local = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"127.0.0.0/8\"}}}"));
        assertFalse(allowed(office, "s3:GetObject", "*"));
        assertTrue(allowed(local, "s3:GetObject", "*"));

        assertTrue(PolicyEvaluator.inCidr("192.168.1.77", "192.168.1.64/26"));
        assertFalse(PolicyEvaluator.inCidr("192.168.1.128", "192.168.1.64/26"));
        assertTrue(PolicyEvaluator.inCidr("::ffff:10.1.2.3", "10.0.0.0/8"), "IPv4-mapped IPv6 counts as IPv4");
        assertTrue(PolicyEvaluator.inCidr("2001:db8::1", "2001:db8::/32"));
        assertFalse(PolicyEvaluator.inCidr("10.0.0.1", "2001:db8::/32"));
        assertNull(PolicyEvaluator.inCidr("10.0.0.1", "10.0.0.0/40"));
        assertNull(PolicyEvaluator.inCidr("example.com", "10.0.0.0/8"), "host names are never resolved");
    }

    @Test
    void aDenyFromOutsideTheOfficeNetworkBlocksEverything() {
        User u = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"NotIpAddress\":{\"aws:SourceIp\":\"10.0.0.0/8\"}}}"));
        assertFalse(allowed(u, "s3:GetObject", "*"));
        assertTrue(evaluator.isAuthorized(u, "s3:GetObject", "*",
                new PolicyEvaluator.RequestContext("10.20.30.40", false, Instant.now())));
    }

    @Test
    void missingKeysSatisfyIfExistsAndNegatedOperatorsOnly() {
        PolicyEvaluator.RequestContext noIp = new PolicyEvaluator.RequestContext(null, false, Instant.now());
        User ifExists = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddressIfExists\":{\"aws:SourceIp\":\"10.0.0.0/8\"}}}"));
        User plain = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"10.0.0.0/8\"}}}"));
        User negated = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringNotEquals\":{\"aws:SourceIp\":\"10.0.0.1\"}}}"));
        assertTrue(evaluator.isAuthorized(ifExists, "a:b", "*", noIp));
        assertFalse(evaluator.isAuthorized(plain, "a:b", "*", noIp));
        assertTrue(evaluator.isAuthorized(negated, "a:b", "*", noIp));
    }

    @Test
    void dateNumericAndBoolConditions() {
        User beforeDeadline = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"DateLessThan\":{\"aws:CurrentTime\":\"2026-12-31T00:00:00Z\"},"
                + "\"Bool\":{\"aws:SecureTransport\":\"false\"}}}"));
        User afterDeadline = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"DateGreaterThan\":{\"aws:CurrentTime\":\"2026-12-31T00:00:00Z\"}}}"));
        User notThatSecond = user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"NumericNotEquals\":{\"aws:EpochTime\":[\"1\",\"2\"]}}}"));
        assertTrue(allowed(beforeDeadline, "a:b", "*"));
        assertFalse(allowed(afterDeadline, "a:b", "*"));
        assertTrue(allowed(notThatSecond, "a:b", "*"));
    }

    @Test
    void brokenPoliciesFailClosed() {
        String allowAll = statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}");
        assertFalse(allowed(user("{not json", allowAll), "s3:GetObject", "*"), "unparseable policy counts as Deny");
        assertFalse(allowed(user(statement("{\"Effect\":\"Maybe\",\"Action\":\"*\",\"Resource\":\"*\"}"), allowAll),
                "s3:GetObject", "*"));
        assertFalse(allowed(user(statement("{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"x\"}}}"), allowAll), "s3:GetObject", "*"),
                "a Deny with an unknown condition still denies");
        assertFalse(allowed(user(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"x\"}}}")), "s3:GetObject", "*"),
                "an Allow with an unknown condition does not allow");
    }

    @Test
    void validateRejectsWhatTheEvaluatorCannotUnderstand() {
        evaluator.validate(statement("{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\","
                + "\"Condition\":{\"IpAddressIfExists\":{\"aws:SourceIp\":\"10.0.0.0/8\"}}}"));
        assertThrows(IllegalArgumentException.class, () -> evaluator.validate("{oops"));
        assertThrows(IllegalArgumentException.class, () -> evaluator.validate("{\"Version\":\"2012-10-17\"}"));
        assertThrows(IllegalArgumentException.class,
                () -> evaluator.validate(statement("{\"Effect\":\"allow\",\"Action\":\"*\",\"Resource\":\"*\"}")));
        assertThrows(IllegalArgumentException.class,
                () -> evaluator.validate(statement("{\"Effect\":\"Allow\",\"Action\":\"*\",\"NotAction\":\"x\",\"Resource\":\"*\"}")));
        assertThrows(IllegalArgumentException.class,
                () -> evaluator.validate(statement("{\"Effect\":\"Allow\",\"Action\":\"*\"}")));
        assertThrows(IllegalArgumentException.class, () -> evaluator.validate(statement(
                "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\",\"Condition\":{\"ArnLike\":{\"k\":\"v\"}}}")));
    }
}
