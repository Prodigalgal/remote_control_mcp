package com.prodigalgal.remotecontrolmcp.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record PollRequest(
        @JsonProperty("running_task_ids") List<String> runningTaskIds,
        @JsonProperty("available_slots") Integer availableSlots,
        @JsonProperty("available_capabilities") List<String> availableCapabilities,
        AgentMetadata metadata,
        @JsonProperty("config_generation") Long configGeneration,
        @JsonProperty("telemetry") AgentTelemetry telemetry) {

    /** Local construction overload for a heartbeat without metadata. */
    public PollRequest(List<String> runningTaskIds, Integer availableSlots, List<String> availableCapabilities) {
        this(runningTaskIds, availableSlots, availableCapabilities, AgentMetadata.empty(), 0L, null);
    }

    /** Local construction overload with explicit heartbeat metadata. */
    public PollRequest(List<String> runningTaskIds, Integer availableSlots, List<String> availableCapabilities,
                       AgentMetadata metadata) {
        this(runningTaskIds, availableSlots, availableCapabilities, metadata, 0L, null);
    }

    /** Baseline heartbeat constructor without optional negotiated telemetry. */
    public PollRequest(List<String> runningTaskIds, Integer availableSlots, List<String> availableCapabilities,
                       AgentMetadata metadata, Long configGeneration) {
        this(runningTaskIds, availableSlots, availableCapabilities, metadata, configGeneration, null);
    }

    public PollRequest {
        runningTaskIds = runningTaskIds == null ? List.of() : List.copyOf(runningTaskIds);
        if (availableSlots == null) throw new IllegalArgumentException("availableSlots is required");
        availableCapabilities = availableCapabilities == null ? List.of() : List.copyOf(availableCapabilities);
        if (metadata == null) throw new IllegalArgumentException("metadata is required");
        if (configGeneration == null) throw new IllegalArgumentException("configGeneration is required");
        if (configGeneration < 0) throw new IllegalArgumentException("configGeneration must be non-negative");
    }

    /** Strip optional telemetry when talking to a Center before capability negotiation. */
    public PollRequest withoutTelemetry() {
        return telemetry == null ? this
                : new PollRequest(runningTaskIds, availableSlots, availableCapabilities, metadata, configGeneration, null);
    }

    /** Downgrade telemetry to v1 6-field baseline when talking to Center v0.1.59. */
    public PollRequest withV1Telemetry() {
        if (telemetry == null) return this;
        var downgraded = telemetry.v1Only();
        return downgraded == telemetry ? this
                : new PollRequest(runningTaskIds, availableSlots, availableCapabilities, metadata, configGeneration, downgraded);
    }
}
