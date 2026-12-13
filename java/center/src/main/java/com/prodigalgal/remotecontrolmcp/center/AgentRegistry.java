package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.AgentMetadata;
import com.prodigalgal.remotecontrolmcp.protocol.AgentRuntimeDescriptor;
import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import com.prodigalgal.remotecontrolmcp.protocol.PollRequest;
import com.prodigalgal.remotecontrolmcp.protocol.PollResponse;
import com.prodigalgal.remotecontrolmcp.protocol.ProtocolValidation;
import com.prodigalgal.remotecontrolmcp.protocol.RegisterRequest;
import com.prodigalgal.remotecontrolmcp.protocol.RegisterResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Service;

/**
 * Registry facade. Authentication and protocol validation stay independent of
 * the storage adapter. Memory mode is retained for protocol tests; when
 * PostgreSQL mode is enabled, registration, identity and heartbeat state are
 * written to the Liquibase-managed agent table. A Center process selects one
 * adapter and never dual-writes memory and PostgreSQL.
 */
@Service
public final class AgentRegistry {
    private static final int MACHINE_PAGE_SIZE = 200;
    private static final int MAX_MACHINE_SNAPSHOT = 10_000;
    private final CenterTokenConfig tokens;
    private final EnrollmentTokenService enrollments;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final TaskChangeRegistry changes;
    private final ValkeyAgentLiveStateStore liveState;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, RegisteredAgent> agents = new ConcurrentHashMap<>();

    @Autowired
    public AgentRegistry(CenterTokenConfig tokens, ObjectProvider<JdbcTemplate> jdbcProvider,
                         EnrollmentTokenService enrollments, ObjectProvider<TransactionTemplate> transactionProvider,
                         ObjectProvider<TaskChangeRegistry> changeProvider,
                         ObjectProvider<ValkeyAgentLiveStateStore> liveStateProvider) {
        this(tokens, jdbcProvider.getIfAvailable(), enrollments, transactionProvider.getIfAvailable(),
                changeProvider == null ? null : changeProvider.getIfAvailable(),
                liveStateProvider == null ? null : liveStateProvider.getIfAvailable());
    }

    public AgentRegistry(CenterTokenConfig tokens, ObjectProvider<JdbcTemplate> jdbcProvider,
                         EnrollmentTokenService enrollments, ObjectProvider<TransactionTemplate> transactionProvider,
                         ObjectProvider<TaskChangeRegistry> changeProvider) {
        this(tokens, jdbcProvider.getIfAvailable(), enrollments, transactionProvider.getIfAvailable(),
                changeProvider == null ? null : changeProvider.getIfAvailable(), null);
    }

    /** Construction overload used by focused registry tests. */
    public AgentRegistry(CenterTokenConfig tokens, ObjectProvider<JdbcTemplate> jdbcProvider,
                         EnrollmentTokenService enrollments, ObjectProvider<TransactionTemplate> transactionProvider) {
        this(tokens, jdbcProvider.getIfAvailable(), enrollments, transactionProvider.getIfAvailable(), null, null);
    }

    private AgentRegistry(CenterTokenConfig tokens, JdbcTemplate jdbc, EnrollmentTokenService enrollments,
                          TransactionTemplate transactions, TaskChangeRegistry changes,
                          ValkeyAgentLiveStateStore liveState) {
        this.tokens = tokens;
        this.jdbc = jdbc;
        this.enrollments = enrollments;
        this.transactions = transactions;
        this.changes = changes;
        this.liveState = liveState;
    }

    private AgentRegistry(String enrollmentToken) {
        this(new CenterTokenConfig(), (JdbcTemplate) null, EnrollmentTokenService.forTest(enrollmentToken), null, null, null);
    }

    public static AgentRegistry forTest(String enrollmentToken) {
        return new AgentRegistry(enrollmentToken);
    }

    static AgentRegistry forTest(String enrollmentToken, JdbcTemplate jdbc) {
        return new AgentRegistry(new CenterTokenConfig(), jdbc, EnrollmentTokenService.forTest(enrollmentToken), null, null, null);
    }

    static AgentRegistry forTest(String enrollmentToken, JdbcTemplate jdbc, ValkeyAgentLiveStateStore liveState) {
        return new AgentRegistry(new CenterTokenConfig(), jdbc, EnrollmentTokenService.forTest(enrollmentToken), null, null, liveState);
    }

    public RegisterResponse register(RegisterRequest request, String enrollmentToken) {
        if (request == null) {
            throw new IllegalArgumentException("registration body is required");
        }
        AgentMetadata metadata = request.metadata();
        ProtocolValidation.validateMetadata(metadata);
        if (!enrollments.consume(enrollmentToken, metadata.name())) {
            throw new SecurityException("invalid enrollment token");
        }
        var token = randomToken();
        var now = Instant.now();
        var tokenHash = hash(token);
        if (jdbc == null) {
            synchronized (agents) {
                var existing = agents.entrySet().stream()
                        .filter(entry -> sameIdentity(entry.getValue().metadata(), metadata))
                        .findFirst();
                if (existing.isEmpty() && agents.values().stream()
                        .anyMatch(value -> value.metadata().name().equals(metadata.name()))) {
                    // A machine name is the human-facing stable key in the
                    // console and is unique in PostgreSQL.  Never let an
                    // enrollment token from another host rotate the token
                    // of an existing Agent just because it reused that name.
                    throw new IllegalArgumentException("machine name is already registered with another host_id; choose a unique name");
                }
                var machineId = existing.map(Map.Entry::getKey)
                        .orElseGet(() -> "machine_" + UUID.randomUUID().toString().replace("-", ""));
                var previous = existing.map(Map.Entry::getValue).orElse(null);
                var registered = new RegisteredAgent(metadata, tokenHash, now,
                        previous == null ? List.of() : previous.tags(),
                        previous == null ? "" : previous.description(),
                        previous == null ? null : previous.telemetry());
                agents.put(machineId, registered);
                var result = new RegisterResponse(machineId, token);
                signalChange();
                return result;
            }
        } else {
            java.util.function.Supplier<String> persist = () -> {
                var existing = jdbc.query("SELECT agent_id FROM rcm_agent WHERE machine_name = ? AND host_id = ? ORDER BY updated_at DESC LIMIT 1 FOR UPDATE",
                        ps -> { ps.setString(1, metadata.name()); ps.setString(2, metadata.hostId()); },
                        rs -> rs.next() ? rs.getString(1) : null);
                if (existing == null) {
                    var nameConflict = jdbc.query("SELECT agent_id FROM rcm_agent WHERE machine_name = ? ORDER BY updated_at DESC LIMIT 1 FOR UPDATE",
                            ps -> ps.setString(1, metadata.name()), rs -> rs.next() ? rs.getString(1) : null);
                    if (nameConflict != null) {
                        throw new IllegalArgumentException("machine name is already registered with another host_id; choose a unique name");
                    }
                    existing = "machine_" + UUID.randomUUID().toString().replace("-", "");
                    insertAgent(existing, metadata, tokenHash, now);
                } else {
                    updateAgent(existing, metadata, tokenHash, now);
                }
                return existing;
            };
            String machineId;
            try {
                machineId = transactions == null ? persist.get() : transactions.execute(status -> persist.get());
            } catch (DuplicateKeyException race) {
                // A unique machine-name index closes the registration race
                // between two Center instances.  Re-read the committed row
                // and rotate that identity's daily token instead of exposing
                // a transient 500.  Recovery is allowed only when the
                // committed row belongs to the same host_id; otherwise this
                // is a genuine same-name conflict and must fail closed.
                java.util.function.Supplier<String> recover = () -> {
                    var existing = jdbc.query("SELECT agent_id FROM rcm_agent WHERE machine_name = ? AND host_id = ? ORDER BY updated_at DESC LIMIT 1 FOR UPDATE",
                            ps -> { ps.setString(1, metadata.name()); ps.setString(2, metadata.hostId()); },
                            rs -> rs.next() ? rs.getString(1) : null);
                    if (existing == null) {
                        var conflicting = jdbc.query("SELECT agent_id FROM rcm_agent WHERE machine_name = ? ORDER BY updated_at DESC LIMIT 1 FOR UPDATE",
                                ps -> ps.setString(1, metadata.name()), rs -> rs.next() ? rs.getString(1) : null);
                        if (conflicting != null) {
                            throw new IllegalArgumentException("machine name is already registered with another host_id; choose a unique name", race);
                        }
                        throw race;
                    }
                    updateAgent(existing, metadata, tokenHash, now);
                    return existing;
                };
                machineId = transactions == null ? recover.get() : transactions.execute(status -> recover.get());
            }
            if (liveState != null) liveState.invalidateAgentAuth(machineId);
            var result = new RegisterResponse(machineId, token);
            signalChange();
            return result;
        }
    }

    private void signalChange() {
        if (changes != null) changes.signalGlobal();
    }

    boolean isPersistent() {
        return jdbc != null;
    }

    public PollResponse poll(String machineId, String agentToken, PollRequest request) {
        pollHeartbeat(machineId, agentToken, request, true);
        return PollResponse.empty();
    }

    /**
     * Authenticate and record one Agent heartbeat in a single database read and
     * a single minimal write. Returns the current persisted runtime config so
     * callers avoid redundant {@code rcm_agent} queries during idle polls.
     */
    PollHeartbeatOutcome pollHeartbeat(String machineId, String agentToken, PollRequest request,
                                       boolean telemetryAllowed) {
        if (machineId == null || machineId.isBlank()) {
            throw new SecurityException("invalid agent credentials");
        }
        if (request != null && request.metadata() != null) {
            ProtocolValidation.validateMetadata(request.metadata());
        }
        var incomingMetadata = request == null ? null : request.metadata();
        var incomingTelemetry = request == null ? null : request.telemetry();
        if (jdbc == null) {
            var agent = agents.get(machineId);
            if (agent == null || !MessageDigest.isEqual(agent.tokenHash(), hash(agentToken))) {
                throw new SecurityException("invalid agent credentials");
            }
            if (incomingMetadata != null) {
                agent.validateIdentity(incomingMetadata);
                agent.updateMetadata(incomingMetadata);
            }
            var telemetryUpdated = false;
            if (telemetryAllowed && incomingTelemetry != null) {
                var existing = agent.telemetry();
                if (existing == null || !sameInstant(existing.sampledAt(), incomingTelemetry.sampledAt())) {
                    agent.updateTelemetry(incomingTelemetry);
                    telemetryUpdated = true;
                }
            }
            agent.touch();
            return new PollHeartbeatOutcome(false, null, telemetryAllowed, telemetryUpdated);
        }

        var now = Instant.now();
        // Fast path: Valkey pure-memory heartbeat + auth cache (0 PostgreSQL SELECTs & 0 UPDATEs on steady state).
        if (liveState != null && liveState.isAvailable()) {
            var cached = liveState.getAgentAuth(machineId);
            if (cached != null && cached.tokenHash() != null) {
                if (!MessageDigest.isEqual(cached.tokenHash().trim().getBytes(StandardCharsets.US_ASCII),
                        hexHash(agentToken).getBytes(StandardCharsets.US_ASCII))) {
                    throw new SecurityException("invalid agent credentials");
                }
                if (incomingMetadata != null
                        && (!cached.name().equals(incomingMetadata.name())
                        || !cached.hostId().equals(incomingMetadata.hostId()))) {
                    throw new SecurityException("Agent identity metadata does not match registration");
                }
                var currentConfig = decodeRuntimeConfig(cached.configGeneration(), cached.runtimeConfigJson());
                var effectiveTelemetry = telemetryAllowed
                        && (currentConfig == null || currentConfig.effectiveTelemetryEnabled());
                if (liveState.recordHeartbeat(machineId, now, effectiveTelemetry ? incomingTelemetry : null)) {
                    var metadataChanged = incomingMetadata != null && !metadataMatchesCached(cached, incomingMetadata);
                    var checkpointDue = (now.getEpochSecond() - cached.lastPgCheckpointEpochSec())
                            >= ValkeyAgentLiveStateStore.PG_LAST_SEEN_CHECKPOINT_SECONDS;
                    if (metadataChanged) {
                        var capsJson = new String(JsonCodec.write(incomingMetadata.capabilities()), StandardCharsets.UTF_8);
                        var rtJson = new String(JsonCodec.write(incomingMetadata.runtime()), StandardCharsets.UTF_8);
                        jdbc.update("""
                                UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP,
                                       hostname = ?, os = ?, arch = ?, version = ?,
                                       default_cwd = ?, capabilities = CAST(? AS jsonb),
                                       runtime_descriptor = CAST(? AS jsonb),
                                       updated_at = CURRENT_TIMESTAMP
                                 WHERE agent_id = ?
                                """, incomingMetadata.hostname(), incomingMetadata.os(), incomingMetadata.arch(),
                                incomingMetadata.version(), incomingMetadata.defaultCwd(), capsJson, rtJson, machineId);
                        liveState.putAgentAuth(machineId, new ValkeyAgentLiveStateStore.CachedAgentAuth(
                                cached.tokenHash(), cached.name(), cached.hostId(),
                                incomingMetadata.hostname(), incomingMetadata.os(), incomingMetadata.arch(),
                                incomingMetadata.version(), incomingMetadata.defaultCwd(),
                                capsJson, rtJson, cached.configGeneration(), cached.runtimeConfigJson(),
                                now.getEpochSecond()));
                    } else if (checkpointDue) {
                        jdbc.update("UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP WHERE agent_id = ?", machineId);
                        liveState.putAgentAuth(machineId, new ValkeyAgentLiveStateStore.CachedAgentAuth(
                                cached.tokenHash(), cached.name(), cached.hostId(),
                                cached.hostname(), cached.os(), cached.arch(), cached.version(), cached.defaultCwd(),
                                cached.capabilitiesJson(), cached.runtimeJson(),
                                cached.configGeneration(), cached.runtimeConfigJson(),
                                now.getEpochSecond()));
                    }
                    return new PollHeartbeatOutcome(true, currentConfig, effectiveTelemetry,
                            effectiveTelemetry && incomingTelemetry != null);
                }
            }
        }

        var row = jdbc.query("""
                SELECT token_hash, machine_name, host_id, hostname, os, arch, version,
                       default_cwd, capabilities::text AS capabilities_text,
                       runtime_descriptor::text AS runtime_text,
                       telemetry_json ->> 'sampled_at' AS last_telemetry_sampled_at,
                       config_generation, runtime_config::text AS runtime_config_text
                  FROM rcm_agent
                 WHERE agent_id = ?
                """, ps -> ps.setString(1, machineId), rs -> {
            if (!rs.next()) return null;
            return new HeartbeatRow(
                    rs.getString("token_hash"),
                    rs.getString("machine_name"),
                    rs.getString("host_id"),
                    rs.getString("hostname"),
                    rs.getString("os"),
                    rs.getString("arch"),
                    rs.getString("version"),
                    rs.getString("default_cwd"),
                    rs.getString("capabilities_text"),
                    rs.getString("runtime_text"),
                    rs.getString("last_telemetry_sampled_at"),
                    rs.getLong("config_generation"),
                    rs.getString("runtime_config_text"));
        });
        if (row == null || row.tokenHash() == null
                || !MessageDigest.isEqual(row.tokenHash().trim().getBytes(StandardCharsets.US_ASCII),
                        hexHash(agentToken).getBytes(StandardCharsets.US_ASCII))) {
            throw new SecurityException("invalid agent credentials");
        }
        if (incomingMetadata != null
                && (!row.name().equals(incomingMetadata.name()) || !row.hostId().equals(incomingMetadata.hostId()))) {
            // machine_name and host_id are registration identity fields, not
            // heartbeat labels. Requiring re-enrollment for a change keeps a
            // stale or misconfigured Agent from renaming itself into another
            // machine row (and from bypassing the same-name guard).
            throw new SecurityException("Agent identity metadata does not match registration");
        }
        var currentConfig = decodeRuntimeConfig(row.configGeneration(), row.runtimeConfigText());
        var effectiveTelemetryEnabled = telemetryAllowed
                && (currentConfig == null || currentConfig.effectiveTelemetryEnabled());
        var metadataChanged = incomingMetadata != null && !metadataMatchesRow(row, incomingMetadata);

        // Cache warm-up path when Valkey is online: populate auth cache + live lease and skip PG telemetry write.
        if (liveState != null && liveState.isAvailable()
                && liveState.recordHeartbeat(machineId, now, effectiveTelemetryEnabled ? incomingTelemetry : null)) {
            var capsJson = incomingMetadata != null
                    ? new String(JsonCodec.write(incomingMetadata.capabilities()), StandardCharsets.UTF_8)
                    : row.capabilitiesText();
            var rtJson = incomingMetadata != null
                    ? new String(JsonCodec.write(incomingMetadata.runtime()), StandardCharsets.UTF_8)
                    : row.runtimeText();
            if (metadataChanged) {
                jdbc.update("""
                        UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP,
                               hostname = ?, os = ?, arch = ?, version = ?,
                               default_cwd = ?, capabilities = CAST(? AS jsonb),
                               runtime_descriptor = CAST(? AS jsonb),
                               updated_at = CURRENT_TIMESTAMP
                         WHERE agent_id = ?
                        """, incomingMetadata.hostname(), incomingMetadata.os(), incomingMetadata.arch(),
                        incomingMetadata.version(), incomingMetadata.defaultCwd(), capsJson, rtJson, machineId);
            }
            liveState.putAgentAuth(machineId, new ValkeyAgentLiveStateStore.CachedAgentAuth(
                    row.tokenHash(), row.name(), row.hostId(),
                    incomingMetadata != null ? incomingMetadata.hostname() : row.hostname(),
                    incomingMetadata != null ? incomingMetadata.os() : row.os(),
                    incomingMetadata != null ? incomingMetadata.arch() : row.arch(),
                    incomingMetadata != null ? incomingMetadata.version() : row.version(),
                    incomingMetadata != null ? incomingMetadata.defaultCwd() : row.defaultCwd(),
                    capsJson, rtJson, row.configGeneration(), row.runtimeConfigText(),
                    now.getEpochSecond()));
            return new PollHeartbeatOutcome(true, currentConfig, effectiveTelemetryEnabled,
                    effectiveTelemetryEnabled && incomingTelemetry != null);
        }

        var telemetryChanged = effectiveTelemetryEnabled
                && incomingTelemetry != null
                && !sameTelemetrySampledAt(row.lastTelemetrySampledAt(), incomingTelemetry.sampledAt());

        if (!metadataChanged && !telemetryChanged) {
            jdbc.update("UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP WHERE agent_id = ?", machineId);
        } else if (!metadataChanged) {
            var telemetryJson = new String(JsonCodec.write(incomingTelemetry), StandardCharsets.UTF_8);
            jdbc.update("""
                    UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP,
                           telemetry_json = CAST(? AS jsonb),
                           updated_at = CURRENT_TIMESTAMP
                     WHERE agent_id = ?
                    """, telemetryJson, machineId);
        } else if (!telemetryChanged) {
            var capabilities = new String(JsonCodec.write(incomingMetadata.capabilities()), StandardCharsets.UTF_8);
            var runtime = new String(JsonCodec.write(incomingMetadata.runtime()), StandardCharsets.UTF_8);
            jdbc.update("""
                    UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP,
                           hostname = ?, os = ?, arch = ?, version = ?,
                           default_cwd = ?, capabilities = CAST(? AS jsonb),
                           runtime_descriptor = CAST(? AS jsonb),
                           updated_at = CURRENT_TIMESTAMP
                     WHERE agent_id = ?
                    """, incomingMetadata.hostname(), incomingMetadata.os(), incomingMetadata.arch(),
                    incomingMetadata.version(), incomingMetadata.defaultCwd(), capabilities, runtime, machineId);
        } else {
            var capabilities = new String(JsonCodec.write(incomingMetadata.capabilities()), StandardCharsets.UTF_8);
            var runtime = new String(JsonCodec.write(incomingMetadata.runtime()), StandardCharsets.UTF_8);
            var telemetryJson = new String(JsonCodec.write(incomingTelemetry), StandardCharsets.UTF_8);
            jdbc.update("""
                    UPDATE rcm_agent SET last_seen_at = CURRENT_TIMESTAMP,
                           hostname = ?, os = ?, arch = ?, version = ?,
                           default_cwd = ?, capabilities = CAST(? AS jsonb),
                           runtime_descriptor = CAST(? AS jsonb),
                           telemetry_json = CAST(? AS jsonb),
                           updated_at = CURRENT_TIMESTAMP
                     WHERE agent_id = ?
                    """, incomingMetadata.hostname(), incomingMetadata.os(), incomingMetadata.arch(),
                    incomingMetadata.version(), incomingMetadata.defaultCwd(), capabilities, runtime,
                    telemetryJson, machineId);
        }
        return new PollHeartbeatOutcome(true, currentConfig, effectiveTelemetryEnabled, telemetryChanged);
    }

    private static AgentConfigUpdate decodeRuntimeConfig(long generation, String json) {
        if (json == null || json.isBlank() || "{}".equals(json.trim())) return null;
        try {
            var decoded = JsonCodec.read(json.getBytes(StandardCharsets.UTF_8), AgentConfigUpdate.class);
            return decoded.generation() == generation ? decoded : null;
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("stored Agent runtime configuration is invalid", invalid);
        }
    }

    private static boolean metadataMatchesCached(ValkeyAgentLiveStateStore.CachedAgentAuth cached, AgentMetadata metadata) {
        return metadataMatchesFields(cached.hostname(), cached.os(), cached.arch(), cached.version(),
                cached.defaultCwd(), cached.capabilitiesJson(), cached.runtimeJson(), metadata);
    }

    private static boolean metadataMatchesRow(HeartbeatRow row, AgentMetadata metadata) {
        return metadataMatchesFields(row.hostname(), row.os(), row.arch(), row.version(),
                row.defaultCwd(), row.capabilitiesText(), row.runtimeText(), metadata);
    }

    private static boolean metadataMatchesFields(String hostname, String os, String arch, String version,
                                                 String defaultCwd, String capabilitiesJson, String runtimeJson,
                                                 AgentMetadata metadata) {
        if (!java.util.Objects.equals(hostname, metadata.hostname())
                || !java.util.Objects.equals(os, metadata.os())
                || !java.util.Objects.equals(arch, metadata.arch())
                || !java.util.Objects.equals(version, metadata.version())
                || !java.util.Objects.equals(defaultCwd, metadata.defaultCwd())) {
            return false;
        }
        try {
            var storedCaps = capabilitiesJson == null || capabilitiesJson.isBlank()
                    ? List.<String>of()
                    : Arrays.asList(JsonCodec.read(capabilitiesJson.getBytes(StandardCharsets.UTF_8), String[].class));
            if (!storedCaps.equals(metadata.capabilities())) return false;
            if (runtimeJson == null || runtimeJson.isBlank()) return false;
            var storedRuntime = JsonCodec.read(runtimeJson.getBytes(StandardCharsets.UTF_8), AgentRuntimeDescriptor.class);
            return storedRuntime.equals(metadata.runtime());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean sameTelemetrySampledAt(String storedSampledAt, Instant incomingSampledAt) {
        if (storedSampledAt == null || storedSampledAt.isBlank() || incomingSampledAt == null) {
            return false;
        }
        try {
            return Instant.parse(storedSampledAt.trim()).equals(incomingSampledAt);
        } catch (RuntimeException ignored) {
            return storedSampledAt.trim().equals(incomingSampledAt.toString());
        }
    }

    private static boolean sameInstant(Instant left, Instant right) {
        return left != null && right != null && left.equals(right);
    }

    record PollHeartbeatOutcome(
            boolean configLoaded,
            AgentConfigUpdate currentConfig,
            boolean effectiveTelemetryEnabled,
            boolean telemetryUpdated) {
    }

    record HeartbeatRow(
            String tokenHash,
            String name,
            String hostId,
            String hostname,
            String os,
            String arch,
            String version,
            String defaultCwd,
            String capabilitiesText,
            String runtimeText,
            String lastTelemetrySampledAt,
            long configGeneration,
            String runtimeConfigText) {
    }

    public boolean acceptsAgent(String machineId, String agentToken) {
        if (machineId == null || machineId.isBlank()) {
            return false;
        }
        if (jdbc == null) {
            var agent = agents.get(machineId);
            return agent != null && MessageDigest.isEqual(agent.tokenHash(), hash(agentToken));
        }
        if (liveState != null && liveState.isAvailable()) {
            var cached = liveState.getAgentAuth(machineId);
            if (cached != null && cached.tokenHash() != null) {
                return MessageDigest.isEqual(cached.tokenHash().trim().getBytes(StandardCharsets.US_ASCII),
                        hexHash(agentToken).getBytes(StandardCharsets.US_ASCII));
            }
        }
        var storedHash = storedTokenHash(machineId);
        return storedHash != null && MessageDigest.isEqual(storedHash.trim().getBytes(StandardCharsets.US_ASCII), hexHash(agentToken).getBytes(StandardCharsets.US_ASCII));
    }

    public Optional<MachineView> findMachine(String machineId, Instant now) {
        if (machineId == null || machineId.isBlank()) {
            return Optional.empty();
        }
        var reference = now == null ? Instant.now() : now;
        if (jdbc == null) {
            var agent = agents.get(machineId);
            return agent == null ? Optional.empty() : Optional.of(agent.view(machineId, reference));
        }
        var rows = jdbc.query("""
                SELECT agent_id, machine_name, host_id, hostname, os, arch, version,
                       default_cwd, capabilities, runtime_descriptor, tags_json, description,
                       telemetry_json, created_at, last_seen_at
                  FROM rcm_agent WHERE agent_id = ?
                """, ps -> ps.setString(1, machineId), (rs, rowNum) -> machineView(rs, reference));
        return applyLiveOverlays(rows, reference).stream().findFirst();
    }

    /** Update operator-owned semantic tags and description for AI routing and Console display. */
    public MachineView updateMachineMetadata(String machineId, List<String> rawTags, String rawDescription) {
        if (machineId == null || machineId.isBlank()) {
            throw new IllegalArgumentException("machine_id is required");
        }
        var id = machineId.trim();
        var tags = normalizeTags(rawTags);
        var description = normalizeDescription(rawDescription);
        var now = Instant.now();
        if (jdbc == null) {
            synchronized (agents) {
                var agent = agents.get(id);
                if (agent == null) throw new IllegalArgumentException("machine not found");
                agent.updateSemanticMetadata(tags, description);
                signalChange();
                return agent.view(id, now);
            }
        }
        var updated = jdbc.update("""
                UPDATE rcm_agent
                   SET tags_json = CAST(? AS jsonb), description = ?, updated_at = CURRENT_TIMESTAMP
                 WHERE agent_id = ?
                """, new String(JsonCodec.write(tags), StandardCharsets.UTF_8), description, id);
        if (updated == 0) {
            throw new IllegalArgumentException("machine not found");
        }
        signalChange();
        return findMachine(id, now).orElseThrow(() -> new IllegalArgumentException("machine not found"));
    }

    static List<String> normalizeTags(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) return List.of();
        var seen = new java.util.HashSet<String>();
        var result = new ArrayList<String>();
        for (var raw : rawTags) {
            if (raw == null) continue;
            var tag = raw.trim();
            if (tag.isEmpty()) continue;
            if (tag.length() > 32 || tag.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("each machine tag must be 1..32 non-control characters");
            }
            if (!seen.add(tag.toLowerCase(java.util.Locale.ROOT))) continue;
            result.add(tag);
            if (result.size() > 12) {
                throw new IllegalArgumentException("at most 12 tags are allowed per machine");
            }
        }
        return List.copyOf(result);
    }

    static String normalizeDescription(String rawDescription) {
        if (rawDescription == null) return "";
        var normalized = rawDescription.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.length() > 512) {
            throw new IllegalArgumentException("machine description must be at most 512 characters");
        }
        if (normalized.chars().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\t')) {
            throw new IllegalArgumentException("machine description contains unsupported control characters");
        }
        return normalized;
    }

    public List<MachineView> listMachines(int offset, int limit, Instant now) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be non-negative");
        }
        if (limit < 1 || limit > 200) {
            throw new IllegalArgumentException("limit must be between 1 and 200");
        }
        if (jdbc == null) {
            var result = new ArrayList<MachineView>();
            agents.forEach((id, agent) -> result.add(agent.view(id, now)));
            result.sort(java.util.Comparator.comparing(MachineView::name, String.CASE_INSENSITIVE_ORDER));
            if (offset >= result.size()) {
                return List.of();
            }
            return List.copyOf(result.subList(offset, Math.min(result.size(), offset + limit)));
        }
        var reference = now == null ? Instant.now() : now;
        var rows = jdbc.query("""
                SELECT agent_id, machine_name, host_id, hostname, os, arch, version,
                       default_cwd, capabilities, runtime_descriptor, tags_json, description,
                       telemetry_json, created_at, last_seen_at
                  FROM rcm_agent ORDER BY machine_name, agent_id OFFSET ? LIMIT ?
                """, ps -> {
                    ps.setInt(1, offset);
                    ps.setInt(2, limit);
                }, (rs, rowNum) -> machineView(rs, reference));
        return applyLiveOverlays(rows, reference);
    }

    private List<MachineView> applyLiveOverlays(List<MachineView> rows, Instant now) {
        if (rows == null || rows.isEmpty() || liveState == null || !liveState.isAvailable()) {
            return rows == null ? List.of() : List.copyOf(rows);
        }
        var overlays = liveState.getLiveOverlays(rows.stream().map(MachineView::id).toList());
        if (overlays.isEmpty()) return List.copyOf(rows);
        var cutoff = now.minusSeconds(45);
        var merged = new ArrayList<MachineView>(rows.size());
        for (var row : rows) {
            var overlay = overlays.get(row.id());
            if (overlay == null) {
                merged.add(row);
                continue;
            }
            var bestLastSeen = row.lastSeen();
            if (overlay.lastSeenAt() != null && (bestLastSeen == null || overlay.lastSeenAt().isAfter(bestLastSeen))) {
                bestLastSeen = overlay.lastSeenAt();
            }
            var online = overlay.leasePresent() || (bestLastSeen != null && cutoff.isBefore(bestLastSeen));
            var telemetry = overlay.telemetry() != null ? overlay.telemetry() : row.telemetry();
            merged.add(row.withLiveOverlay(bestLastSeen, online, telemetry));
        }
        return List.copyOf(merged);
    }

    /**
     * Read a bounded, complete machine snapshot for one control-plane
     * operation.  Admin inventory remains paginated, but upgrade reconciliation
     * must also see a target registered after the first page; otherwise an
     * offline or newly-added Agent could be silently omitted from a campaign.
     * This is an explicit operation (not a timer/poll loop) and has a hard
     * ceiling so a malformed or unexpectedly huge fleet cannot exhaust Center
     * memory.
     */
    public List<MachineView> listAllMachines(Instant now) {
        var reference = now == null ? Instant.now() : now;
        var result = new ArrayList<MachineView>();
        var offset = 0;
        while (true) {
            var page = listMachines(offset, MACHINE_PAGE_SIZE, reference);
            result.addAll(page);
            if (result.size() > MAX_MACHINE_SNAPSHOT) {
                throw new IllegalStateException("machine inventory exceeds the control-plane snapshot limit");
            }
            if (page.size() < MACHINE_PAGE_SIZE) return List.copyOf(result);
            offset += page.size();
        }
    }

    private static boolean sameIdentity(AgentMetadata existing, AgentMetadata requested) {
        return existing != null && requested != null
                && existing.name().equals(requested.name())
                && existing.hostId().equals(requested.hostId());
    }

    private static MachineView machineView(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        var created = rs.getTimestamp("created_at");
        var lastSeen = rs.getTimestamp("last_seen_at");
        var capabilitiesJson = rs.getString("capabilities");
        List<String> capabilities = List.of();
        if (capabilitiesJson != null && !capabilitiesJson.isBlank()) {
            try {
                capabilities = Arrays.asList(JsonCodec.read(capabilitiesJson.getBytes(StandardCharsets.UTF_8), String[].class));
            } catch (RuntimeException failure) {
                throw new IllegalStateException("stored Agent capabilities are invalid", failure);
            }
        }
        AgentRuntimeDescriptor runtime;
        var runtimeJson = rs.getString("runtime_descriptor");
        if (runtimeJson == null || runtimeJson.isBlank()) {
            throw new IllegalStateException("stored Agent runtime descriptor is missing");
        }
        try {
            runtime = JsonCodec.read(runtimeJson.getBytes(StandardCharsets.UTF_8), AgentRuntimeDescriptor.class);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("stored Agent runtime descriptor is invalid", failure);
        }
        var last = lastSeen == null ? null : lastSeen.toInstant();
        List<String> tags = List.of();
        var tagsJson = rs.getString("tags_json");
        if (tagsJson != null && !tagsJson.isBlank()) {
            try {
                tags = Arrays.asList(JsonCodec.read(tagsJson.getBytes(StandardCharsets.UTF_8), String[].class));
            } catch (RuntimeException ignored) {
                tags = List.of();
            }
        }
        var description = rs.getString("description");
        AgentTelemetry telemetry = null;
        var telemetryJson = rs.getString("telemetry_json");
        if (telemetryJson != null && !telemetryJson.isBlank()) {
            try {
                telemetry = JsonCodec.read(telemetryJson.getBytes(StandardCharsets.UTF_8), AgentTelemetry.class);
            } catch (RuntimeException ignored) {
                telemetry = null;
            }
        }
        return new MachineView(
                rs.getString("agent_id"), rs.getString("machine_name"), rs.getString("host_id"),
                rs.getString("hostname"), rs.getString("os"), rs.getString("arch"), rs.getString("version"),
                rs.getString("default_cwd"),
                capabilities, created == null ? null : created.toInstant(), last,
                last != null && now.minusSeconds(45).isBefore(last), runtime,
                tags, description == null ? "" : description, telemetry);
    }

    public int size() {
        if (jdbc == null) {
            return agents.size();
        }
        var count = jdbc.queryForObject("SELECT COUNT(*) FROM rcm_agent", Long.class);
        return count == null ? 0 : Math.toIntExact(count);
    }

    /** Total number of registered Agent identities for paginated admin views. */
    public int totalCount() {
        return size();
    }

    /** Count heartbeats without loading machine metadata or credentials. */
    public int onlineCount(Instant now) {
        var reference = now == null ? Instant.now() : now;
        if (jdbc == null) {
            var cutoff = reference.minusSeconds(45);
            return Math.toIntExact(agents.values().stream()
                    .filter(agent -> agent.lastSeen != null && !agent.lastSeen.isBefore(cutoff))
                    .count());
        }
        if (liveState != null && liveState.isAvailable()) {
            return Math.toIntExact(listAllMachines(reference).stream().filter(MachineView::online).count());
        }
        var count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM rcm_agent WHERE last_seen_at >= ?",
                Integer.class, java.sql.Timestamp.from(reference.minusSeconds(45)));
        return count == null ? 0 : count;
    }

    private void insertAgent(String machineId, AgentMetadata metadata, byte[] tokenHash, Instant now) {
        var capabilities = new String(JsonCodec.write(metadata.capabilities()), StandardCharsets.UTF_8);
        var runtime = new String(JsonCodec.write(metadata.runtime()), StandardCharsets.UTF_8);
        jdbc.update("""
                INSERT INTO rcm_agent (
                    agent_id, machine_name, host_id, hostname, os, arch, version,
                    default_cwd, capabilities, runtime_descriptor, token_hash,
                    last_seen_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?)
                """,
                machineId,
                metadata.name(),
                metadata.hostId(),
                metadata.hostname(),
                metadata.os(),
                metadata.arch(),
                metadata.version(),
                metadata.defaultCwd(),
                capabilities,
                runtime,
                hexHash(tokenHash),
                java.sql.Timestamp.from(now),
                java.sql.Timestamp.from(now),
                java.sql.Timestamp.from(now));
    }

    private void updateAgent(String machineId, AgentMetadata metadata, byte[] tokenHash, Instant now) {
        var capabilities = new String(JsonCodec.write(metadata.capabilities()), StandardCharsets.UTF_8);
        var runtime = new String(JsonCodec.write(metadata.runtime()), StandardCharsets.UTF_8);
        jdbc.update("""
                UPDATE rcm_agent SET machine_name = ?, host_id = ?, hostname = ?, os = ?, arch = ?, version = ?,
                    default_cwd = ?, capabilities = CAST(? AS jsonb),
                    runtime_descriptor = CAST(? AS jsonb), token_hash = ?,
                    last_seen_at = ?, updated_at = ? WHERE agent_id = ?
                """, metadata.name(), metadata.hostId(), metadata.hostname(), metadata.os(), metadata.arch(), metadata.version(),
                metadata.defaultCwd(), capabilities, runtime, hexHash(tokenHash),
                java.sql.Timestamp.from(now), java.sql.Timestamp.from(now), machineId);
    }

    private String storedTokenHash(String machineId) {
        return jdbc.query("SELECT token_hash FROM rcm_agent WHERE agent_id = ?", ps -> ps.setString(1, machineId), rs -> rs.next() ? rs.getString(1) : null);
    }

    private String randomToken() {
        var bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] hash(String value) {
        if (value == null) {
            value = "";
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String hexHash(String value) {
        return hexHash(hash(value));
    }

    private static String hexHash(byte[] value) {
        return java.util.HexFormat.of().formatHex(value);
    }

    private static final class RegisteredAgent {
        private volatile AgentMetadata metadata;
        private final byte[] tokenHash;
        private volatile Instant lastSeen;
        private volatile List<String> tags;
        private volatile String description;
        private volatile AgentTelemetry telemetry;

        private RegisteredAgent(AgentMetadata metadata, byte[] tokenHash, Instant lastSeen,
                                List<String> tags, String description, AgentTelemetry telemetry) {
            this.metadata = metadata;
            this.tokenHash = tokenHash;
            this.lastSeen = lastSeen;
            this.tags = tags == null ? List.of() : List.copyOf(tags);
            this.description = description == null ? "" : description;
            this.telemetry = telemetry;
        }

        private byte[] tokenHash() {
            return tokenHash;
        }

        private AgentMetadata metadata() {
            return metadata;
        }

        private List<String> tags() {
            return tags;
        }

        private String description() {
            return description;
        }

        private AgentTelemetry telemetry() {
            return telemetry;
        }

        private void updateSemanticMetadata(List<String> newTags, String newDescription) {
            this.tags = newTags == null ? List.of() : List.copyOf(newTags);
            this.description = newDescription == null ? "" : newDescription;
        }

        private void updateTelemetry(AgentTelemetry value) {
            this.telemetry = value;
        }

        private void touch() {
            lastSeen = Instant.now();
        }

        private void updateMetadata(AgentMetadata value) {
            metadata = value;
        }

        private void validateIdentity(AgentMetadata value) {
            if (!sameIdentity(metadata, value)) {
                throw new SecurityException("Agent identity metadata does not match registration");
            }
        }

        private MachineView view(String id, Instant now) {
            return new MachineView(id, metadata.name(), metadata.hostId(), metadata.hostname(), metadata.os(), metadata.arch(), metadata.version(),
                    metadata.defaultCwd(), metadata.capabilities(), lastSeen, lastSeen,
                    lastSeen != null && now.minusSeconds(45).isBefore(lastSeen), metadata.runtime(),
                    tags, description, telemetry);
        }
    }
}
