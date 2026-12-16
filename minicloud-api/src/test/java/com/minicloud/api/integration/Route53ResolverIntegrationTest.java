package com.minicloud.api.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Route 53 answers lookups from the caller's own hosted zones, like an authoritative DNS server. */
class Route53ResolverIntegrationTest extends FreshSchemaIntegrationTestSupport {

    private HttpHeaders admin;
    private String zone;
    private String zoneId;

    @BeforeEach
    void zoneWithRecords() throws Exception {
        admin = loginAsSeededAdmin();
        zone = "r53-" + suffix() + ".test.";
        zoneId = ok(call(HttpMethod.POST, "/api/v1/route53/zones", Map.of("name", zone), admin))
                .path("data").path("id").asText();
        record("www", "A", "10.0.0.10");
        record("www", "A", "10.0.0.11");
        record("api", "CNAME", "www." + zone);
        record("old", "CNAME", "api");                  // relative target, chained twice
        record("*.apps", "A", "10.0.9.9");
        record("@", "TXT", "v=spf1 -all");
        record("v6", "AAAA", "2001:db8::10");
    }

    private ResponseEntity<String> addRecord(String name, String type, String value) {
        return call(HttpMethod.POST, "/api/v1/route53/records",
                Map.of("zoneId", zoneId, "name", name, "type", type, "value", value), admin);
    }

    private void record(String name, String type, String value) throws Exception {
        ok(addRecord(name, type, value));
    }

    private JsonNode resolve(String name, String type, HttpHeaders who) throws Exception {
        return ok(call(HttpMethod.GET, "/api/v1/route53/resolve?name=" + name + "&type=" + type, null, who)).path("data");
    }

    @Test
    void aRecordsAnswerDirectly() throws Exception {
        JsonNode r = resolve("www." + zone, "A", admin);
        assertEquals("NOERROR", r.path("status").asText());
        assertEquals(2, r.path("answers").size());
        assertNotNull(findBy(r.path("answers"), "value", "10.0.0.11"));
        assertEquals("2001:db8::10", resolve("v6." + zone, "AAAA", admin).path("answers").get(0).path("value").asText());
    }

    @Test
    void cnameChainsAreFollowed() throws Exception {
        JsonNode r = resolve("OLD." + zone.substring(0, zone.length() - 1), "A", admin);   // case and trailing dot do not matter
        assertEquals("NOERROR", r.path("status").asText());
        JsonNode answers = r.path("answers");
        assertEquals(4, answers.size(), answers.toString());
        assertEquals("CNAME", answers.get(0).path("type").asText());
        assertEquals("api." + zone, answers.get(0).path("value").asText());
        assertEquals("www." + zone, answers.get(1).path("value").asText());
        assertEquals("A", answers.get(2).path("type").asText());
    }

    @Test
    void wildcardsNxdomainAndNodata() throws Exception {
        assertEquals("10.0.9.9", resolve("shop.apps." + zone, "A", admin).path("answers").get(0).path("value").asText());
        assertEquals("NXDOMAIN", resolve("missing." + zone, "A", admin).path("status").asText());
        assertEquals("NODATA", resolve("www." + zone, "AAAA", admin).path("status").asText());
        assertEquals("v=spf1 -all", resolve(zone, "TXT", admin).path("answers").get(0).path("value").asText());
        assertEquals("NXDOMAIN", resolve("example.org", "A", admin).path("status").asText(), "not one of our zones");
    }

    @Test
    void recordsAreValidated() {
        assertEquals(HttpStatus.BAD_REQUEST, addRecord("bad", "A", "10.0.0.300").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, addRecord("bad", "A", "2001:db8::1").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, addRecord("bad", "SRV", "x").getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, addRecord("host.other-zone.test.", "A", "10.0.0.1").getStatusCode());
        assertEquals(HttpStatus.CONFLICT, addRecord("www", "CNAME", "api." + zone).getStatusCode(),
                "a CNAME cannot sit next to the A records of www");
        assertEquals(HttpStatus.CONFLICT, addRecord("api", "TXT", "hello").getStatusCode(),
                "nothing else can sit next to a CNAME");
        assertEquals(HttpStatus.CONFLICT, addRecord("www", "A", "10.0.0.10").getStatusCode(), "duplicate record");
        assertEquals(HttpStatus.CONFLICT, call(HttpMethod.POST, "/api/v1/route53/zones", Map.of("name", zone), admin)
                .getStatusCode(), "duplicate zone in one account");
    }

    @Test
    void anotherAccountDoesNotSeeTheseNames() throws Exception {
        HttpHeaders other = registerAndLogIn("r53-" + suffix());
        assertEquals("NXDOMAIN", resolve("www." + zone, "A", other).path("status").asText());
    }
}
