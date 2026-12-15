package com.minicloud.cli.commands;

import com.minicloud.cli.CliException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HelpersTest {

    @Test
    void bucketNamesAcceptTheS3Prefix() {
        assertEquals("photos", BaseCommand.bucketName("photos"));
        assertEquals("photos", BaseCommand.bucketName("s3://photos/"));
        assertThrows(CliException.class, () -> BaseCommand.bucketName("s3://"));
    }

    @Test
    void objectKeysKeepTheirSlashesButEncodeEverythingElse() {
        assertEquals("/api/v1/storage/buckets/docs/objects/a%20b/c%2Bd.txt", S3Command.objectPath("docs", "a b/c+d.txt"));
    }

    @Test
    void humanReadableSizes() {
        assertEquals("512 B", BaseCommand.humanBytes(512));
        assertEquals("1.5 KB", BaseCommand.humanBytes(1536));
        assertEquals("5.0 MB", BaseCommand.humanBytes(5L * 1024 * 1024));
    }

    @Test
    void webSocketAddressFollowsTheEndpointScheme() {
        assertEquals(URI.create("ws://localhost:8080/ws-events/tasks"),
                WatchCommand.webSocketUri("http://localhost:8080", "/ws-events/tasks"));
        assertEquals(URI.create("wss://cloud.example.test/minicloud/ws-events/tasks"),
                WatchCommand.webSocketUri("https://cloud.example.test/minicloud/", "/ws-events/tasks"));
    }

    @Test
    void moneyKeepsSmallAmountsReadable() {
        assertEquals("8.35 USD", BillingCommand.money(new BigDecimal("8.35"), "USD"));
        assertEquals("0.0002 USD", BillingCommand.money(new BigDecimal("0.00017"), "USD"));
        assertEquals("0.00 USD", BillingCommand.money(null, "USD"));
    }
}
