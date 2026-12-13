package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;

/** Admin-writable subset of an Agent runtime config; generation is Center-owned. */
public record AgentConfigUpdateRequest(
        @JsonProperty("poll_interval_ms") Long pollIntervalMs,
        @JsonProperty("max_concurrency") Integer maxConcurrency,
        /** Optional optimistic-concurrency guard from the last GET. */
        @JsonProperty("expected_generation") Long expectedGeneration,
        /** Optional per-machine telemetry toggle (null preserves existing/default). */
        @JsonProperty("telemetry_enabled") Boolean telemetryEnabled,
        /** Optional per-machine telemetry sample interval in seconds (15..300). */
        @JsonProperty("telemetry_interval_seconds") Integer telemetryIntervalSeconds) {

    /** Construction overload when no generation guard or telemetry override is supplied. */
    public AgentConfigUpdateRequest(Long pollIntervalMs, Integer maxConcurrency) {
        this(pollIntervalMs, maxConcurrency, null, null, null);
    }

    /** Construction overload with optimistic generation guard only. */
    public AgentConfigUpdateRequest(Long pollIntervalMs, Integer maxConcurrency, Long expectedGeneration) {
        this(pollIntervalMs, maxConcurrency, expectedGeneration, null, null);
    }

    public AgentConfigUpdateRequest {
        if (expectedGeneration != null && expectedGeneration < 0) {
            throw new IllegalArgumentException("expected_generation must not be negative");
        }
        if (telemetryIntervalSeconds != null
                && (telemetryIntervalSeconds < AgentConfigUpdate.MIN_TELEMETRY_INTERVAL_SECONDS
                || telemetryIntervalSeconds > AgentConfigUpdate.MAX_TELEMETRY_INTERVAL_SECONDS)) {
            throw new IllegalArgumentException("telemetry_interval_seconds must be between "
                    + AgentConfigUpdate.MIN_TELEMETRY_INTERVAL_SECONDS + " and "
                    + AgentConfigUpdate.MAX_TELEMETRY_INTERVAL_SECONDS);
        }
    }
}
