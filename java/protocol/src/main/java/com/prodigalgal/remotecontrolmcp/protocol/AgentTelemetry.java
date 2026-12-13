package com.prodigalgal.remotecontrolmcp.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Set;

/**
 * Lightweight, non-secret host and Agent runtime telemetry attached to Agent
 * heartbeats after capability negotiation.
 *
 * <p>Baseline v1 fields ({@code cpu_percent} .. {@code sampled_at}) are
 * accepted by Center v0.1.59+. Extended v2 fields ({@code agent_rss_bytes} ..
 * {@code gc_time_ms}) are sent only after {@link TransportNegotiation#HEADER_TELEMETRY_V2}
 * negotiation and can be remotely disabled per-machine or fleet-wide.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentTelemetry(
        @JsonProperty("cpu_percent") Double cpuPercent,
        @JsonProperty("memory_used_bytes") Long memoryUsedBytes,
        @JsonProperty("memory_total_bytes") Long memoryTotalBytes,
        @JsonProperty("disk_free_bytes") Long diskFreeBytes,
        @JsonProperty("disk_total_bytes") Long diskTotalBytes,
        @JsonProperty("sampled_at") Instant sampledAt,
        @JsonProperty("agent_rss_bytes") Long agentRssBytes,
        @JsonProperty("agent_heap_used_bytes") Long agentHeapUsedBytes,
        @JsonProperty("agent_heap_committed_bytes") Long agentHeapCommittedBytes,
        @JsonProperty("agent_cpu_percent") Double agentCpuPercent,
        @JsonProperty("agent_uptime_seconds") Long agentUptimeSeconds,
        @JsonProperty("agent_threads") Integer agentThreads,
        @JsonProperty("host_load_1m") Double hostLoad1m,
        @JsonProperty("host_cpu_cores") Integer hostCpuCores,
        @JsonProperty("host_uptime_seconds") Long hostUptimeSeconds,
        @JsonProperty("active_tasks") Integer activeTasks,
        @JsonProperty("shell_sessions") Integer shellSessions,
        @JsonProperty("wake_transport") String wakeTransport,
        @JsonProperty("poll_rtt_ms") Integer pollRttMs,
        @JsonProperty("gc_count") Long gcCount,
        @JsonProperty("gc_time_ms") Long gcTimeMs) {

    private static final Set<String> VALID_WAKE_TRANSPORTS = Set.of("websocket", "long_poll");

    /** Backward-compatible v1 constructor (6 baseline fields). */
    public AgentTelemetry(Double cpuPercent, Long memoryUsedBytes, Long memoryTotalBytes,
                          Long diskFreeBytes, Long diskTotalBytes, Instant sampledAt) {
        this(cpuPercent, memoryUsedBytes, memoryTotalBytes, diskFreeBytes, diskTotalBytes, sampledAt,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    public AgentTelemetry {
        validatePercent("cpuPercent", cpuPercent);
        validateNonNegative("memoryUsedBytes", memoryUsedBytes);
        validateNonNegative("memoryTotalBytes", memoryTotalBytes);
        if (memoryUsedBytes != null && memoryTotalBytes != null && memoryUsedBytes > memoryTotalBytes) {
            memoryUsedBytes = memoryTotalBytes;
        }
        validateNonNegative("diskFreeBytes", diskFreeBytes);
        validateNonNegative("diskTotalBytes", diskTotalBytes);
        if (diskFreeBytes != null && diskTotalBytes != null && diskFreeBytes > diskTotalBytes) {
            diskFreeBytes = diskTotalBytes;
        }
        validateNonNegative("agentRssBytes", agentRssBytes);
        validateNonNegative("agentHeapUsedBytes", agentHeapUsedBytes);
        validateNonNegative("agentHeapCommittedBytes", agentHeapCommittedBytes);
        if (agentHeapUsedBytes != null && agentHeapCommittedBytes != null
                && agentHeapUsedBytes > agentHeapCommittedBytes) {
            agentHeapUsedBytes = agentHeapCommittedBytes;
        }
        validatePercent("agentCpuPercent", agentCpuPercent);
        validateNonNegative("agentUptimeSeconds", agentUptimeSeconds);
        validateNonNegative("agentThreads", agentThreads);
        if (hostLoad1m != null && (Double.isNaN(hostLoad1m) || Double.isInfinite(hostLoad1m) || hostLoad1m < 0.0)) {
            throw new IllegalArgumentException("hostLoad1m must be non-negative");
        }
        if (hostCpuCores != null && (hostCpuCores < 1 || hostCpuCores > 16384)) {
            throw new IllegalArgumentException("hostCpuCores must be between 1 and 16384");
        }
        validateNonNegative("hostUptimeSeconds", hostUptimeSeconds);
        validateNonNegative("activeTasks", activeTasks);
        validateNonNegative("shellSessions", shellSessions);
        if (wakeTransport != null) {
            wakeTransport = wakeTransport.trim().toLowerCase(java.util.Locale.ROOT);
            if (wakeTransport.isEmpty()) {
                wakeTransport = null;
            } else if (!VALID_WAKE_TRANSPORTS.contains(wakeTransport)) {
                throw new IllegalArgumentException("wakeTransport must be websocket or long_poll");
            }
        }
        if (pollRttMs != null && (pollRttMs < 0 || pollRttMs > 600_000)) {
            throw new IllegalArgumentException("pollRttMs must be between 0 and 600000");
        }
        validateNonNegative("gcCount", gcCount);
        validateNonNegative("gcTimeMs", gcTimeMs);
    }

    /** Project down to v1 6-field telemetry for older v0.1.59 Centers. */
    public AgentTelemetry v1Only() {
        if (agentRssBytes == null && agentHeapUsedBytes == null && agentHeapCommittedBytes == null
                && agentCpuPercent == null && agentUptimeSeconds == null && agentThreads == null
                && hostLoad1m == null && hostCpuCores == null && hostUptimeSeconds == null
                && activeTasks == null && shellSessions == null && wakeTransport == null
                && pollRttMs == null && gcCount == null && gcTimeMs == null) {
            return this;
        }
        return new AgentTelemetry(cpuPercent, memoryUsedBytes, memoryTotalBytes,
                diskFreeBytes, diskTotalBytes, sampledAt);
    }

    private static void validatePercent(String name, Double value) {
        if (value != null && (Double.isNaN(value) || Double.isInfinite(value) || value < 0.0 || value > 100.0)) {
            throw new IllegalArgumentException(name + " must be between 0 and 100");
        }
    }

    private static void validateNonNegative(String name, Long value) {
        if (value != null && value < 0) {
            throw new IllegalArgumentException(name + " must be non-negative");
        }
    }

    private static void validateNonNegative(String name, Integer value) {
        if (value != null && value < 0) {
            throw new IllegalArgumentException(name + " must be non-negative");
        }
    }
}
