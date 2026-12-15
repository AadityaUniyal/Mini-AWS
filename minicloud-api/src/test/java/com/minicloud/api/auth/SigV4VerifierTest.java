package com.minicloud.api.auth;

import com.minicloud.api.auth.SigV4Verifier.Rejected;
import com.minicloud.api.auth.SigV4Verifier.Result;
import com.minicloud.api.auth.SigV4Verifier.SignedRequest;
import com.minicloud.api.auth.SigV4Verifier.Verified;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The signed requests below are the worked examples in AWS's S3 documentation
 * ("Signature Calculations for the Authorization Header"), with AWS's example
 * credentials. If the verifier accepts them, it computes signatures exactly as AWS does.
 */
class SigV4VerifierTest {

    private static final String KEY_ID = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final Instant SIGNED_AT = Instant.parse("2013-05-24T00:00:00Z");
    private static final String HOST = "examplebucket.s3.amazonaws.com";

    private static Result verify(SignedRequest request, Instant now) {
        return SigV4Verifier.verify(request, id -> KEY_ID.equals(id) ? Optional.of(SECRET) : Optional.empty(), now);
    }

    private static Map<String, String> headers(String signedHeaders, String signature, String... extra) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("authorization", "AWS4-HMAC-SHA256 Credential=" + KEY_ID + "/20130524/us-east-1/s3/aws4_request,"
                + "SignedHeaders=" + signedHeaders + ",Signature=" + signature);
        headers.put("host", HOST);
        headers.put("x-amz-date", "20130524T000000Z");
        for (int i = 0; i < extra.length; i += 2) {
            headers.put(extra[i], extra[i + 1]);
        }
        return headers;
    }

    private static SignedRequest getObject(String signature) {
        return new SignedRequest("GET", "/test.txt", null, headers(
                "host;range;x-amz-content-sha256;x-amz-date", signature,
                "range", "bytes=0-9",
                "x-amz-content-sha256", SigV4Verifier.EMPTY_PAYLOAD_SHA256));
    }

    @Test
    void awsExampleGetObject() {
        Result result = verify(getObject("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"), SIGNED_AT);
        assertEquals(new Verified(KEY_ID), result);
    }

    @Test
    void awsExamplePutObjectWithEscapedKey() {
        SignedRequest request = new SignedRequest("PUT", "/test$file.text", null, headers(
                "date;host;x-amz-content-sha256;x-amz-date;x-amz-storage-class",
                "98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd",
                "date", "Fri, 24 May 2013 00:00:00 GMT",
                "x-amz-content-sha256", "44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072",
                "x-amz-storage-class", "REDUCED_REDUNDANCY"));
        assertEquals(new Verified(KEY_ID), verify(request, SIGNED_AT));
    }

    @Test
    void awsExampleGetBucketLifecycleWithValuelessQuery() {
        SignedRequest request = new SignedRequest("GET", "/", "lifecycle", headers(
                "host;x-amz-content-sha256;x-amz-date",
                "fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543",
                "x-amz-content-sha256", SigV4Verifier.EMPTY_PAYLOAD_SHA256));
        assertEquals(new Verified(KEY_ID), verify(request, SIGNED_AT));
    }

    @Test
    void awsExampleListObjectsWithUnsortedQuery() {
        SignedRequest request = new SignedRequest("GET", "/", "max-keys=2&prefix=J", headers(
                "host;x-amz-content-sha256;x-amz-date",
                "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7",
                "x-amz-content-sha256", SigV4Verifier.EMPTY_PAYLOAD_SHA256));
        assertEquals(new Verified(KEY_ID), verify(request, SIGNED_AT));
    }

    @Test
    void aChangedSignatureIsRejected() {
        Result result = verify(getObject("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb42"), SIGNED_AT);
        assertEquals(new Rejected("Signature does not match"), result);
    }

    @Test
    void aChangedRequestIsRejected() {
        SignedRequest original = getObject("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41");
        SignedRequest otherObject = new SignedRequest("GET", "/secret.txt", null, original.headers());
        assertEquals(new Rejected("Signature does not match"), verify(otherObject, SIGNED_AT));
    }

    @Test
    void anUnknownKeyIsRejected() {
        Result result = SigV4Verifier.verify(getObject("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"),
                id -> Optional.empty(), SIGNED_AT);
        assertEquals(new Rejected("Unknown or inactive access key"), result);
    }

    @Test
    void oldRequestsCannotBeReplayed() {
        Result result = verify(getObject("f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"),
                SIGNED_AT.plus(Duration.ofMinutes(16)));
        assertInstanceOf(Rejected.class, result);
        assertTrue(((Rejected) result).reason().contains("15 minutes"));
    }

    @Test
    void anyStringStartingWithTheAlgorithmIsNotEnough() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("authorization", "AWS4-HMAC-SHA256 anything");
        headers.put("host", HOST);
        headers.put("x-amz-date", "20130524T000000Z");
        assertInstanceOf(Rejected.class, verify(new SignedRequest("GET", "/", null, headers), SIGNED_AT));
    }

    @Test
    void canonicalQueryEncodesAndSorts() {
        assertEquals("a=1&b=x%20y&prefix=J%2B", SigV4Verifier.canonicalQuery("prefix=J%2B&b=x%20y&a=1"));
        assertEquals("acl=", SigV4Verifier.canonicalQuery("acl"));
    }
}
