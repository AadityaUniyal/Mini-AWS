package com.minicloud.api.compute.event;

import java.util.UUID;

/**
 * Published each time the health monitor measures a running instance's CPU use, so other
 * services (rightsizing, dashboards) can keep their own history without polling.
 *
 * @param cpuPercent CPU time used since the previous sample, as a percentage of one core
 */
public record InstanceCpuSampledEvent(UUID instanceId, String accountId, double cpuPercent) {
}
