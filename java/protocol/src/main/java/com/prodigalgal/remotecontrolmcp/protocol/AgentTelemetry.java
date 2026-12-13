package com.prodigalgal.remotecontrolmcp.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/**
 * Lightweight, non-secret host resource watermark attached to Agent heartbeats
 * after {@link TransportNegotiation#HEADER_TELEMETRY} capability negotiation.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentTelemetry(
        @JsonProperty("cpu_percent") Double cpuPercent,
        @JsonProperty("memory_used_bytes") Long memoryUsedBytes,
        @JsonProperty("memory_total_bytes") Long memoryTotalBytes,
        @JsonProperty("disk_free_bytes") Long diskFreeBytes,
        @JsonProperty("disk_total_bytes") Long diskTotalBytes,
        @JsonProperty("sampled_at") Instant sampledAt) {

    public AgentTelemetry {
        if (cpuPercent != null && (Double.isNaN(cpuPercent) || Double.isInfinite(cpuPercent)
                || cpuPercent < 0.0 || cpuPercent > 100.0)) {
            throw new IllegalArgumentException("cpuPercent must be between 0 and 100");
        }
        if (memoryUsedBytes != null && memoryUsedBytes < 0) {
            throw new IllegalArgumentException("memoryUsedBytes must be non-negative");
        }
        if (memoryTotalBytes != null && memoryTotalBytes < 0) {
            throw new IllegalArgumentException("memoryTotalBytes must be non-negative");
        }
        if (memoryUsedBytes != null && memoryTotalBytes != null && memoryUsedBytes > memoryTotalBytes) {
            memoryUsedBytes = memoryTotalBytes;
        }
        if (diskFreeBytes != null && diskFreeBytes < 0) {
            throw new IllegalArgumentException("diskFreeBytes must be non-negative");
        }
        if (diskTotalBytes != null && diskTotalBytes < 0) {
            throw new IllegalArgumentException("diskTotalBytes must be non-negative");
        }
        if (diskFreeBytes != null && diskTotalBytes != null && diskFreeBytes > diskTotalBytes) {
            diskFreeBytes = diskTotalBytes;
        }
    }
}
