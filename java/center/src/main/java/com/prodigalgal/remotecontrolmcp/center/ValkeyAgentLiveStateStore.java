package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Tier 1 pure-memory hot-state facade backed by Valkey.
 *
 * <p>Holds ephemeral Agent heartbeat leases ({@code EX 45}), live telemetry
 * frames ({@code EX 300}), Agent auth/config projections ({@code EX 300}),
 * global control-plane switches ({@code EX 120}), and epoch-fenced MCP/OAuth
 * principal caches ({@code EX 60}). Every method degrades gracefully when
 * Valkey is disabled or temporarily unreachable.</p>
 */
@Service
public final class ValkeyAgentLiveStateStore {
    static final int HEARTBEAT_TTL_SECONDS = 45;
    static final int TELEMETRY_TTL_SECONDS = 300;
    static final int AGENT_AUTH_TTL_SECONDS = 300;
    static final int GLOBAL_SETTING_TTL_SECONDS = 120;
    static final int TOKEN_CACHE_TTL_SECONDS = 60;
    static final int TELEMETRY_BUCKET_LOCK_TTL_SECONDS = 360;
    static final long PG_LAST_SEEN_CHECKPOINT_SECONDS = 900L;

    private final ValkeyRespClient valkey;
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();

    @Autowired
    public ValkeyAgentLiveStateStore(ObjectProvider<ValkeyRespClient> valkeyProvider) {
        this(valkeyProvider == null ? null : valkeyProvider.getIfAvailable());
    }

    public ValkeyAgentLiveStateStore(ValkeyRespClient valkey) {
        this.valkey = valkey;
    }

    public boolean isEnabled() {
        return valkey != null && valkey.isEnabled();
    }

    public boolean isAvailable() {
        return valkey != null && valkey.isAvailable();
    }

    public long cacheHits() {
        return cacheHits.get();
    }

    public long cacheMisses() {
        return cacheMisses.get();
    }

    private String key(String suffix) {
        return valkey.config().key(suffix);
    }

    // ---- Agent Auth & Runtime Config Cache ----

    public CachedAgentAuth getAgentAuth(String machineId) {
        if (!isAvailable() || machineId == null || machineId.isBlank()) return null;
        var raw = valkey.getBytes(key("auth:agent:" + machineId.trim()));
        if (raw == null || raw.length == 0) {
            cacheMisses.incrementAndGet();
            return null;
        }
        try {
            var decoded = JsonCodec.read(raw, CachedAgentAuth.class);
            cacheHits.incrementAndGet();
            return decoded;
        } catch (RuntimeException corrupted) {
            valkey.del(key("auth:agent:" + machineId.trim()));
            cacheMisses.incrementAndGet();
            return null;
        }
    }

    public boolean putAgentAuth(String machineId, CachedAgentAuth auth) {
        if (!isAvailable() || machineId == null || machineId.isBlank() || auth == null) return false;
        return valkey.setEx(key("auth:agent:" + machineId.trim()), JsonCodec.write(auth), AGENT_AUTH_TTL_SECONDS);
    }

    public void invalidateAgentAuth(String machineId) {
        if (!isAvailable() || machineId == null || machineId.isBlank()) return;
        valkey.del(key("auth:agent:" + machineId.trim()));
    }

    // ---- Ephemeral Heartbeat Lease + Live Telemetry Snapshot ----

    /**
     * Pipeline heartbeat presence ({@code EX 45}) and optional telemetry frame
     * ({@code EX 300}) in a single TCP round-trip (&lt;0.2ms, zero disk I/O).
     */
    public boolean recordHeartbeat(String machineId, Instant now, AgentTelemetry telemetry) {
        if (!isAvailable() || machineId == null || machineId.isBlank()) return false;
        var id = machineId.trim();
        var epochMs = Long.toString((now == null ? Instant.now() : now).toEpochMilli());
        var commands = new ArrayList<List<byte[]>>(2);
        commands.add(ValkeyRespClient.cmd("SET", key("hb:" + id), epochMs,
                "EX", Integer.toString(HEARTBEAT_TTL_SECONDS)));
        if (telemetry != null) {
            commands.add(List.of(
                    ValkeyRespClient.utf8("SET"),
                    ValkeyRespClient.utf8(key("tel:" + id)),
                    JsonCodec.write(telemetry),
                    ValkeyRespClient.utf8("EX"),
                    ValkeyRespClient.utf8(Integer.toString(TELEMETRY_TTL_SECONDS))));
        }
        var replies = valkey.executePipeline(commands);
        return replies != null && !replies.isEmpty();
    }

    /**
     * Batch-fetch live heartbeat timestamps and telemetry snapshots for a list
     * of machines using a single {@code MGET} pipeline.
     */
    public Map<String, LiveMachineOverlay> getLiveOverlays(List<String> machineIds) {
        if (!isAvailable() || machineIds == null || machineIds.isEmpty()) return Map.of();
        var ids = machineIds.stream().filter(id -> id != null && !id.isBlank()).map(String::trim).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        var allKeys = new ArrayList<String>(ids.size() * 2);
        for (var id : ids) allKeys.add(key("hb:" + id));
        for (var id : ids) allKeys.add(key("tel:" + id));

        var rawValues = valkey.mgetStrings(allKeys);
        if (rawValues == null || rawValues.size() != allKeys.size()) return Map.of();

        var result = new HashMap<String, LiveMachineOverlay>(ids.size());
        int n = ids.size();
        for (int i = 0; i < n; i++) {
            var hbRaw = rawValues.get(i);
            var telRaw = rawValues.get(n + i);
            if (hbRaw == null && telRaw == null) continue;
            Instant hbInstant = null;
            if (hbRaw != null && !hbRaw.isBlank()) {
                try {
                    hbInstant = Instant.ofEpochMilli(Long.parseLong(hbRaw.trim()));
                } catch (NumberFormatException ignored) {
                }
            }
            AgentTelemetry telemetry = null;
            if (telRaw != null && !telRaw.isBlank()) {
                try {
                    telemetry = JsonCodec.read(telRaw.getBytes(StandardCharsets.UTF_8), AgentTelemetry.class);
                } catch (RuntimeException ignored) {
                }
            }
            if (hbInstant != null || telemetry != null) {
                result.put(ids.get(i), new LiveMachineOverlay(hbInstant != null, hbInstant, telemetry));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    // ---- Global Control-Plane Settings Cache ----

    public Boolean getGlobalTelemetryEnabled() {
        if (!isAvailable()) return null;
        var raw = valkey.getString(key("cfg:telemetry.enabled"));
        if (raw == null || raw.isBlank()) {
            cacheMisses.incrementAndGet();
            return null;
        }
        cacheHits.incrementAndGet();
        return !"false".equalsIgnoreCase(raw.trim());
    }

    public void putGlobalTelemetryEnabled(boolean enabled) {
        if (!isAvailable()) return;
        valkey.setStringEx(key("cfg:telemetry.enabled"), Boolean.toString(enabled), GLOBAL_SETTING_TTL_SECONDS);
    }

    // ---- Cross-Replica 5-Minute Telemetry Trend Bucket Lock ----

    /**
     * Claim the 5-minute downsampled history write slot across all Center
     * replicas. When Valkey is unavailable, returns {@code true} so local
     * in-memory deduplication + PostgreSQL {@code ON CONFLICT DO NOTHING} takes over.
     */
    public boolean claimTelemetryHistoryBucket(String machineId, long bucketEpochSeconds) {
        if (!isAvailable() || machineId == null || machineId.isBlank()) return true;
        var lockKey = key("tel:bkt:" + machineId.trim() + ":" + bucketEpochSeconds);
        if (!valkey.isAvailable()) return true;
        var reply = valkey.execute(ValkeyRespClient.cmd(
                "SET", lockKey, "1", "NX", "EX", Integer.toString(TELEMETRY_BUCKET_LOCK_TTL_SECONDS)));
        if (!valkey.isHealthy()) {
            // Circuit tripped mid-command; let PostgreSQL ON CONFLICT DO NOTHING handle it safely.
            return true;
        }
        return reply != null && "OK".equalsIgnoreCase(reply instanceof byte[] b
                ? new String(b, StandardCharsets.UTF_8) : reply.toString());
    }

    // ---- Epoch-Fenced MCP & OAuth Token Read-Through Cache ----

    public McpPrincipal getCachedTokenPrincipal(String kind, String tokenSha256) {
        if (!isAvailable() || kind == null || tokenSha256 == null || tokenSha256.isBlank()) return null;
        var epochKey = key("auth:epoch");
        var tokKey = key("auth:tok:" + kind + ":" + tokenSha256);
        var replies = valkey.executePipeline(List.of(
                ValkeyRespClient.cmd("GET", epochKey),
                ValkeyRespClient.cmd("GET", tokKey)));
        if (replies == null || replies.size() < 2 || replies.get(1) == null) {
            cacheMisses.incrementAndGet();
            return null;
        }
        long currentEpoch = parseEpoch(replies.get(0));
        byte[] raw = replies.get(1) instanceof byte[] b ? b
                : replies.get(1).toString().getBytes(StandardCharsets.UTF_8);
        try {
            var cached = JsonCodec.read(raw, CachedTokenPrincipal.class);
            if (cached.epoch() != currentEpoch) {
                valkey.del(tokKey);
                cacheMisses.incrementAndGet();
                return null;
            }
            if (cached.expiresAt() != null && !Instant.now().isBefore(cached.expiresAt())) {
                valkey.del(tokKey);
                cacheMisses.incrementAndGet();
                return null;
            }
            cacheHits.incrementAndGet();
            return new McpPrincipal(
                    cached.principalId(),
                    cached.tokenId(),
                    cached.displayName(),
                    cached.scopes() == null ? Set.of("mcp:read") : cached.scopes(),
                    cached.configuredToken(),
                    cached.expiresAt());
        } catch (RuntimeException corrupted) {
            valkey.del(tokKey);
            cacheMisses.incrementAndGet();
            return null;
        }
    }

    public void putCachedTokenPrincipal(String kind, String tokenSha256, McpPrincipal principal) {
        if (!isAvailable() || kind == null || tokenSha256 == null || tokenSha256.isBlank() || principal == null) {
            return;
        }
        int ttl = TOKEN_CACHE_TTL_SECONDS;
        if (principal.expiresAt() != null) {
            long remaining = principal.expiresAt().getEpochSecond() - Instant.now().getEpochSecond();
            if (remaining <= 1L) return;
            ttl = (int) Math.min(TOKEN_CACHE_TTL_SECONDS, remaining);
        }
        var epochRaw = valkey.execute(ValkeyRespClient.cmd("GET", key("auth:epoch")));
        if (!valkey.isHealthy()) return;
        long currentEpoch = parseEpoch(epochRaw);
        var cached = new CachedTokenPrincipal(
                currentEpoch,
                principal.principalId(),
                principal.tokenId(),
                principal.displayName(),
                principal.scopes(),
                principal.configuredToken(),
                principal.expiresAt());
        valkey.setEx(key("auth:tok:" + kind + ":" + tokenSha256), JsonCodec.write(cached), ttl);
    }

    /**
     * Atomically invalidate all cached MCP and OAuth tokens across every Center
     * replica in O(1) when any token or OAuth client is revoked.
     */
    public void bumpAuthEpoch() {
        if (!isAvailable()) return;
        valkey.execute(ValkeyRespClient.cmd("INCR", key("auth:epoch")));
    }

    private static long parseEpoch(Object raw) {
        if (raw == null) return 0L;
        var text = raw instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : raw.toString();
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    public record LiveMachineOverlay(
            boolean leasePresent,
            Instant lastSeenAt,
            AgentTelemetry telemetry) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CachedAgentAuth(
            @JsonProperty("token_hash") String tokenHash,
            @JsonProperty("name") String name,
            @JsonProperty("host_id") String hostId,
            @JsonProperty("hostname") String hostname,
            @JsonProperty("os") String os,
            @JsonProperty("arch") String arch,
            @JsonProperty("version") String version,
            @JsonProperty("default_cwd") String defaultCwd,
            @JsonProperty("capabilities_json") String capabilitiesJson,
            @JsonProperty("runtime_json") String runtimeJson,
            @JsonProperty("config_generation") long configGeneration,
            @JsonProperty("runtime_config_json") String runtimeConfigJson,
            @JsonProperty("last_pg_checkpoint_epoch_sec") long lastPgCheckpointEpochSec) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CachedTokenPrincipal(
            @JsonProperty("epoch") long epoch,
            @JsonProperty("principal_id") String principalId,
            @JsonProperty("token_id") String tokenId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("scopes") Set<String> scopes,
            @JsonProperty("configured_token") boolean configuredToken,
            @JsonProperty("expires_at") Instant expiresAt) {
    }
}
