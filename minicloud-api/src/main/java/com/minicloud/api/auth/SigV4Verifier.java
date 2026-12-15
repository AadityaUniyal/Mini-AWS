package com.minicloud.api.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Verifies AWS Signature Version 4 ({@code Authorization: AWS4-HMAC-SHA256 ...}) the way
 * AWS does: rebuild the canonical request from what arrived, derive the signing key from
 * the caller's secret, and compare signatures in constant time. No AWS SDK is involved.
 *
 * <p>Scope: header-based signing as used by the AWS CLI and SDKs for S3. The payload hash
 * is taken from {@code x-amz-content-sha256} (S3 clients always send it; it may also be
 * {@code UNSIGNED-PAYLOAD}). Presigned URLs and per-chunk signatures of streaming uploads
 * are not checked; the request's seed signature is.
 */
public final class SigV4Verifier {

    public static final String ALGORITHM = "AWS4-HMAC-SHA256";
    static final String EMPTY_PAYLOAD_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(15);

    /** What arrived over the wire. Header names must be lower case; repeated values are joined with ",". */
    public record SignedRequest(String method, String rawPath, String rawQuery, Map<String, String> headers) {
    }

    /** The parsed {@code Authorization} header. */
    public record Authorization(String accessKeyId, String date, String region, String service,
                                List<String> signedHeaders, String signature) {
        String scope() {
            return date + "/" + region + "/" + service + "/aws4_request";
        }
    }

    public sealed interface Result permits Verified, Rejected {
    }

    public record Verified(String accessKeyId) implements Result {
    }

    public record Rejected(String reason) implements Result {
    }

    private SigV4Verifier() {
    }

    /**
     * @param secretLookup returns the raw secret for an access key id, or empty when the key
     *                     is unknown or inactive
     * @param now          the server's current time, for the clock-skew check
     */
    public static Result verify(SignedRequest request, Function<String, Optional<String>> secretLookup, Instant now) {
        String header = request.headers().get("authorization");
        Optional<Authorization> parsed = parse(header);
        if (parsed.isEmpty()) {
            return new Rejected("Malformed AWS4-HMAC-SHA256 Authorization header");
        }
        Authorization auth = parsed.get();

        String amzDate = request.headers().get("x-amz-date");
        if (amzDate == null) {
            return new Rejected("Missing x-amz-date header");
        }
        Instant signedAt;
        try {
            signedAt = Instant.from(AMZ_DATE.parse(amzDate));
        } catch (DateTimeParseException e) {
            return new Rejected("Invalid x-amz-date: " + amzDate);
        }
        if (!amzDate.startsWith(auth.date())) {
            return new Rejected("Credential scope date does not match x-amz-date");
        }
        if (Duration.between(signedAt, now).abs().compareTo(MAX_CLOCK_SKEW) > 0) {
            return new Rejected("Request time is more than 15 minutes from the server's time");
        }
        if (!auth.signedHeaders().contains("host")) {
            return new Rejected("The host header must be signed");
        }
        for (String name : auth.signedHeaders()) {
            if (!request.headers().containsKey(name)) {
                return new Rejected("Signed header is missing from the request: " + name);
            }
        }

        Optional<String> secret = secretLookup.apply(auth.accessKeyId());
        if (secret.isEmpty()) {
            return new Rejected("Unknown or inactive access key");
        }

        String expected = signature(secret.get(), auth, stringToSign(auth, amzDate, canonicalRequest(request, auth.signedHeaders())));
        boolean match = MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                auth.signature().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
        return match ? new Verified(auth.accessKeyId()) : new Rejected("Signature does not match");
    }

    /** Parses {@code AWS4-HMAC-SHA256 Credential=AKID/date/region/service/aws4_request, SignedHeaders=a;b, Signature=hex}. */
    public static Optional<Authorization> parse(String header) {
        if (header == null || !header.startsWith(ALGORITHM + " ")) {
            return Optional.empty();
        }
        String credential = null;
        String signedHeaders = null;
        String signature = null;
        for (String part : header.substring(ALGORITHM.length()).split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            switch (kv[0].trim()) {
                case "Credential" -> credential = kv[1].trim();
                case "SignedHeaders" -> signedHeaders = kv[1].trim();
                case "Signature" -> signature = kv[1].trim();
                default -> { }
            }
        }
        if (credential == null || signedHeaders == null || signature == null || !signature.matches("[0-9a-fA-F]{64}")) {
            return Optional.empty();
        }
        String[] scope = credential.split("/");
        if (scope.length != 5 || !"aws4_request".equals(scope[4]) || !scope[1].matches("\\d{8}")) {
            return Optional.empty();
        }
        List<String> headers = List.of(signedHeaders.toLowerCase(Locale.ROOT).split(";"));
        return Optional.of(new Authorization(scope[0], scope[1], scope[2], scope[3], headers, signature));
    }

    static String canonicalRequest(SignedRequest request, List<String> signedHeaders) {
        StringBuilder canonical = new StringBuilder()
                .append(request.method().toUpperCase(Locale.ROOT)).append('\n')
                .append(canonicalPath(request.rawPath())).append('\n')
                .append(canonicalQuery(request.rawQuery())).append('\n');
        for (String name : signedHeaders) {
            canonical.append(name).append(':').append(canonicalHeaderValue(request.headers().get(name))).append('\n');
        }
        canonical.append('\n').append(String.join(";", signedHeaders)).append('\n');
        String payloadHash = request.headers().get("x-amz-content-sha256");
        canonical.append(payloadHash != null ? payloadHash : EMPTY_PAYLOAD_SHA256);
        return canonical.toString();
    }

    static String stringToSign(Authorization auth, String amzDate, String canonicalRequest) {
        return ALGORITHM + '\n' + amzDate + '\n' + auth.scope() + '\n' + hex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
    }

    static String signature(String secret, Authorization auth, String stringToSign) {
        byte[] key = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), auth.date());
        key = hmac(key, auth.region());
        key = hmac(key, auth.service());
        key = hmac(key, "aws4_request");
        return hex(hmac(key, stringToSign));
    }

    /**
     * S3 signs each path segment URI-encoded once and does not normalise the path. Decoding
     * then re-encoding each segment gives that form whatever escaping the client chose.
     */
    static String canonicalPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        List<String> segments = new ArrayList<>();
        for (String segment : rawPath.split("/", -1)) {
            segments.add(uriEncode(decode(segment)));
        }
        return String.join("/", segments);
    }

    static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            String[] kv = pair.split("=", 2);
            pairs.add(new String[]{uriEncode(decode(kv[0])), kv.length == 2 ? uriEncode(decode(kv[1])) : ""});
        }
        pairs.sort((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]));
        List<String> encoded = new ArrayList<>();
        for (String[] kv : pairs) {
            encoded.add(kv[0] + "=" + kv[1]);
        }
        return String.join("&", encoded);
    }

    private static String canonicalHeaderValue(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ");
    }

    /** RFC 3986 encoding as AWS defines it: only A-Z a-z 0-9 - _ . ~ stay as they are. */
    static String uriEncode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append(c);
            } else {
                out.append('%').append(String.format("%02X", b & 0xFF));
            }
        }
        return out.toString();
    }

    private static String decode(String value) {
        // '+' is a literal plus in SigV4 paths and queries, not a space.
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
