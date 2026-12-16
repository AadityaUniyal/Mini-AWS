package com.minicloud.api.messaging;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * One SQS queue of one account. Queue names are unique per account, as in AWS, so two accounts
 * can both own {@code orders}. The message stores are internal and never serialised: listing
 * queues must not hand out message bodies.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SqsQueue {
    private String accountId;
    private String name;
    private String arn;

    @Builder.Default
    private boolean fifo = false;

    @Builder.Default
    private int visibilityTimeoutSeconds = 30;

    @Builder.Default
    private int maxReceiveCount = 3;

    /** Name of the dead-letter queue in the same account, or null. */
    private String deadLetterQueueName;

    @Builder.Default
    private Instant createdAt = Instant.now();

    /** Visible messages. For a FIFO queue this deque is kept in send order (by sequence number). */
    @JsonIgnore
    @Builder.Default
    private ConcurrentLinkedDeque<QueueMessage> readyMessages = new ConcurrentLinkedDeque<>();

    /** Standard queues only: a lock-free ring buffer for new messages. Redeliveries use readyMessages. */
    @Builder.Default
    private boolean useRingBuffer = false;

    @JsonIgnore
    @Builder.Default
    private LockFreeRingBufferQueue<QueueMessage> ringBuffer = new LockFreeRingBufferQueue<>(65536);

    /** Received but not yet deleted, by receipt handle. */
    @JsonIgnore
    @Builder.Default
    private ConcurrentHashMap<String, QueueMessage> inFlightMessages = new ConcurrentHashMap<>();

    /** FIFO deduplication: deduplication id to the message it first accepted. */
    @JsonIgnore
    @Builder.Default
    private ConcurrentHashMap<String, DedupRecord> deduplicationCache = new ConcurrentHashMap<>();

    /** The first message accepted for a deduplication id, and when the 5-minute window closes. */
    public record DedupRecord(String messageId, Instant expiresAt) {
    }
}
