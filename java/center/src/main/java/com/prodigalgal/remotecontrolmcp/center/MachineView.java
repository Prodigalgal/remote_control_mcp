package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.AgentRuntimeDescriptor;
import java.time.Instant;
import java.util.List;

/** Machine projection: identity, capabilities, operator semantic labels and runtime facts. */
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
        String description) {

    public MachineView(String id, String name, String hostId, String hostname, String os, String arch,
                       String version, String defaultCwd, List<String> capabilities,
                       Instant createdAt, Instant lastSeen, boolean online) {
        this(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, AgentRuntimeDescriptor.defaults(), List.of(), "");
    }

    public MachineView(String id, String name, String hostId, String hostname, String os, String arch,
                       String version, String defaultCwd, List<String> capabilities,
                       Instant createdAt, Instant lastSeen, boolean online, AgentRuntimeDescriptor runtime) {
        this(id, name, hostId, hostname, os, arch, version, defaultCwd, capabilities,
                createdAt, lastSeen, online, runtime, List.of(), "");
    }

    public MachineView {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        runtime = runtime == null ? AgentRuntimeDescriptor.defaults() : runtime;
        tags = tags == null ? List.of() : List.copyOf(tags);
        description = description == null ? "" : description;
    }

}
