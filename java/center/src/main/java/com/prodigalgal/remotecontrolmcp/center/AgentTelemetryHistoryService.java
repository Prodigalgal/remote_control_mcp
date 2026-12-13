package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Downsampled 5-minute time-series telemetry history for fleet trend analysis.
 *
 * <p>Stores at most one compact row per Agent per 5-minute bucket (288 rows/day,
 * 48-hour retention) using an in-memory per-Agent bucket gate plus multi-replica
 * safe {@code ON CONFLICT DO NOTHING}, adding zero overhead to regular heartbeats.</p>
 */
@Service
public final class AgentTelemetryHistoryService {
    private static final Logger LOG = Logger.getLogger(AgentTelemetryHistoryService.class.getName());
    static final int BUCKET_SECONDS = 300;
    static final int DEFAULT_HOURS = 24;
    static final int MAX_HOURS = 48;
    private static final int MAX_MEMORY_POINTS = (MAX_HOURS * 3600) / BUCKET_SECONDS + 4;
    private static final long PRUNE_INTERVAL_SECONDS = 3600L;

    private final JdbcTemplate jdbc;
    private final ValkeyAgentLiveStateStore liveState;
    private final Map<String, Long> lastBucketByAgent = new ConcurrentHashMap<>();
    private final Map<String, ArrayDeque<TelemetryHistoryPoint>> memory = new ConcurrentHashMap<>();
    private final AtomicLong lastPruneEpochSeconds = new AtomicLong();

    @Autowired
    public AgentTelemetryHistoryService(ObjectProvider<JdbcTemplate> jdbcProvider,
                                        ObjectProvider<ValkeyAgentLiveStateStore> liveStateProvider) {
        this(jdbcProvider == null ? null : jdbcProvider.getIfAvailable(),
                liveStateProvider == null ? null : liveStateProvider.getIfAvailable());
    }

    public AgentTelemetryHistoryService(ObjectProvider<JdbcTemplate> jdbcProvider) {
        this(jdbcProvider == null ? null : jdbcProvider.getIfAvailable(), null);
    }

    AgentTelemetryHistoryService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    AgentTelemetryHistoryService(JdbcTemplate jdbc, ValkeyAgentLiveStateStore liveState) {
        this.jdbc = jdbc;
        this.liveState = liveState;
    }

    public void record(String machineId, AgentTelemetry telemetry) {
        if (machineId == null || machineId.isBlank() || telemetry == null) return;
        var id = machineId.trim();
        var sampledAt = telemetry.sampledAt() != null ? telemetry.sampledAt() : Instant.now();
        var bucketEpochSec = Math.floorDiv(sampledAt.getEpochSecond(), BUCKET_SECONDS) * BUCKET_SECONDS;
        var prev = lastBucketByAgent.get(id);
        if (prev != null && prev == bucketEpochSec) {
            return;
        }
        if (jdbc != null && liveState != null && !liveState.claimTelemetryHistoryBucket(id, bucketEpochSec)) {
            lastBucketByAgent.put(id, bucketEpochSec);
            return;
        }
        var bucketAt = Instant.ofEpochSecond(bucketEpochSec);
        var point = new TelemetryHistoryPoint(
                bucketAt,
                sampledAt,
                telemetry.cpuPercent(),
                telemetry.memoryUsedBytes(),
                telemetry.memoryTotalBytes(),
                telemetry.agentRssBytes(),
                telemetry.agentHeapUsedBytes(),
                telemetry.agentCpuPercent(),
                telemetry.agentThreads(),
                telemetry.hostLoad1m(),
                telemetry.pollRttMs(),
                telemetry.gcCount(),
                telemetry.gcTimeMs(),
                telemetry.wakeTransport());
        if (jdbc == null) {
            var queue = memory.computeIfAbsent(id, ignored -> new ArrayDeque<>());
            synchronized (queue) {
                var last = queue.peekLast();
                if (last != null && last.bucketAt().equals(bucketAt)) {
                    lastBucketByAgent.put(id, bucketEpochSec);
                    return;
                }
                queue.addLast(point);
                while (queue.size() > MAX_MEMORY_POINTS) {
                    queue.removeFirst();
                }
            }
            lastBucketByAgent.put(id, bucketEpochSec);
            return;
        }
        try {
            jdbc.update("""
                    INSERT INTO rcm_agent_telemetry_history (
                        agent_id, bucket_at, sampled_at, cpu_percent,
                        memory_used_bytes, memory_total_bytes,
                        agent_rss_bytes, agent_heap_used_bytes, agent_cpu_percent,
                        agent_threads, host_load_1m, poll_rtt_ms,
                        gc_count, gc_time_ms, wake_transport
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (agent_id, bucket_at) DO NOTHING
                    """,
                    id,
                    Timestamp.from(bucketAt),
                    Timestamp.from(sampledAt),
                    point.cpuPercent(),
                    point.memoryUsedBytes(),
                    point.memoryTotalBytes(),
                    point.agentRssBytes(),
                    point.agentHeapUsedBytes(),
                    point.agentCpuPercent(),
                    point.agentThreads(),
                    point.hostLoad1m(),
                    point.pollRttMs(),
                    point.gcCount(),
                    point.gcTimeMs(),
                    point.wakeTransport());
            lastBucketByAgent.put(id, bucketEpochSec);
            maybePruneJdbc(sampledAt);
        } catch (RuntimeException failure) {
            // Trend persistence is best-effort and must never fail an Agent heartbeat.
            LOG.log(Level.FINE, "failed to record downsampled telemetry bucket for " + id, failure);
        }
    }

    public TelemetryHistoryResponse history(String machineId, int requestedHours) {
        if (machineId == null || machineId.isBlank()) {
            throw new IllegalArgumentException("machineId is required");
        }
        var id = machineId.trim();
        var hours = Math.max(1, Math.min(MAX_HOURS, requestedHours <= 0 ? DEFAULT_HOURS : requestedHours));
        var cutoff = Instant.now().minus(Duration.ofHours(hours));
        if (jdbc == null) {
            var queue = memory.get(id);
            if (queue == null) {
                return new TelemetryHistoryResponse(id, hours, BUCKET_SECONDS, List.of());
            }
            var result = new ArrayList<TelemetryHistoryPoint>();
            synchronized (queue) {
                for (var point : queue) {
                    if (!point.bucketAt().isBefore(cutoff)) {
                        result.add(point);
                    }
                }
            }
            return new TelemetryHistoryResponse(id, hours, BUCKET_SECONDS, List.copyOf(result));
        }
        var points = jdbc.query("""
                SELECT bucket_at, sampled_at, cpu_percent,
                       memory_used_bytes, memory_total_bytes,
                       agent_rss_bytes, agent_heap_used_bytes, agent_cpu_percent,
                       agent_threads, host_load_1m, poll_rtt_ms,
                       gc_count, gc_time_ms, wake_transport
                  FROM rcm_agent_telemetry_history
                 WHERE agent_id = ? AND bucket_at >= ?
                 ORDER BY bucket_at ASC
                 LIMIT ?
                """, ps -> {
            ps.setString(1, id);
            ps.setTimestamp(2, Timestamp.from(cutoff));
            ps.setInt(3, MAX_MEMORY_POINTS);
        }, (rs, rowNum) -> new TelemetryHistoryPoint(
                rs.getTimestamp("bucket_at").toInstant(),
                rs.getTimestamp("sampled_at").toInstant(),
                nullableDouble(rs.getObject("cpu_percent")),
                nullableLong(rs.getObject("memory_used_bytes")),
                nullableLong(rs.getObject("memory_total_bytes")),
                nullableLong(rs.getObject("agent_rss_bytes")),
                nullableLong(rs.getObject("agent_heap_used_bytes")),
                nullableDouble(rs.getObject("agent_cpu_percent")),
                nullableInt(rs.getObject("agent_threads")),
                nullableDouble(rs.getObject("host_load_1m")),
                nullableInt(rs.getObject("poll_rtt_ms")),
                nullableLong(rs.getObject("gc_count")),
                nullableLong(rs.getObject("gc_time_ms")),
                rs.getString("wake_transport")));
        return new TelemetryHistoryResponse(id, hours, BUCKET_SECONDS, List.copyOf(points));
    }

    private void maybePruneJdbc(Instant now) {
        var nowSec = now.getEpochSecond();
        var prev = lastPruneEpochSeconds.get();
        if (nowSec - prev < PRUNE_INTERVAL_SECONDS) return;
        if (!lastPruneEpochSeconds.compareAndSet(prev, nowSec)) return;
        try {
            var cutoff = now.minus(Duration.ofHours(MAX_HOURS));
            jdbc.update("DELETE FROM rcm_agent_telemetry_history WHERE bucket_at < ?", Timestamp.from(cutoff));
        } catch (RuntimeException failure) {
            LOG.log(Level.FINE, "failed to prune expired telemetry history rows", failure);
        }
    }

    private static Double nullableDouble(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private static Long nullableLong(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    private static Integer nullableInt(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TelemetryHistoryPoint(
            @JsonProperty("bucket_at") Instant bucketAt,
            @JsonProperty("sampled_at") Instant sampledAt,
            @JsonProperty("cpu_percent") Double cpuPercent,
            @JsonProperty("memory_used_bytes") Long memoryUsedBytes,
            @JsonProperty("memory_total_bytes") Long memoryTotalBytes,
            @JsonProperty("agent_rss_bytes") Long agentRssBytes,
            @JsonProperty("agent_heap_used_bytes") Long agentHeapUsedBytes,
            @JsonProperty("agent_cpu_percent") Double agentCpuPercent,
            @JsonProperty("agent_threads") Integer agentThreads,
            @JsonProperty("host_load_1m") Double hostLoad1m,
            @JsonProperty("poll_rtt_ms") Integer pollRttMs,
            @JsonProperty("gc_count") Long gcCount,
            @JsonProperty("gc_time_ms") Long gcTimeMs,
            @JsonProperty("wake_transport") String wakeTransport) {
    }

    public record TelemetryHistoryResponse(
            @JsonProperty("machine_id") String machineId,
            @JsonProperty("hours") int hours,
            @JsonProperty("bucket_seconds") int bucketSeconds,
            @JsonProperty("points") List<TelemetryHistoryPoint> points) {
    }
}
