package com.minicloud.api.integration;

import com.minicloud.api.domain.Bucket;
import com.minicloud.api.domain.BucketRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** S3 behaviour that clients depend on: usage counters, BucketNotEmpty, and paged listings. */
class S3SemanticsIntegrationTest extends FreshSchemaIntegrationTestSupport {

    @Autowired
    BucketRepository bucketRepository;

    private HttpHeaders admin;
    private String bucket;

    @BeforeEach
    void emptyBucket() throws Exception {
        admin = loginAsSeededAdmin();
        bucket = "sem-" + suffix();
        assertEquals(HttpStatus.OK, call(HttpMethod.PUT, "/s3/" + bucket, null, admin).getStatusCode());
    }

    private ResponseEntity<String> put(String key, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(admin);
        headers.setContentType(MediaType.TEXT_PLAIN);
        return restTemplate.exchange("/s3/" + bucket + "/" + key, HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(body, headers), String.class);
    }

    private Bucket stored() {
        return bucketRepository.findByName(bucket).orElseThrow();
    }

    private static List<String> keys(String xml) {
        List<String> keys = new ArrayList<>();
        Matcher m = Pattern.compile("<Key>([^<]*)</Key>").matcher(xml);
        while (m.find()) {
            keys.add(m.group(1));
        }
        return keys;
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<" + name + ">([^<]*)</" + name + ">").matcher(xml);
        return m.find() ? m.group(1) : null;
    }

    @Test
    void overwritingAKeyDoesNotInflateTheUsageCounters() {
        assertEquals(HttpStatus.OK, put("a.txt", "12345").getStatusCode());
        assertEquals(HttpStatus.OK, put("a.txt", "123").getStatusCode());
        assertEquals(HttpStatus.OK, put("b.txt", "1").getStatusCode());
        assertEquals(2, stored().getObjectCount());
        assertEquals(4, stored().getTotalSizeBytes());

        assertEquals(HttpStatus.NO_CONTENT, call(HttpMethod.DELETE, "/s3/" + bucket + "/a.txt", null, admin).getStatusCode());
        assertEquals(1, stored().getObjectCount());
        assertEquals(1, stored().getTotalSizeBytes());
    }

    @Test
    void aBucketMustExistAndBeEmptyForItsLifecycle() {
        ResponseEntity<String> first = put("x", "y");
        put("k", "v");
        ResponseEntity<String> noBucket = restTemplate.exchange("/s3/no-such-" + suffix() + "/k", HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>("v", admin), String.class);
        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, noBucket.getStatusCode(), "PutObject does not create buckets");
        assertTrue(noBucket.getBody().contains("NoSuchBucket"));

        ResponseEntity<String> notEmpty = call(HttpMethod.DELETE, "/s3/" + bucket, null, admin);
        assertEquals(HttpStatus.CONFLICT, notEmpty.getStatusCode());
        assertTrue(notEmpty.getBody().contains("BucketNotEmpty"));

        call(HttpMethod.DELETE, "/s3/" + bucket + "/x", null, admin);
        call(HttpMethod.DELETE, "/s3/" + bucket + "/k", null, admin);
        assertEquals(HttpStatus.NO_CONTENT, call(HttpMethod.DELETE, "/s3/" + bucket, null, admin).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, call(HttpMethod.DELETE, "/s3/" + bucket, null, admin).getStatusCode());
    }

    @Test
    void listingsAreSortedAndPaged() {
        for (String key : List.of("e", "b", "d", "a", "c")) {
            put(key, key);
        }
        // ListObjectsV2 with continuation tokens
        List<String> seen = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            String xml = call(HttpMethod.GET, "/s3/" + bucket + "?list-type=2&max-keys=2"
                    + (token != null ? "&continuation-token=" + token : ""), null, admin).getBody();
            seen.addAll(keys(xml));
            token = "true".equals(tag(xml, "IsTruncated")) ? tag(xml, "NextContinuationToken") : null;
            pages++;
        } while (token != null && pages < 10);
        assertEquals(List.of("a", "b", "c", "d", "e"), seen);
        assertEquals(3, pages);

        // ListObjects (v1) with a marker
        String v1 = call(HttpMethod.GET, "/s3/" + bucket + "?max-keys=3&marker=a", null, admin).getBody();
        assertEquals(List.of("b", "c", "d"), keys(v1));
        assertEquals("true", tag(v1, "IsTruncated"));
        assertEquals("d", tag(v1, "NextMarker"));
    }
}
