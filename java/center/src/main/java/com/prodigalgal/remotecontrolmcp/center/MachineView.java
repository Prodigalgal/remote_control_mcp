package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.prodigalgal.remotecontrolmcp.protocol.AgentRuntimeDescriptor;
import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import java.time.Instant;
import java.util.List;

/** Machine projection: identity, capabilities, operator semantic labels, runtime facts and live telemetry. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MachineView(
        String id,
        String name,
        String hostId,
        String hostname,
        String os,
        String arch,
        String version,
        String defaultCwd,
        List<String> capabilities,
        Instant createdAt,
        Instant lastSeen,
        boolean online,
        AgentRuntimeDescriptor runtime,
        List<String> tags,
        String description,
        AgentTelemetry telemetry,
        Boolean telemetryEnabled) {

    public MachineView(String id, String name, String hostId, String hostname, String os, String arch,
                       String version, String defaultCwd, List<String> capabilities,
                       Instant createdAt, Instant lastSeen, boolean online) {
        this(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, AgentRuntimeDescriptor.defaults(), List.of(), "", null, null);
    }

    public MachineView(String id, String name, String hostId, String hostname, String os, String arch,
                       String version, String defaultCwd, List<String> capabilities,
                       Instant createdAt, Instant lastSeen, boolean online, AgentRuntimeDescriptor runtime) {
        this(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, runtime, List.of(), "", null, null);
    }

    public MachineView(String id, String name, String hostId, String hostname, String os, String arch,
                       String version, String defaultCwd, List<String> capabilities,
                       Instant createdAt, Instant lastSeen, boolean online, AgentRuntimeDescriptor runtime,
                       List<String> tags, String description) {
        this(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, runtime, tags, description, null, null);
    }

    public MachineView(String id, String name, String hostId, String hostname, String os, String arch,
                       String version, String defaultCwd, List<String> capabilities,
                       Instant createdAt, Instant lastSeen, boolean online, AgentRuntimeDescriptor runtime,
                       List<String> tags, String description, AgentTelemetry telemetry) {
        this(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, runtime, tags, description, telemetry, null);
    }

    public MachineView {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        runtime = runtime == null ? AgentRuntimeDescriptor.defaults() : runtime;
        tags = tags == null ? List.of() : List.copyOf(tags);
        description = description == null ? "" : description;
    }

    public MachineView withTelemetryEnabled(boolean enabled) {
        return new MachineView(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, runtime, tags, description, telemetry, enabled);
    }

    public MachineView withLiveOverlay(Instant liveLastSeen, boolean liveOnline, AgentTelemetry liveTelemetry) {
        return new MachineView(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, liveLastSeen, liveOnline, runtime, tags, description, liveTelemetry, telemetryEnabled);
    }
}
