package com.minicloud.api.messaging;

import com.minicloud.api.exception.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * In-memory SQS. Queues are owned by an account and named per account.
 *
 * <p>Standard queues are at-least-once with best-effort order. FIFO queues follow the AWS rules
 * that matter to a consumer:
 * <ul>
 *   <li>a message group id is required, and messages of one group are delivered in send order;</li>
 *   <li>while any message of a group is in flight, no other message of that group is handed out,
 *       so a slow consumer cannot be overtaken by another one;</li>
 *   <li>a second send with the same deduplication id inside 5 minutes is accepted but not queued,
 *       and returns the first message's id. Without an explicit id the SHA-256 of the body is used
 *       (content-based deduplication).</li>
 * </ul>
 * A message whose visibility timeout runs out goes back to the queue it came from (to its place in
 * the order, for FIFO), or to the dead-letter queue once it has been received maxReceiveCount times.
 */
@Slf4j
@Service
public class SqsService {

    static final Duration DEDUPLICATION_WINDOW = Duration.ofMinutes(5);
    private static final int MAX_VISIBILITY_TIMEOUT_SECONDS = 43_200;
    private static final Pattern QUEUE_NAME = Pattern.compile("[A-Za-z0-9_-]{1,75}(\\.fifo)?");

    /** accountId + '/' + queue name. */
    private final Map<String, SqsQueue> queues = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    private static String key(String accountId, String name) {
        return accountId + "/" + name;
    }

    public SqsQueue createQueue(String accountId, String name, boolean fifo, String deadLetterQueueName, int maxReceiveCount) {
        return createQueue(accountId, name, fifo, deadLetterQueueName, maxReceiveCount, false);
    }

    public SqsQueue createQueue(String accountId, String name, boolean fifo, String deadLetterQueueName,
                                int maxReceiveCount, boolean useRingBuffer) {
        requireAccount(accountId);
        if (name == null || !QUEUE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Queue name must be 1-75 letters, digits, '-' or '_' (plus '.fifo' for FIFO queues)");
        }
        if (!fifo && name.endsWith(".fifo")) {
            throw new IllegalArgumentException("Only FIFO queues can have a name ending in .fifo");
        }
        if (fifo && useRingBuffer) {
            throw new IllegalArgumentException("The ring buffer is for standard queues; FIFO queues need ordered delivery");
        }
        String finalName = fifo && !name.endsWith(".fifo") ? name + ".fifo" : name;

        if (deadLetterQueueName != null && !deadLetterQueueName.isBlank()) {
            if (deadLetterQueueName.equals(finalName)) {
                throw new IllegalArgumentException("A queue cannot be its own dead-letter queue");
            }
            SqsQueue dlq = requireQueue(accountId, deadLetterQueueName);
            if (dlq.isFifo() != fifo) {
                throw new IllegalArgumentException("The dead-letter queue of a " + (fifo ? "FIFO" : "standard")
                        + " queue must also be " + (fifo ? "FIFO" : "standard"));
            }
        } else {
            deadLetterQueueName = null;
        }

        SqsQueue queue = SqsQueue.builder()
                .accountId(accountId)
                .name(finalName)
                .arn("arn:aws:sqs:us-east-1:" + accountId + ":" + finalName)
                .fifo(fifo)
                .deadLetterQueueName(deadLetterQueueName)
                .maxReceiveCount(maxReceiveCount > 0 ? maxReceiveCount : 3)
                .useRingBuffer(useRingBuffer)
                .build();

        if (queues.putIfAbsent(key(accountId, finalName), queue) != null) {
            throw new IllegalStateException("Queue already exists: " + finalName);
        }
        log.info("Created SQS queue {} for account {} (FIFO: {}, ring buffer: {})", finalName, accountId, fifo, useRingBuffer);
        return queue;
    }

    public Optional<SqsQueue> getQueue(String accountId, String name) {
        return Optional.ofNullable(queues.get(key(accountId, name)));
    }

    public SqsQueue requireQueue(String accountId, String name) {
        return getQueue(accountId, name).orElseThrow(() -> new ResourceNotFoundException("Queue does not exist: " + name));
    }

    public List<SqsQueue> listQueues(String accountId) {
        return queues.values().stream()
                .filter(q -> q.getAccountId().equals(accountId))
                .sorted(Comparator.comparing(SqsQueue::getName))
                .toList();
    }

    public boolean deleteQueue(String accountId, String name) {
        return queues.remove(key(accountId, name)) != null;
    }

    public QueueMessage sendMessage(String accountId, String queueName, String body, String messageGroupId, String deduplicationId) {
        SqsQueue queue = requireQueue(accountId, queueName);
        if (body == null || body.isEmpty()) {
            throw new IllegalArgumentException("Message body must not be empty");
        }

        if (!queue.isFifo()) {
            QueueMessage message = newMessage(body, messageGroupId, deduplicationId);
            if (queue.isUseRingBuffer()) {
                if (!queue.getRingBuffer().offer(message)) {
                    throw new IllegalStateException("SQS ring buffer queue is at maximum capacity: " + queueName);
                }
            } else {
                queue.getReadyMessages().addLast(message);
            }
            return message;
        }

        if (messageGroupId == null || messageGroupId.isBlank()) {
            throw new IllegalArgumentException("messageGroupId is required for FIFO queue " + queueName);
        }
        String dedupId = deduplicationId != null && !deduplicationId.isBlank() ? deduplicationId : sha256(body);

        // The lock makes "check the dedup window, then enqueue" one step, and keeps the deque in sequence order.
        synchronized (queue) {
            Instant now = Instant.now();
            SqsQueue.DedupRecord seen = queue.getDeduplicationCache().get(dedupId);
            if (seen != null && seen.expiresAt().isAfter(now)) {
                log.debug("Duplicate message ignored for FIFO queue {}: {}", queueName, dedupId);
                return QueueMessage.builder()
                        .id(seen.messageId())
                        .body(body)
                        .messageGroupId(messageGroupId)
                        .deduplicationId(dedupId)
                        .duplicate(true)
                        .build();
            }
            QueueMessage message = newMessage(body, messageGroupId, dedupId);
            queue.getDeduplicationCache().put(dedupId, new SqsQueue.DedupRecord(message.getId(), now.plus(DEDUPLICATION_WINDOW)));
            queue.getReadyMessages().addLast(message);
            return message;
        }
    }

    private QueueMessage newMessage(String body, String messageGroupId, String deduplicationId) {
        return QueueMessage.builder()
                .body(body)
                .messageGroupId(messageGroupId)
                .deduplicationId(deduplicationId)
                .sequenceNumber(sequence.incrementAndGet())
                .build();
    }

    public List<QueueMessage> receiveMessages(String accountId, String queueName, int maxMessages, int visibilityTimeoutSeconds) {
        SqsQueue queue = requireQueue(accountId, queueName);
        if (visibilityTimeoutSeconds > MAX_VISIBILITY_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("Visibility timeout cannot exceed " + MAX_VISIBILITY_TIMEOUT_SECONDS + " seconds");
        }
        int limit = Math.min(Math.max(1, maxMessages), 10);
        int timeout = visibilityTimeoutSeconds >= 0 ? visibilityTimeoutSeconds : queue.getVisibilityTimeoutSeconds();

        if (queue.isFifo()) {
            return takeFifo(queue, limit, timeout);
        }
        List<QueueMessage> taken = takeStandard(queue, limit);
        markInFlight(queue, taken, timeout);
        return taken;
    }

    private static void markInFlight(SqsQueue queue, List<QueueMessage> messages, int timeoutSeconds) {
        Instant visibleAfter = Instant.now().plusSeconds(timeoutSeconds);
        for (QueueMessage msg : messages) {
            msg.setReceiveCount(msg.getReceiveCount() + 1);
            msg.setReceiptHandle(UUID.randomUUID().toString());
            msg.setVisibleAfter(visibleAfter);
            queue.getInFlightMessages().put(msg.getReceiptHandle(), msg);
        }
    }

    private List<QueueMessage> takeStandard(SqsQueue queue, int limit) {
        List<QueueMessage> result = new ArrayList<>();
        while (result.size() < limit) {
            // Redelivered messages wait in readyMessages even on a ring-buffer queue.
            QueueMessage msg = queue.getReadyMessages().pollFirst();
            if (msg == null && queue.isUseRingBuffer()) {
                msg = queue.getRingBuffer().poll();
            }
            if (msg == null) break;
            result.add(msg);
        }
        return result;
    }

    private List<QueueMessage> takeFifo(SqsQueue queue, int limit, int timeoutSeconds) {
        synchronized (queue) {
            Set<String> busyGroups = new HashSet<>();
            for (QueueMessage inFlight : queue.getInFlightMessages().values()) {
                busyGroups.add(inFlight.getMessageGroupId());
            }
            List<QueueMessage> result = new ArrayList<>();
            Iterator<QueueMessage> it = queue.getReadyMessages().iterator();
            while (it.hasNext() && result.size() < limit) {
                QueueMessage msg = it.next();
                if (busyGroups.contains(msg.getMessageGroupId())) {
                    continue; // an earlier message of this group is still being processed
                }
                it.remove();
                result.add(msg);
            }
            // In flight before the lock is released, so the next receiver sees these groups as busy.
            markInFlight(queue, result, timeoutSeconds);
            return result;
        }
    }

    public boolean deleteMessage(String accountId, String queueName, String receiptHandle) {
        SqsQueue queue = requireQueue(accountId, queueName);
        return queue.getInFlightMessages().remove(receiptHandle) != null;
    }

    public void purgeQueue(String accountId, String queueName) {
        SqsQueue queue = requireQueue(accountId, queueName);
        synchronized (queue) {
            queue.getReadyMessages().clear();
            queue.getInFlightMessages().clear();
            queue.getDeduplicationCache().clear();
            queue.getRingBuffer().clear();
        }
        log.info("Purged SQS queue {} of account {}", queueName, accountId);
    }

    public Map<String, Object> getQueueAttributes(String accountId, String queueName) {
        SqsQueue queue = requireQueue(accountId, queueName);
        int visible = queue.getReadyMessages().size() + (queue.isUseRingBuffer() ? queue.getRingBuffer().size() : 0);

        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("QueueArn", queue.getArn());
        attrs.put("ApproximateNumberOfMessages", visible);
        attrs.put("ApproximateNumberOfMessagesNotVisible", queue.getInFlightMessages().size());
        attrs.put("VisibilityTimeout", queue.getVisibilityTimeoutSeconds());
        attrs.put("FifoQueue", queue.isFifo());
        if (queue.getDeadLetterQueueName() != null) {
            attrs.put("RedrivePolicy", "{\"maxReceiveCount\":" + queue.getMaxReceiveCount()
                    + ",\"deadLetterTargetArn\":\"arn:aws:sqs:us-east-1:" + accountId + ":" + queue.getDeadLetterQueueName() + "\"}");
        }
        return attrs;
    }

    /**
     * Returns messages whose visibility timeout ran out to their queue, or moves them to the
     * dead-letter queue once they have been received maxReceiveCount times.
     */
    @Scheduled(fixedRate = 1000)
    public void processVisibilityTimeouts() {
        Instant now = Instant.now();
        for (SqsQueue queue : queues.values()) {
            List<QueueMessage> expired = new ArrayList<>();
            synchronized (queue) {
                Iterator<Map.Entry<String, QueueMessage>> it = queue.getInFlightMessages().entrySet().iterator();
                while (it.hasNext()) {
                    QueueMessage msg = it.next().getValue();
                    if (msg.getVisibleAfter().isBefore(now)) {
                        it.remove();
                        msg.setReceiptHandle(null);
                        expired.add(msg);
                    }
                }
            }
            if (expired.isEmpty()) continue;

            SqsQueue dlq = queue.getDeadLetterQueueName() == null ? null
                    : queues.get(key(queue.getAccountId(), queue.getDeadLetterQueueName()));
            List<QueueMessage> back = new ArrayList<>();
            List<QueueMessage> dead = new ArrayList<>();
            for (QueueMessage msg : expired) {
                (dlq != null && msg.getReceiveCount() >= queue.getMaxReceiveCount() ? dead : back).add(msg);
            }
            if (!dead.isEmpty()) {
                dead.forEach(m -> m.setReceiveCount(0));
                requeue(dlq, dead);
                log.warn("{} message(s) exceeded {} receives on queue {}; moved to dead-letter queue {}",
                        dead.size(), queue.getMaxReceiveCount(), queue.getName(), dlq.getName());
            }
            if (!back.isEmpty()) {
                requeue(queue, back);
            }
        }
    }

    /** Puts messages back into a queue: in sequence order for FIFO, at the tail otherwise. */
    private static void requeue(SqsQueue queue, List<QueueMessage> messages) {
        if (!queue.isFifo()) {
            messages.forEach(queue.getReadyMessages()::addLast);
            return;
        }
        synchronized (queue) {
            List<QueueMessage> all = new ArrayList<>(queue.getReadyMessages());
            all.addAll(messages);
            all.sort(Comparator.comparingLong(QueueMessage::getSequenceNumber));
            queue.getReadyMessages().clear();
            queue.getReadyMessages().addAll(all);
        }
    }

    /** Drops expired FIFO deduplication records so the cache does not grow forever. */
    @Scheduled(fixedRate = 60_000)
    public void expireDeduplicationRecords() {
        Instant now = Instant.now();
        for (SqsQueue queue : queues.values()) {
            queue.getDeduplicationCache().values().removeIf(r -> r.expiresAt().isBefore(now));
        }
    }

    private static void requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("An account is required");
        }
    }

    private static String sha256(String body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
