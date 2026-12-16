package com.minicloud.api.messaging;

import com.minicloud.api.iam.IamAuthorizer;
import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** SQS and SNS for the caller's account: every queue and topic name is looked up in that account. */
@RestController
@RequestMapping("/api/v1/messaging")
@RequiredArgsConstructor
@Tag(name = "Messaging (SQS & SNS)", description = "Distributed queue and pub/sub notification services")
@SecurityRequirement(name = "BearerAuth")
public class MessagingController {

    private final IamAuthorizer iam;

    private final SqsService sqsService;
    private final SnsService snsService;

    private static String account() {
        return SecurityUtils.getAuthenticatedAccountId();
    }

    // --- SQS Endpoints ---

    @PostMapping("/sqs/queues")
    @Operation(summary = "Create an SQS Queue")
    public ResponseEntity<ApiResponse<SqsQueue>> createQueue(
            @RequestParam String queueName,
            @RequestParam(required = false, defaultValue = "false") boolean fifo,
            @RequestParam(required = false) String deadLetterQueueName,
            @RequestParam(required = false, defaultValue = "3") int maxReceiveCount) {
        iam.require("sqs:CreateQueue", IamAuthorizer.sqsQueue(account(), queueName));

        SqsQueue queue = sqsService.createQueue(account(), queueName, fifo, deadLetterQueueName, maxReceiveCount);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok("Queue created", queue));
    }

    @GetMapping("/sqs/queues")
    @Operation(summary = "List the account's SQS Queues")
    public ResponseEntity<ApiResponse<List<SqsQueue>>> listQueues() {
        iam.require("sqs:ListQueues", "*");
        return ResponseEntity.ok(ApiResponse.ok(sqsService.listQueues(account())));
    }

    @DeleteMapping("/sqs/queues/{queueName}")
    @Operation(summary = "Delete an SQS Queue")
    public ResponseEntity<ApiResponse<String>> deleteQueue(@PathVariable String queueName) {
        iam.require("sqs:DeleteQueue", IamAuthorizer.sqsQueue(account(), queueName));
        sqsService.requireQueue(account(), queueName);
        sqsService.deleteQueue(account(), queueName);
        return ResponseEntity.ok(ApiResponse.ok("Queue deleted", queueName));
    }

    @GetMapping("/sqs/queues/{queueName}/attributes")
    @Operation(summary = "Get SQS Queue attributes and message counts")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getQueueAttributes(@PathVariable String queueName) {
        iam.require("sqs:GetQueueAttributes", IamAuthorizer.sqsQueue(account(), queueName));
        return ResponseEntity.ok(ApiResponse.ok(sqsService.getQueueAttributes(account(), queueName)));
    }

    @PostMapping("/sqs/queues/{queueName}/messages")
    @Operation(summary = "Send a message to an SQS Queue")
    public ResponseEntity<ApiResponse<QueueMessage>> sendMessage(
            @PathVariable String queueName,
            @RequestParam String body,
            @RequestParam(required = false) String messageGroupId,
            @RequestParam(required = false) String deduplicationId) {
        iam.require("sqs:SendMessage", IamAuthorizer.sqsQueue(account(), queueName));

        QueueMessage message = sqsService.sendMessage(account(), queueName, body, messageGroupId, deduplicationId);
        return ResponseEntity.ok(ApiResponse.ok(message.isDuplicate() ? "Duplicate ignored" : "Message enqueued", message));
    }

    @GetMapping("/sqs/queues/{queueName}/messages")
    @Operation(summary = "Receive messages from an SQS Queue")
    public ResponseEntity<ApiResponse<List<QueueMessage>>> receiveMessages(
            @PathVariable String queueName,
            @RequestParam(required = false, defaultValue = "1") int maxMessages,
            @RequestParam(required = false, defaultValue = "30") int visibilityTimeoutSeconds) {
        iam.require("sqs:ReceiveMessage", IamAuthorizer.sqsQueue(account(), queueName));

        List<QueueMessage> messages = sqsService.receiveMessages(account(), queueName, maxMessages, visibilityTimeoutSeconds);
        return ResponseEntity.ok(ApiResponse.ok(messages));
    }

    @DeleteMapping("/sqs/queues/{queueName}/messages")
    @Operation(summary = "Delete an SQS message after processing using receipt handle")
    public ResponseEntity<ApiResponse<String>> deleteMessage(
            @PathVariable String queueName,
            @RequestParam String receiptHandle) {
        iam.require("sqs:DeleteMessage", IamAuthorizer.sqsQueue(account(), queueName));

        boolean deleted = sqsService.deleteMessage(account(), queueName, receiptHandle);
        if (deleted) {
            return ResponseEntity.ok(ApiResponse.ok("Message deleted"));
        }
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Receipt handle not found or expired"));
    }

    @PostMapping("/sqs/queues/{queueName}/purge")
    @Operation(summary = "Purge all messages in an SQS Queue")
    public ResponseEntity<ApiResponse<String>> purgeQueue(@PathVariable String queueName) {
        iam.require("sqs:PurgeQueue", IamAuthorizer.sqsQueue(account(), queueName));
        sqsService.purgeQueue(account(), queueName);
        return ResponseEntity.ok(ApiResponse.ok("Queue purged"));
    }

    // --- SNS Endpoints ---

    @PostMapping("/sns/topics")
    @Operation(summary = "Create an SNS Topic")
    public ResponseEntity<ApiResponse<SnsTopic>> createTopic(@RequestParam String topicName) {
        iam.require("sns:CreateTopic", IamAuthorizer.snsTopic(account(), topicName));
        SnsTopic topic = snsService.createTopic(account(), topicName);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok("Topic created", topic));
    }

    @GetMapping("/sns/topics")
    @Operation(summary = "List the account's SNS Topics")
    public ResponseEntity<ApiResponse<List<SnsTopic>>> listTopics() {
        iam.require("sns:ListTopics", "*");
        return ResponseEntity.ok(ApiResponse.ok(snsService.listTopics(account())));
    }

    @DeleteMapping("/sns/topics/{topicName}")
    @Operation(summary = "Delete an SNS Topic")
    public ResponseEntity<ApiResponse<String>> deleteTopic(@PathVariable String topicName) {
        iam.require("sns:DeleteTopic", IamAuthorizer.snsTopic(account(), topicName));
        snsService.deleteTopic(account(), topicName);
        return ResponseEntity.ok(ApiResponse.ok("Topic deleted", topicName));
    }

    @PostMapping("/sns/topics/{topicName}/subscribe")
    @Operation(summary = "Subscribe an SQS queue, a Lambda function or an http:// URL to an SNS Topic")
    public ResponseEntity<ApiResponse<SnsSubscription>> subscribeTopic(
            @PathVariable String topicName,
            @RequestParam String protocol,
            @RequestParam String endpoint) {
        iam.require("sns:Subscribe", IamAuthorizer.snsTopic(account(), topicName));

        SnsSubscription subscription = snsService.subscribe(account(), topicName, protocol, endpoint);
        return ResponseEntity.ok(ApiResponse.ok("Subscribed", subscription));
    }

    @DeleteMapping("/sns/topics/{topicName}/subscriptions")
    @Operation(summary = "Remove a subscription from an SNS Topic")
    public ResponseEntity<ApiResponse<String>> unsubscribe(
            @PathVariable String topicName,
            @RequestParam String subscriptionArn) {
        iam.require("sns:Unsubscribe", IamAuthorizer.snsTopic(account(), topicName));
        if (!snsService.unsubscribe(account(), topicName, subscriptionArn)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Subscription not found"));
        }
        return ResponseEntity.ok(ApiResponse.ok("Unsubscribed", subscriptionArn));
    }

    @PostMapping("/sns/topics/{topicName}/publish")
    @Operation(summary = "Publish a message to an SNS Topic (Fan-out)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> publish(
            @PathVariable String topicName,
            @RequestParam String message,
            @RequestParam(required = false, defaultValue = "Notification") String subject) {
        iam.require("sns:Publish", IamAuthorizer.snsTopic(account(), topicName));

        SnsService.PublishResult result = snsService.publish(account(), topicName, subject, message);
        return ResponseEntity.ok(ApiResponse.ok("Published", Map.of(
                "messageId", result.messageId(),
                "deliveredSubscribers", result.delivered(),
                "failedSubscribers", result.failed())));
    }
}
