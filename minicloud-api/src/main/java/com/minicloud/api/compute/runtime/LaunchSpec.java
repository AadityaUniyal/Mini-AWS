package com.minicloud.api.compute.runtime;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LaunchSpec {
    private UUID instanceId;
    private String instanceName;
    private String accountId;
    private UUID userId;
    private String instanceType;
    private int cpuCores;
    private int ramMb;
    private int diskGb;
    private String command;
    /** A stopped instance's container, to start again instead of creating a new one. */
    private String existingContainerId;
    /** A TCP port the instance listens on, to publish on the host; null for none. */
    private Integer port;
    private Map<String, String> environment;
}
