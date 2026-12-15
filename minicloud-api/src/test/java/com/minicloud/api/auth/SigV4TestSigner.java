package com.minicloud.api.auth;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Signs requests the way an AWS SDK does, for tests that talk to the S3 wire API. It reuses
 * the verifier's canonical-request steps, which {@link SigV4VerifierTest} checks against
 * AWS's own published signatures.
 */
public final class SigV4TestSigner {

    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private SigV4TestSigner() {
    }

    /**
     * Returns the headers to send: {@code x-amz-date}, {@code x-amz-content-sha256} and
     * {@code Authorization}. {@code host} is signed but must be sent by the HTTP client itself.
     */
    public static Map<String, String> sign(String method, String path, String query, String host,
                                           String accessKeyId, String secret, Instant now) {
        String amzDate = AMZ_DATE.format(now);
        Map<String, String> headers = new TreeMap<>();
        headers.put("host", host);
        headers.put("x-amz-date", amzDate);
        headers.put("x-amz-content-sha256", SigV4Verifier.EMPTY_PAYLOAD_SHA256);
        List<String> signed = new ArrayList<>(headers.keySet());

        SigV4Verifier.Authorization scope = new SigV4Verifier.Authorization(
                accessKeyId, amzDate.substring(0, 8), "us-east-1", "s3", signed, "");
        String canonical = SigV4Verifier.canonicalRequest(new SigV4Verifier.SignedRequest(method, path, query, headers), signed);
        String signature = SigV4Verifier.signature(secret, scope, SigV4Verifier.stringToSign(scope, amzDate, canonical));

        Map<String, String> toSend = new TreeMap<>(headers);
        toSend.remove("host");
        toSend.put("Authorization", SigV4Verifier.ALGORITHM + " Credential=" + accessKeyId + "/" + scope.scope()
                + ", SignedHeaders=" + String.join(";", signed) + ", Signature=" + signature);
        return toSend;
    }
}
