package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stores and versions non-secret Agent runtime settings and fleet-wide Center
 * telemetry controls. Production persists both in PostgreSQL so every replica
 * serves consistent switches immediately without restart.
 */
@Service
final class AgentConfigurationService {
    static final long DEFAULT_POLL_INTERVAL_MS = 5000L;
    static final int DEFAULT_MAX_CONCURRENCY = 1;
    private static final int MAX_HISTORY = 16;
    private static final String SETTING_TELEMETRY_ENABLED = "telemetry.enabled";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ValkeyAgentLiveStateStore liveState;
    private final Map<String, AgentConfigUpdate> memory = new ConcurrentHashMap<>();
    private final Map<String, ArrayDeque<AgentConfigUpdate>> memoryHistory = new ConcurrentHashMap<>();
    private final AtomicBoolean memoryGlobalTelemetryEnabled = new AtomicBoolean(true);

    @Autowired
    AgentConfigurationService(ObjectProvider<JdbcTemplate> jdbcProvider,
                              ObjectProvider<TransactionTemplate> transactionProvider,
                              ObjectProvider<ValkeyAgentLiveStateStore> liveStateProvider) {
        this(jdbcProvider.getIfAvailable(), transactionProvider.getIfAvailable(),
                liveStateProvider == null ? null : liveStateProvider.getIfAvailable());
    }

    AgentConfigurationService(ObjectProvider<JdbcTemplate> jdbcProvider,
                              ObjectProvider<TransactionTemplate> transactionProvider) {
        this(jdbcProvider.getIfAvailable(), transactionProvider.getIfAvailable(), null);
    }

    AgentConfigurationService(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this(jdbc, transactions, null);
    }

    AgentConfigurationService(JdbcTemplate jdbc, TransactionTemplate transactions,
                              ValkeyAgentLiveStateStore liveState) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.liveState = liveState;
    }

    boolean globalTelemetryEnabled() {
        if (jdbc == null) return memoryGlobalTelemetryEnabled.get();
        if (liveState != null && liveState.isAvailable()) {
            var cached = liveState.getGlobalTelemetryEnabled();
            if (cached != null) return cached;
        }
        var value = jdbc.query("SELECT setting_value FROM rcm_center_setting WHERE setting_key = ?",
                ps -> ps.setString(1, SETTING_TELEMETRY_ENABLED),
                rs -> rs.next() ? rs.getString("setting_value") : null);
        var enabled = value == null || !"false".equalsIgnoreCase(value.trim());
        if (liveState != null) liveState.putGlobalTelemetryEnabled(enabled);
        return enabled;
    }

    boolean setGlobalTelemetryEnabled(boolean enabled) {
        if (jdbc == null) {
            memoryGlobalTelemetryEnabled.set(enabled);
            return enabled;
        }
        jdbc.update("""
                INSERT INTO rcm_center_setting(setting_key, setting_value, updated_at)
                VALUES (?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (setting_key) DO UPDATE
                    SET setting_value = EXCLUDED.setting_value,
                        updated_at = CURRENT_TIMESTAMP
                """, SETTING_TELEMETRY_ENABLED, Boolean.toString(enabled));
        if (liveState != null) liveState.putGlobalTelemetryEnabled(enabled);
        return enabled;
    }

    boolean effectiveTelemetryEnabled(String machineId) {
        if (!globalTelemetryEnabled()) return false;
        var config = current(machineId);
        return config == null || config.effectiveTelemetryEnabled();
    }

    AgentConfigUpdate current(String machineId) {
        if (machineId == null || machineId.isBlank()) return null;
        if (jdbc == null) return memory.get(machineId.trim());
        return jdbc.query("SELECT config_generation, runtime_config FROM rcm_agent WHERE agent_id = ?",
                ps -> ps.setString(1, machineId.trim()), rs -> {
                    if (!rs.next()) return null;
                    var generation = rs.getLong("config_generation");
                    var json = rs.getString("runtime_config");
                    if (json == null || json.isBlank() || "{}".equals(json.trim())) return null;
                    try {
                        var decoded = JsonCodec.read(json.getBytes(StandardCharsets.UTF_8), AgentConfigUpdate.class);
                        return decoded.generation() == generation ? decoded : null;
                    } catch (RuntimeException invalid) {
                        throw new IllegalStateException("stored Agent runtime configuration is invalid", invalid);
                    }
                });
    }

    AgentConfigUpdate update(String machineId, AgentConfigUpdateRequest request) {
        if (machineId == null || machineId.isBlank()) throw new IllegalArgumentException("machineId is required");
        var normalized = machineId.trim();
        if (request == null) request = new AgentConfigUpdateRequest(null, null);
        if (jdbc == null) {
            final var requested = request;
            return memory.compute(normalized, (ignored, previous) -> {
                assertExpectedGeneration(requested, previous == null ? 0L : previous.generation());
                remember(normalized, previous);
                return next(previous, requested);
            });
        }
        final var requested = request;
        java.util.function.Supplier<AgentConfigUpdate> operation = () -> {
            var current = jdbc.query("SELECT config_generation, runtime_config FROM rcm_agent WHERE agent_id = ? FOR UPDATE",
                    ps -> ps.setString(1, normalized), rs -> {
                        if (!rs.next()) return null;
                        var generation = rs.getLong("config_generation");
                        var json = rs.getString("runtime_config");
                        AgentConfigUpdate decoded = null;
                        if (json != null && !json.isBlank() && !"{}".equals(json.trim())) {
                            try { decoded = JsonCodec.read(json.getBytes(StandardCharsets.UTF_8), AgentConfigUpdate.class); }
                            catch (RuntimeException ignored) { }
                        }
                        return decoded == null || decoded.generation() != generation
                                ? defaultConfig(generation) : decoded;
                    });
            if (current == null) throw new IllegalArgumentException("machine not found");
            assertExpectedGeneration(requested, current.generation());
            rememberJdbc(normalized, current);
            var next = next(current, requested);
            var json = new String(JsonCodec.write(next), StandardCharsets.UTF_8);
            jdbc.update("UPDATE rcm_agent SET config_generation = ?, runtime_config = CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP WHERE agent_id = ?",
                    next.generation(), json, normalized);
            return next;
        };
        var persisted = transactions == null ? operation.get() : transactions.execute(status -> operation.get());
        if (liveState != null) liveState.invalidateAgentAuth(normalized);
        return persisted;
    }

    /**
     * Publish the previous runtime configuration as a new generation.  The
     * Agent only accepts monotonically increasing generations, so rollback is
     * safe while an older heartbeat is in flight and does not require a
     * restart or a second control channel.
     */
    AgentConfigUpdate rollback(String machineId) {
        if (machineId == null || machineId.isBlank()) throw new IllegalArgumentException("machineId is required");
        var normalized = machineId.trim();
        if (jdbc == null) {
            return memory.compute(normalized, (ignored, current) -> {
                if (current == null) throw new IllegalArgumentException("machine has no runtime configuration");
                var history = memoryHistory.get(normalized);
                if (history == null || history.isEmpty()) throw new IllegalArgumentException("machine has no previous runtime configuration");
                var previous = history.removeLast();
                return new AgentConfigUpdate(current.generation() + 1, previous.pollIntervalMs(),
                        previous.maxConcurrency(), previous.telemetryEnabled(), previous.telemetryIntervalSeconds());
            });
        }
        java.util.function.Supplier<AgentConfigUpdate> operation = () -> {
            var current = currentForUpdate(normalized);
            if (current == null) throw new IllegalArgumentException("machine not found");
            var previous = jdbc.query("""
                    SELECT config_generation, poll_interval_ms, max_concurrency,
                           telemetry_enabled, telemetry_interval_seconds
                      FROM rcm_agent_config_history
                     WHERE agent_id = ? ORDER BY config_generation DESC LIMIT 1
                     FOR UPDATE
                    """, ps -> ps.setString(1, normalized), rs -> {
                if (!rs.next()) return null;
                var teObj = rs.getObject("telemetry_enabled");
                var tiObj = rs.getObject("telemetry_interval_seconds");
                return new HistoryEntry(rs.getLong("config_generation"), rs.getLong("poll_interval_ms"),
                        rs.getInt("max_concurrency"),
                        teObj == null ? null : (Boolean) teObj,
                        tiObj == null ? null : ((Number) tiObj).intValue());
            });
            if (previous == null) throw new IllegalArgumentException("machine has no previous runtime configuration");
            jdbc.update("DELETE FROM rcm_agent_config_history WHERE agent_id = ? AND config_generation = ?",
                    normalized, previous.generation());
            var next = new AgentConfigUpdate(current.generation() + 1, previous.pollIntervalMs(),
                    previous.maxConcurrency(), previous.telemetryEnabled(), previous.telemetryIntervalSeconds());
            var json = new String(JsonCodec.write(next), StandardCharsets.UTF_8);
            jdbc.update("UPDATE rcm_agent SET config_generation = ?, runtime_config = CAST(? AS jsonb), updated_at = CURRENT_TIMESTAMP WHERE agent_id = ?",
                    next.generation(), json, normalized);
            return next;
        };
        var persisted = transactions == null ? operation.get() : transactions.execute(status -> operation.get());
        if (liveState != null) liveState.invalidateAgentAuth(normalized);
        return persisted;
    }

    private void remember(String machineId, AgentConfigUpdate previous) {
        if (previous == null || previous.generation() <= 0) return;
        var history = memoryHistory.computeIfAbsent(machineId, ignored -> new ArrayDeque<>());
        synchronized (history) {
            history.addLast(previous);
            while (history.size() > MAX_HISTORY) history.removeFirst();
        }
    }

    private void rememberJdbc(String machineId, AgentConfigUpdate previous) {
        if (previous == null || previous.generation() <= 0) return;
        jdbc.update("""
                INSERT INTO rcm_agent_config_history(
                    agent_id, config_generation, poll_interval_ms, max_concurrency,
                    telemetry_enabled, telemetry_interval_seconds)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (agent_id, config_generation) DO NOTHING
                """, machineId, previous.generation(), previous.pollIntervalMs(), previous.maxConcurrency(),
                previous.telemetryEnabled(), previous.telemetryIntervalSeconds());
        jdbc.update("""
                DELETE FROM rcm_agent_config_history
                 WHERE agent_id = ? AND config_generation < ?
                """, machineId, Math.max(0L, previous.generation() - MAX_HISTORY + 1));
    }

    private AgentConfigUpdate currentForUpdate(String machineId) {
        return jdbc.query("SELECT config_generation, runtime_config FROM rcm_agent WHERE agent_id = ? FOR UPDATE",
                ps -> ps.setString(1, machineId), rs -> {
                    if (!rs.next()) return null;
                    var generation = rs.getLong("config_generation");
                    var json = rs.getString("runtime_config");
                    if (json == null || json.isBlank() || "{}".equals(json.trim())) {
                        return defaultConfig(generation);
                    }
                    try {
                        var decoded = JsonCodec.read(json.getBytes(StandardCharsets.UTF_8), AgentConfigUpdate.class);
                        return decoded.generation() == generation ? decoded
                                : defaultConfig(generation);
                    } catch (RuntimeException invalid) {
                        throw new IllegalStateException("stored Agent runtime configuration is invalid", invalid);
                    }
                });
    }

    private static AgentConfigUpdate next(AgentConfigUpdate previous, AgentConfigUpdateRequest request) {
        var poll = request.pollIntervalMs() == null
                ? previous == null || previous.generation() == 0 ? DEFAULT_POLL_INTERVAL_MS : previous.pollIntervalMs()
                : request.pollIntervalMs();
        var concurrency = request.maxConcurrency() == null
                ? previous == null || previous.generation() == 0 ? DEFAULT_MAX_CONCURRENCY : previous.maxConcurrency()
                : request.maxConcurrency();
        var telemetryEnabled = request.telemetryEnabled() != null
                ? request.telemetryEnabled()
                : (previous == null ? null : previous.telemetryEnabled());
        var telemetryInterval = request.telemetryIntervalSeconds() != null
                ? request.telemetryIntervalSeconds()
                : (previous == null ? null : previous.telemetryIntervalSeconds());
        var generation = previous == null ? 1L : Math.max(0L, previous.generation()) + 1L;
        return new AgentConfigUpdate(generation, poll, concurrency, telemetryEnabled, telemetryInterval);
    }

    private static AgentConfigUpdate defaultConfig(long generation) {
        var normalized = Math.max(0L, generation);
        return normalized == 0L
                ? AgentConfigUpdate.defaults()
                : new AgentConfigUpdate(normalized, DEFAULT_POLL_INTERVAL_MS, DEFAULT_MAX_CONCURRENCY);
    }

    private static void assertExpectedGeneration(AgentConfigUpdateRequest request, long currentGeneration) {
        if (request != null && request.expectedGeneration() != null
                && request.expectedGeneration() != currentGeneration) {
            throw new IllegalArgumentException("configuration changed; expected_generation="
                    + request.expectedGeneration() + ", current_generation=" + currentGeneration);
        }
    }

    private record HistoryEntry(long generation, long pollIntervalMs, int maxConcurrency,
                                Boolean telemetryEnabled, Integer telemetryIntervalSeconds) {
    }
}
