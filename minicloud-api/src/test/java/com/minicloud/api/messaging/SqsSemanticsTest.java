package com.minicloud.api.messaging;

import com.minicloud.api.exception.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The SQS and SNS behaviour consumers rely on, checked directly against the services. */
class SqsSemanticsTest {

    private static final String A = "111111111111";
    private static final String B = "222222222222";

    private SqsService sqs;
    private SnsService sns;

    @BeforeEach
    void setUp() {
        sqs = new SqsService();
        sns = new SnsService(sqs, null, null, null);
    }

    /** Lets every message received with a zero visibility timeout expire, then runs the sweeper. */
    private void expireInFlight() throws InterruptedException {
        Thread.sleep(5);
        sqs.processVisibilityTimeouts();
    }

    private static List<String> bodies(List<QueueMessage> messages) {
        return messages.stream().map(QueueMessage::getBody).toList();
    }

    @Test
    @DisplayName("FIFO: a group is blocked while one of its messages is in flight; other groups are not")
    void fifoGroupIsBlockedWhileInFlight() {
        sqs.createQueue(A, "orders.fifo", true, null, 3);
        sqs.sendMessage(A, "orders.fifo", "a1", "A", "1");
        sqs.sendMessage(A, "orders.fifo", "a2", "A", "2");
        sqs.sendMessage(A, "orders.fifo", "b1", "B", "3");

        assertEquals(List.of("a1"), bodies(sqs.receiveMessages(A, "orders.fifo", 1, 30)));
        // a2 must wait for a1; the next consumer gets group B instead.
        assertEquals(List.of("b1"), bodies(sqs.receiveMessages(A, "orders.fifo", 10, 30)));
        assertTrue(sqs.receiveMessages(A, "orders.fifo", 10, 30).isEmpty());
    }

    @Test
    @DisplayName("FIFO: deleting the in-flight message releases the next one of its group")
    void fifoDeleteReleasesGroup() {
        sqs.createQueue(A, "orders.fifo", true, null, 3);
        sqs.sendMessage(A, "orders.fifo", "a1", "A", "1");
        sqs.sendMessage(A, "orders.fifo", "a2", "A", "2");

        QueueMessage first = sqs.receiveMessages(A, "orders.fifo", 1, 30).get(0);
        assertTrue(sqs.deleteMessage(A, "orders.fifo", first.getReceiptHandle()));
        assertEquals(List.of("a2"), bodies(sqs.receiveMessages(A, "orders.fifo", 1, 30)));
    }

    @Test
    @DisplayName("FIFO: a message whose visibility timeout ran out comes back before later messages")
    void fifoRedeliveryKeepsOrder() throws InterruptedException {
        sqs.createQueue(A, "orders.fifo", true, null, 5);
        for (int i = 1; i <= 3; i++) {
            sqs.sendMessage(A, "orders.fifo", "m" + i, "G", "d" + i);
        }
        assertEquals(List.of("m1"), bodies(sqs.receiveMessages(A, "orders.fifo", 1, 0)));
        expireInFlight();

        assertEquals(List.of("m1", "m2", "m3"), bodies(sqs.receiveMessages(A, "orders.fifo", 10, 30)));
    }

    @Test
    @DisplayName("FIFO: a duplicate send returns the first message's id and queues nothing")
    void fifoDuplicateReturnsOriginalId() {
        sqs.createQueue(A, "pay.fifo", true, null, 3);
        QueueMessage first = sqs.sendMessage(A, "pay.fifo", "x", "G", "same");
        QueueMessage again = sqs.sendMessage(A, "pay.fifo", "x", "G", "same");

        assertTrue(again.isDuplicate());
        assertEquals(first.getId(), again.getId());
        assertEquals(1, sqs.receiveMessages(A, "pay.fifo", 10, 30).size());
    }

    @Test
    @DisplayName("FIFO: without a deduplication id, identical bodies are deduplicated by content")
    void fifoContentBasedDeduplication() {
        sqs.createQueue(A, "pay.fifo", true, null, 3);
        sqs.sendMessage(A, "pay.fifo", "same body", "G", null);
        sqs.sendMessage(A, "pay.fifo", "same body", "G", null);
        sqs.sendMessage(A, "pay.fifo", "other body", "G", null);
        assertEquals(List.of("same body", "other body"), bodies(sqs.receiveMessages(A, "pay.fifo", 10, 30)));
    }

    @Test
    @DisplayName("FIFO: a send without a message group id is rejected")
    void fifoRequiresGroup() {
        sqs.createQueue(A, "pay.fifo", true, null, 3);
        assertThrows(IllegalArgumentException.class, () -> sqs.sendMessage(A, "pay.fifo", "x", null, "d"));
    }

    @Test
    @DisplayName("Concurrent FIFO duplicates: exactly one of many identical sends is queued")
    void fifoDeduplicationIsAtomic() throws InterruptedException {
        sqs.createQueue(A, "pay.fifo", true, null, 3);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Thread t = new Thread(() -> sqs.sendMessage(A, "pay.fifo", "x", "G", "one-id"));
            t.start();
            threads.add(t);
        }
        for (Thread t : threads) t.join();
        assertEquals(1, sqs.receiveMessages(A, "pay.fifo", 10, 30).size());
    }

    @Test
    @DisplayName("DLQ: after maxReceiveCount receives the message moves to the dead-letter queue")
    void deadLetterQueue() throws InterruptedException {
        sqs.createQueue(A, "jobs-dlq", false, null, 3);
        sqs.createQueue(A, "jobs", false, "jobs-dlq", 2);
        sqs.sendMessage(A, "jobs", "poison", null, null);

        for (int i = 0; i < 2; i++) {
            assertEquals(1, sqs.receiveMessages(A, "jobs", 1, 0).size());
            expireInFlight();
        }
        assertTrue(sqs.receiveMessages(A, "jobs", 1, 30).isEmpty());
        assertEquals(List.of("poison"), bodies(sqs.receiveMessages(A, "jobs-dlq", 1, 30)));
    }

    @Test
    @DisplayName("DLQ: must exist in the same account and be of the same kind")
    void deadLetterQueueValidation() {
        sqs.createQueue(B, "theirs", false, null, 3);
        sqs.createQueue(A, "std-dlq", false, null, 3);
        assertThrows(ResourceNotFoundException.class, () -> sqs.createQueue(A, "jobs", false, "theirs", 3));
        assertThrows(IllegalArgumentException.class, () -> sqs.createQueue(A, "jobs.fifo", true, "std-dlq", 3));
    }

    @Test
    @DisplayName("Ring buffer: a message whose visibility timeout ran out is delivered again")
    void ringBufferRedelivery() throws InterruptedException {
        sqs.createQueue(A, "fast", false, null, 5, true);
        sqs.sendMessage(A, "fast", "once", null, null);
        assertEquals(1, sqs.receiveMessages(A, "fast", 1, 0).size());
        expireInFlight();

        assertEquals(List.of("once"), bodies(sqs.receiveMessages(A, "fast", 1, 30)));
        Map<String, Object> attrs = sqs.getQueueAttributes(A, "fast");
        assertEquals(0, attrs.get("ApproximateNumberOfMessages"));
        assertEquals(1, attrs.get("ApproximateNumberOfMessagesNotVisible"));
    }

    @Test
    @DisplayName("Accounts: the same queue name in two accounts is two queues, invisible to each other")
    void queuesArePerAccount() {
        sqs.createQueue(A, "orders", false, null, 3);
        sqs.createQueue(B, "orders", false, null, 3);
        sqs.sendMessage(A, "orders", "for A", null, null);

        assertTrue(sqs.receiveMessages(B, "orders", 10, 30).isEmpty());
        assertEquals(List.of("for A"), bodies(sqs.receiveMessages(A, "orders", 10, 30)));
        assertEquals(1, sqs.listQueues(B).size());
        assertThrows(ResourceNotFoundException.class, () -> sqs.receiveMessages(B, "only-in-a", 1, 30));
        assertThrows(IllegalStateException.class, () -> sqs.createQueue(A, "orders", false, null, 3));
    }

    @Test
    @DisplayName("SNS: a topic cannot fan out into another account's queue, by name or by ARN")
    void snsCannotReachOtherAccounts() {
        sqs.createQueue(B, "victim", false, null, 3);
        sns.createTopic(A, "news");

        assertThrows(ResourceNotFoundException.class, () -> sns.subscribe(A, "news", "sqs", "victim"));
        assertThrows(AccessDeniedException.class,
                () -> sns.subscribe(A, "news", "sqs", "arn:aws:sqs:us-east-1:" + B + ":victim"));
        assertThrows(AccessDeniedException.class,
                () -> sns.publish(A, "arn:aws:sns:us-east-1:" + B + ":news", null, "hi"));
    }

    @Test
    @DisplayName("SNS: unsupported protocols are refused instead of pretending to deliver")
    void snsRefusesUnsupportedProtocols() {
        sns.createTopic(A, "news");
        assertThrows(IllegalArgumentException.class, () -> sns.subscribe(A, "news", "email", "someone@example.com"));
        assertThrows(IllegalArgumentException.class, () -> sns.subscribe(A, "news", "http", "https://example.com/hook"));
    }

    @Test
    @DisplayName("SNS to FIFO SQS: messages arrive in publish order")
    void snsToFifoKeepsOrder() {
        sqs.createQueue(A, "events.fifo", true, null, 3);
        sns.createTopic(A, "events");
        sns.subscribe(A, "events", "sqs", "arn:aws:sqs:us-east-1:" + A + ":events.fifo");
        for (int i = 1; i <= 3; i++) {
            assertEquals(1, sns.publish(A, "events", null, "e" + i).delivered());
        }
        assertEquals(List.of("e1", "e2", "e3"), bodies(sqs.receiveMessages(A, "events.fifo", 10, 30)));
    }
}
