package com.prodigalgal.remotecontrolmcp.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Non-secret runtime settings that Center may apply between Agent heartbeats.
 * A generation of zero means that no update has been issued yet.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AgentConfigUpdate(
        long generation,
        @JsonProperty("poll_interval_ms") long pollIntervalMs,
        @JsonProperty("max_concurrency") int maxConcurrency,
        @JsonProperty("telemetry_enabled") Boolean telemetryEnabled,
        @JsonProperty("telemetry_interval_seconds") Integer telemetryIntervalSeconds) {

    public static final int DEFAULT_TELEMETRY_INTERVAL_SECONDS = 30;
    public static final int MIN_TELEMETRY_INTERVAL_SECONDS = 15;
    public static final int MAX_TELEMETRY_INTERVAL_SECONDS = 300;

    /** Backward-compatible 3-argument constructor for v1 callers and tests. */
    public AgentConfigUpdate(long generation, long pollIntervalMs, int maxConcurrency) {
        this(generation, pollIntervalMs, maxConcurrency, null, null);
    }

    public AgentConfigUpdate {
        if (generation < 0) {
            throw new IllegalArgumentException("config generation must not be negative");
        }
        if (generation > 0) {
            if (pollIntervalMs < 250 || pollIntervalMs > 60000) {
                throw new IllegalArgumentException("poll interval must be between 250 and 60000 milliseconds");
            }
            if (maxConcurrency < 1 || maxConcurrency > 32) {
                throw new IllegalArgumentException("max concurrency must be between 1 and 32");
            }
        }
        if (telemetryIntervalSeconds != null
                && (telemetryIntervalSeconds < MIN_TELEMETRY_INTERVAL_SECONDS
                || telemetryIntervalSeconds > MAX_TELEMETRY_INTERVAL_SECONDS)) {
            throw new IllegalArgumentException("telemetry interval must be between "
                    + MIN_TELEMETRY_INTERVAL_SECONDS + " and " + MAX_TELEMETRY_INTERVAL_SECONDS + " seconds");
        }
    }

    public boolean effectiveTelemetryEnabled() {
        return telemetryEnabled == null || telemetryEnabled;
    }

    public int effectiveTelemetryIntervalSeconds() {
        return telemetryIntervalSeconds == null ? DEFAULT_TELEMETRY_INTERVAL_SECONDS : telemetryIntervalSeconds;
    }

    /** Strip v2 telemetry config fields for pre-v0.1.47 Agents whose strict JsonCodec rejects unknown fields. */
    public AgentConfigUpdate withoutTelemetryConfig() {
        return telemetryEnabled == null && telemetryIntervalSeconds == null
                ? this
                : new AgentConfigUpdate(generation, pollIntervalMs, maxConcurrency, null, null);
    }

    public static AgentConfigUpdate defaults() {
        return new AgentConfigUpdate(0, 0, 0);
    }
}
