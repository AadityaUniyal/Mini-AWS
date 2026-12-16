package com.minicloud.api.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * An EC2 Auto Scaling group: what to launch, and how many. The scaling loop keeps
 * {@code desiredCapacity} healthy instances running, replaces instances whose process died, and
 * moves the desired capacity between min and max when the group's average CPU crosses the
 * thresholds.
 */
@Entity
@Table(name = "auto_scaling_groups")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AutoScalingGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "account_id", nullable = false)
    private String accountId;

    /** The user the group launches as: its IAM policies decide whether launches are allowed. */
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "group_name", nullable = false)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "instance_type", nullable = false)
    private InstanceType instanceType;

    @Column(name = "launch_command", columnDefinition = "TEXT")
    private String command;

    private UUID subnetId;
    private UUID securityGroupId;

    private int minSize;
    private int maxSize;
    private int desiredCapacity;

    /** Average CPU percentage above which the group grows by one; null disables scaling up. */
    @Column(name = "scale_up_cpu")
    private Double scaleUpCpu;

    /** Average CPU percentage below which the group shrinks by one; null disables scaling down. */
    @Column(name = "scale_down_cpu")
    private Double scaleDownCpu;

    @Builder.Default
    private LocalDateTime createdAt = LocalDateTime.now();

    @Version
    private Long version;
}
