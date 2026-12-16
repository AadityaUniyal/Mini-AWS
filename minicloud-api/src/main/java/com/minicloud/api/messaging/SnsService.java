package com.minicloud.api.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.api.domain.FunctionRepository;
import com.minicloud.api.exception.ResourceNotFoundException;
import com.minicloud.api.lambda.LambdaExecutionService;
import com.minicloud.api.route.ProxyTargetPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * In-memory SNS. Topics are owned by an account and named per account.
 *
 * <p>Publishing fans the message out to every subscription, and each delivery really happens:
 * <ul>
 *   <li>{@code sqs}: the message is sent to that queue of the same account;</li>
 *   <li>{@code lambda}: that function of the same account is invoked with an SNS event;</li>
 *   <li>{@code http}: the SNS JSON envelope is POSTed to the URL. The host is checked by
 *       {@link ProxyTargetPolicy} and the connection goes to the checked address, so a subscription
 *       cannot reach the metadata service or loop back into this API.</li>
 * </ul>
 * The publish result counts deliveries that succeeded and those that failed; nothing is counted
 * as delivered without having been delivered. HTTPS endpoints are refused: TLS needs the host name,
 * and connecting by host name would undo the address check.
 */
@Slf4j
@Service
public class SnsService {

    private static final Pattern TOPIC_NAME = Pattern.compile("[A-Za-z0-9_-]{1,256}");
    private static final Set<String> PROTOCOLS = Set.of("sqs", "lambda", "http");

    private final SqsService sqsService;
    private final FunctionRepository functionRepository;
    private final LambdaExecutionService lambdaExecutionService;
    private final ProxyTargetPolicy targetPolicy;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** accountId + '/' + topic name. */
    private final Map<String, SnsTopic> topics = new ConcurrentHashMap<>();

    public SnsService(SqsService sqsService,
                      FunctionRepository functionRepository,
                      @Lazy LambdaExecutionService lambdaExecutionService,
                      ProxyTargetPolicy targetPolicy) {
        this.sqsService = sqsService;
        this.functionRepository = functionRepository;
        this.lambdaExecutionService = lambdaExecutionService;
        this.targetPolicy = targetPolicy;
    }

    public record PublishResult(String messageId, int delivered, int failed) {
    }

    private static String key(String accountId, String name) {
        return accountId + "/" + name;
    }

    public SnsTopic createTopic(String accountId, String name) {
        if (name == null || !TOPIC_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Topic name must be 1-256 letters, digits, '-' or '_'");
        }
        SnsTopic topic = SnsTopic.builder()
                .accountId(accountId)
                .name(name)
                .arn("arn:aws:sns:us-east-1:" + accountId + ":" + name)
                .build();
        if (topics.putIfAbsent(key(accountId, name), topic) != null) {
            throw new IllegalStateException("Topic already exists: " + name);
        }
        log.info("Created SNS topic {} for account {}", name, accountId);
        return topic;
    }

    /** Finds a topic of the caller's account by name or ARN; an ARN of another account is refused. */
    public SnsTopic requireTopic(String accountId, String nameOrArn) {
        String name = nameInAccount(accountId, nameOrArn, "arn:aws:sns:");
        SnsTopic topic = topics.get(key(accountId, name));
        if (topic == null) {
            throw new ResourceNotFoundException("Topic does not exist: " + nameOrArn);
        }
        return topic;
    }

    public List<SnsTopic> listTopics(String accountId) {
        return topics.values().stream()
                .filter(t -> t.getAccountId().equals(accountId))
                .sorted(Comparator.comparing(SnsTopic::getName))
                .toList();
    }

    public boolean deleteTopic(String accountId, String nameOrArn) {
        SnsTopic topic = requireTopic(accountId, nameOrArn);
        return topics.remove(key(accountId, topic.getName())) != null;
    }

    public SnsSubscription subscribe(String accountId, String topicNameOrArn, String protocol, String endpoint) {
        SnsTopic topic = requireTopic(accountId, topicNameOrArn);
        String proto = protocol == null ? "" : protocol.trim().toLowerCase(Locale.ROOT);
        if (!PROTOCOLS.contains(proto)) {
            throw new IllegalArgumentException("Unsupported protocol '" + protocol + "'; use sqs, lambda or http");
        }
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("An endpoint is required");
        }
        String normalised = switch (proto) {
            case "sqs" -> sqsService.requireQueue(accountId, nameInAccount(accountId, endpoint, "arn:aws:sqs:")).getName();
            case "lambda" -> {
                String fn = nameInAccount(accountId, endpoint, "arn:aws:lambda:");
                if (fn.startsWith("function:")) fn = fn.substring("function:".length());
                if (functionRepository.findByAccountIdAndName(accountId, fn).isEmpty()) {
                    throw new ResourceNotFoundException("Function not found: " + fn);
                }
                yield fn;
            }
            default -> {
                httpTarget(endpoint); // validates now; checked again on every delivery
                yield endpoint.trim();
            }
        };

        SnsSubscription subscription = SnsSubscription.builder()
                .subscriptionArn(topic.getArn() + ":" + UUID.randomUUID())
                .topicArn(topic.getArn())
                .protocol(proto)
                .endpoint(normalised)
                .build();
        topic.getSubscriptions().add(subscription);
        log.info("Subscribed {} ({}) to topic {} of account {}", normalised, proto, topic.getName(), accountId);
        return subscription;
    }

    public boolean unsubscribe(String accountId, String topicNameOrArn, String subscriptionArn) {
        SnsTopic topic = requireTopic(accountId, topicNameOrArn);
        return topic.getSubscriptions().removeIf(s -> s.getSubscriptionArn().equals(subscriptionArn));
    }

    /** Fans the message out to every subscription of the topic. */
    public PublishResult publish(String accountId, String topicNameOrArn, String subject, String message) {
        SnsTopic topic = requireTopic(accountId, topicNameOrArn);
        if (message == null || message.isEmpty()) {
            throw new IllegalArgumentException("Message must not be empty");
        }
        String messageId = UUID.randomUUID().toString();
        int delivered = 0;
        int failed = 0;
        for (SnsSubscription sub : topic.getSubscriptions()) {
            try {
                if (deliver(accountId, topic, sub, messageId, subject, message)) {
                    delivered++;
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
                log.warn("SNS delivery to {} ({}) failed: {}", sub.getEndpoint(), sub.getProtocol(), e.getMessage());
            }
        }
        log.info("Published {} to topic {}: {} delivered, {} failed", messageId, topic.getName(), delivered, failed);
        return new PublishResult(messageId, delivered, failed);
    }

    private boolean deliver(String accountId, SnsTopic topic, SnsSubscription sub,
                            String messageId, String subject, String message) throws Exception {
        switch (sub.getProtocol()) {
            case "sqs" -> {
                SqsQueue queue = sqsService.requireQueue(accountId, sub.getEndpoint());
                // A FIFO queue needs a group; one group per topic keeps the topic's order.
                String group = queue.isFifo() ? topic.getName() : null;
                String dedup = queue.isFifo() ? messageId : null;
                sqsService.sendMessage(accountId, queue.getName(), message, group, dedup);
                return true;
            }
            case "lambda" -> {
                String event = objectMapper.writeValueAsString(Map.of("Records", List.of(Map.of(
                        "EventSource", "aws:sns",
                        "EventSubscriptionArn", sub.getSubscriptionArn(),
                        "Sns", envelope(topic, messageId, subject, message)))));
                return lambdaExecutionService.invoke(accountId, sub.getEndpoint(), event, null).success();
            }
            case "http" -> {
                HttpTarget target = httpTarget(sub.getEndpoint());
                HttpRequest request = HttpRequest.newBuilder(target.uri())
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "text/plain; charset=UTF-8")
                        .header("x-amz-sns-message-type", "Notification")
                        .header("x-amz-sns-message-id", messageId)
                        .header("x-amz-sns-topic-arn", topic.getArn())
                        .POST(HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(envelope(topic, messageId, subject, message))))
                        .build();
                int status = httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                return status >= 200 && status < 300;
            }
            default -> {
                return false;
            }
        }
    }

    private static Map<String, Object> envelope(SnsTopic topic, String messageId, String subject, String message) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("Type", "Notification");
        env.put("MessageId", messageId);
        env.put("TopicArn", topic.getArn());
        if (subject != null) env.put("Subject", subject);
        env.put("Message", message);
        env.put("Timestamp", Instant.now().toString());
        return env;
    }

    private record HttpTarget(URI uri) {
    }

    /** Parses an http URL, checks its host, and returns the URL rewritten to the checked address. */
    private HttpTarget httpTarget(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Not a valid URL: " + endpoint);
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new IllegalArgumentException("HTTP endpoints must be http://host[:port]/path URLs");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Credentials in the endpoint URL are not allowed");
        }
        int port = uri.getPort() == -1 ? 80 : uri.getPort();
        InetAddress address = targetPolicy.resolveAllowedTarget(uri.getHost(), port);
        String host = address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        return new HttpTarget(URI.create("http://" + host + ":" + port + path + query));
    }

    /**
     * Returns the resource name from a bare name or an ARN with the given prefix. An ARN must name
     * the caller's own account: subscribing a queue or publishing to a topic of another account is
     * a cross-account access, which MiniCloud does not support.
     */
    private static String nameInAccount(String accountId, String nameOrArn, String arnPrefix) {
        if (nameOrArn == null || nameOrArn.isBlank()) {
            throw new IllegalArgumentException("A name or ARN is required");
        }
        String value = nameOrArn.trim();
        if (!value.startsWith("arn:")) {
            return value;
        }
        String[] parts = value.split(":", 6); // arn, aws, service, region, account, resource
        if (!value.startsWith(arnPrefix) || parts.length < 6) {
            throw new IllegalArgumentException("Not a valid ARN here: " + value);
        }
        if (!parts[4].equals(accountId)) {
            throw new AccessDeniedException("Access denied: " + value + " belongs to another account");
        }
        return parts[5];
    }
}
