package com.minicloud.api.monitoring;

import com.minicloud.api.dto.ApiResponse;
import com.minicloud.api.dto.MetricsResponse;
import java.util.Map;
import com.minicloud.api.monitoring.MetricsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Slf4j
@RestController
@RequestMapping("/api/v1/monitoring")
@RequiredArgsConstructor
@Tag(name = "CloudWatch Metrics", description = "System performance and logging")
public class MetricsController {

    private final MetricsService metricsService;
    private final io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @GetMapping("/metrics/current")
    @Operation(summary = "Get current live metrics (CPU, memory, requests)")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getCurrentMetrics() {
        MetricsResponse m = metricsService.getSystemMetrics();
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        // Every value is read from the running JVM or the OS; none is a placeholder.
        java.lang.management.MemoryUsage heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long heapLimit = heap.getMax() > 0 ? heap.getMax() : heap.getCommitted();
        long gcMillis = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(gc -> Math.max(0, gc.getCollectionTime())).sum();
        long requests = meterRegistry.find("http.server.requests").timers().stream()
                .mapToLong(io.micrometer.core.instrument.Timer::count).sum();

        data.put("cpuUsage",            m.getCpuLoad());
        data.put("heapUsedPercent",     heapLimit > 0 ? 100.0 * heap.getUsed() / heapLimit : 0);
        data.put("heapUsedMb",          heap.getUsed() / (1024 * 1024));
        data.put("heapMaxMb",           heapLimit / (1024 * 1024));
        data.put("systemMemoryUsedGb",  m.getUsedHeapMb() / 1024.0); // MetricsService reports host RAM in this field
        data.put("totalRequests",       requests);
        data.put("gcPauseMs",           gcMillis);                   // total time spent in GC since start
        data.put("activeThreads",       m.getActiveThreads());
        data.put("uptimeSeconds",       java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        data.put("hostUptimeSeconds",   (long) m.getUptimeSeconds());
        data.put("diskUsedGb",          m.getDiskUsedGb());
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    @GetMapping("/system")
    @Operation(summary = "Get system metrics")
    public ResponseEntity<ApiResponse<MetricsResponse>> getSystemMetrics() {
        return ResponseEntity.ok(ApiResponse.ok(metricsService.getSystemMetrics()));
    }

    @GetMapping("/metrics/cpu-history")
    @Operation(summary = "Get CPU load history")
    public ResponseEntity<ApiResponse<List<Double>>> getCpuHistory() {
        return ResponseEntity.ok(ApiResponse.ok(metricsService.getCpuHistory()));
    }

    @GetMapping("/metrics/ram-history")
    @Operation(summary = "Get RAM history")
    public ResponseEntity<ApiResponse<List<Double>>> getRamHistory() {
        return ResponseEntity.ok(ApiResponse.ok(metricsService.getRamHistory()));
    }

    @GetMapping("/logs")
    @Operation(summary = "Get recent logs")
    public ResponseEntity<ApiResponse<List<String>>> getLogs(@RequestParam(defaultValue = "50") int lines) {
        return ResponseEntity.ok(ApiResponse.ok(metricsService.getRecentLogs(lines)));
    }



    @PostMapping("/events")
    @Operation(summary = "Record a custom metric event (Internal usage)")
    public ResponseEntity<ApiResponse<String>> recordEvent(
            @RequestParam String service,
            @RequestParam String event) {
        metricsService.recordEvent(service, event);
        return ResponseEntity.ok(ApiResponse.ok("Event recorded"));
    }
}
