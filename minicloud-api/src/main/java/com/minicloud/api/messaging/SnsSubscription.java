package com.minicloud.api.messaging;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SnsSubscription {
    /** The topic ARN followed by a random id, as in AWS. */
    private String subscriptionArn;

    private String topicArn;
    private String protocol; // sqs, lambda or http
    private String endpoint;

    @Builder.Default
    private Instant createdAt = Instant.now();
}
