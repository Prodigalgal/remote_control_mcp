package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Admin-authenticated, low-cardinality Prometheus snapshot. */
@RestController
public final class MetricsController {
    private static final MediaType PROMETHEUS = MediaType.parseMediaType("text/plain; version=0.0.4; charset=utf-8");

    private final CenterTokenConfig tokens;
    private final AgentRegistry agents;
    private final TaskService tasks;
    private final UpgradeService upgrades;
    private final AuditService audit;
    private final CenterAsyncExecutor async;
    private final ArtifactTransferService transfers;
    private final ValkeyRespClient valkey;
    private final ValkeyAgentLiveStateStore liveState;
    private final ValkeyTaskOutputBuffer outputBuffer;
    private final AgentWakeRegistry wakes;

    public MetricsController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                             UpgradeService upgrades, AuditService audit, CenterAsyncExecutor async) {
        this(tokens, agents, tasks, upgrades, audit, async, null);
    }

    public MetricsController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                             UpgradeService upgrades, AuditService audit, CenterAsyncExecutor async,
                             ArtifactTransferService transfers) {
        this(tokens, agents, tasks, upgrades, audit, async, transfers, null, null, null, null);
    }

    @Autowired
    public MetricsController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                             UpgradeService upgrades, AuditService audit, CenterAsyncExecutor async,
                             ObjectProvider<ArtifactTransferService> transferProvider,
                             ObjectProvider<ValkeyRespClient> valkeyProvider,
                             ObjectProvider<ValkeyAgentLiveStateStore> liveStateProvider,
                             ObjectProvider<ValkeyTaskOutputBuffer> outputBufferProvider,
                             ObjectProvider<AgentWakeRegistry> wakeProvider) {
        this(tokens, agents, tasks, upgrades, audit, async,
                transferProvider == null ? null : transferProvider.getIfAvailable(),
                valkeyProvider == null ? null : valkeyProvider.getIfAvailable(),
                liveStateProvider == null ? null : liveStateProvider.getIfAvailable(),
                outputBufferProvider == null ? null : outputBufferProvider.getIfAvailable(),
                wakeProvider == null ? null : wakeProvider.getIfAvailable());
    }

    MetricsController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                      UpgradeService upgrades, AuditService audit, CenterAsyncExecutor async,
                      ArtifactTransferService transfers, ValkeyRespClient valkey,
                      ValkeyAgentLiveStateStore liveState, ValkeyTaskOutputBuffer outputBuffer) {
        this(tokens, agents, tasks, upgrades, audit, async, transfers, valkey, liveState, outputBuffer, null);
    }

    MetricsController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                      UpgradeService upgrades, AuditService audit, CenterAsyncExecutor async,
                      ArtifactTransferService transfers, ValkeyRespClient valkey,
                      ValkeyAgentLiveStateStore liveState, ValkeyTaskOutputBuffer outputBuffer,
                      AgentWakeRegistry wakes) {
        this.tokens = tokens;
        this.agents = agents;
        this.tasks = tasks;
        this.upgrades = upgrades;
        this.audit = audit;
        this.async = async;
        this.transfers = transfers;
        this.valkey = valkey;
        this.liveState = liveState;
        this.outputBuffer = outputBuffer;
        this.wakes = wakes;
    }

    @GetMapping(value = "/metrics", produces = "text/plain")
    public CompletableFuture<ResponseEntity<String>> metrics(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!tokens.acceptsAdmin(bearerValue(authorization))) {
            return CompletableFuture.completedFuture(ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header("WWW-Authenticate", "Bearer")
                    .contentType(PROMETHEUS)
                    .body("# invalid admin credentials\n"));
        }
        return async.submit(() -> ResponseEntity.ok()
                .contentType(PROMETHEUS)
                .header("Cache-Control", "no-store")
                .body(snapshot()));
    }

    private String snapshot() {
        var now = Instant.now();
        var builder = new StringBuilder(4096);
        var machines = agents.listAllMachines(now);
        var machinesTotal = machines.size();
        var machinesOnline = machines.stream().filter(MachineView::online).count();
        line(builder, "remote_control_mcp_machines_total", "Registered machines.", "gauge", machinesTotal);
        line(builder, "remote_control_mcp_machines_online", "Online machines according to the heartbeat window.", "gauge", machinesOnline);
        lineDouble(builder, "remote_control_mcp_machines_online_ratio",
                "Ratio of registered machines with a fresh heartbeat.",
                machinesTotal <= 0 ? 0.0 : (double) machinesOnline / machinesTotal);
        if (wakes != null) {
            line(builder, "remote_control_mcp_center_websocket_sessions",
                    "Live Agent WebSocket wake sessions currently held by this Center replica.",
                    "gauge", wakes.activeSessionCount());
            line(builder, "remote_control_mcp_center_websocket_machines",
                    "Distinct machines with a live Agent WebSocket wake session on this Center replica.",
                    "gauge", wakes.activeMachineCount());
        }
        appendAgentTelemetryMetrics(builder, machines);
        builder.append("# HELP remote_control_mcp_tasks_total Persisted tasks by status.\n");
        builder.append("# TYPE remote_control_mcp_tasks_total gauge\n");
        tasks.statusCounts().entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> builder.append("remote_control_mcp_tasks_total{status=\"")
                        .append(escapeLabel(entry.getKey())).append("\"} ").append(entry.getValue()).append('\n'));
        line(builder, "remote_control_mcp_task_output_bytes_total", "Persisted task output bytes.", "counter", tasks.outputBytesTotal());
        var taskSlo = tasks.sloMetrics(now);
        line(builder, "remote_control_mcp_tasks_queue_depth", "Queued tasks awaiting an Agent slot.", "gauge", taskSlo.queued());
        line(builder, "remote_control_mcp_tasks_active", "Tasks currently dispatched, running or awaiting cancellation.", "gauge", taskSlo.active());
        line(builder, "remote_control_mcp_tasks_terminal", "Tasks in a terminal state.", "gauge", taskSlo.terminal());
        line(builder, "remote_control_mcp_tasks_oldest_queued_age_seconds", "Age of the oldest queued task.", "gauge", taskSlo.oldestQueuedAgeSeconds());
        line(builder, "remote_control_mcp_tasks_expired_leases", "Active tasks whose lease is past its deadline.", "gauge", taskSlo.expiredLeases());
        lineDouble(builder, "remote_control_mcp_tasks_success_ratio", "Completed tasks divided by terminal tasks.", ratio(taskSlo.completed(), taskSlo.terminal()));
        lineDouble(builder, "remote_control_mcp_tasks_failure_ratio", "Failed tasks divided by terminal tasks.", ratio(taskSlo.failed(), taskSlo.terminal()));
        lineDouble(builder, "remote_control_mcp_tasks_canceled_ratio", "Canceled tasks divided by terminal tasks.", ratio(taskSlo.canceled(), taskSlo.terminal()));
        line(builder, "remote_control_mcp_task_progress_updates_total", "Accepted bounded task progress snapshots.", "counter", tasks.progressUpdates());
        line(builder, "remote_control_mcp_task_progress_rejected_total", "Rejected task progress snapshots (attempt or validation fence).", "counter", tasks.progressRejected());
        line(builder, "remote_control_mcp_artifacts_total", "Persisted task artifact objects.", "gauge", taskSlo.artifactObjects());
        line(builder, "remote_control_mcp_artifact_bytes", "Bytes represented by persisted task artifact metadata.", "gauge", taskSlo.artifactBytes());
        if (transfers != null) {
            var transfer = transfers.transferMetrics();
            line(builder, "remote_control_mcp_file_transfers_active", "File transfers currently pending, ready or delivering.", "gauge", transfer.active());
            line(builder, "remote_control_mcp_file_transfers_delivered", "File transfers in delivered state.", "gauge", transfer.delivered());
            line(builder, "remote_control_mcp_file_transfers_failed", "File transfers in failed state.", "gauge", transfer.failed());
            line(builder, "remote_control_mcp_file_transfers_canceled", "File transfers in canceled state.", "gauge", transfer.canceled());
            line(builder, "remote_control_mcp_file_transfer_bytes_transferred", "Bytes currently recorded as transferred.", "gauge", transfer.bytesTransferred());
            line(builder, "remote_control_mcp_file_transfer_expected_bytes", "Bytes declared by file transfer metadata.", "gauge", transfer.expectedBytes());
            lineDouble(builder, "remote_control_mcp_file_transfer_average_duration_seconds", "Average terminal file transfer duration.", transfer.averageDurationSeconds());
            lineDouble(builder, "remote_control_mcp_file_transfer_max_duration_seconds", "Maximum terminal file transfer duration.", transfer.maxDurationSeconds());
            line(builder, "remote_control_mcp_file_transfer_resume_count", "Resumable transfer resumes observed by this Center process.", "counter", transfer.resumeCount());
            line(builder, "remote_control_mcp_file_transfer_partial_spool_bytes", "Bytes currently retained in resumable Center partial spools.", "gauge", transfer.partialSpoolBytes());
            line(builder, "remote_control_mcp_file_transfer_gc_bytes_total", "Artifact bytes reclaimed by explicit GC in this Center process.", "counter", tasks.artifactGcBytes());
        }
        builder.append("# HELP remote_control_mcp_upgrades_total Upgrade campaigns by status.\n");
        builder.append("# TYPE remote_control_mcp_upgrades_total gauge\n");
        var upgradeCounts = upgrades.statusCounts();
        upgradeCounts.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> builder.append("remote_control_mcp_upgrades_total{status=\"")
                        .append(escapeLabel(entry.getKey())).append("\"} ").append(entry.getValue()).append('\n'));
        var upgradeTerminal = upgradeCounts.getOrDefault("completed", 0L)
                + upgradeCounts.getOrDefault("failed", 0L)
                + upgradeCounts.getOrDefault("canceled", 0L);
        lineDouble(builder, "remote_control_mcp_upgrades_failure_ratio", "Failed upgrade campaigns divided by terminal campaigns.",
                ratio(upgradeCounts.getOrDefault("failed", 0L), upgradeTerminal));
        if (audit != null) {
            line(builder, "remote_control_mcp_audit_queue_depth", "Events waiting for the asynchronous audit writer.", "gauge", audit.queueDepth());
            line(builder, "remote_control_mcp_audit_events_dropped_total", "Audit events dropped at the bounded queue boundary.", "counter", audit.droppedEvents());
            line(builder, "remote_control_mcp_audit_persist_failures_total", "Audit event persistence failures.", "counter", audit.persistFailures());
        }
        if (valkey != null) {
            line(builder, "remote_control_mcp_valkey_enabled", "1 when the Valkey pure-memory hot-state tier is configured.", "gauge", valkey.isEnabled() ? 1L : 0L);
            line(builder, "remote_control_mcp_valkey_up", "1 when the Valkey hot-state tier is healthy and circuit is closed.", "gauge", valkey.isHealthy() ? 1L : 0L);
            line(builder, "remote_control_mcp_valkey_operations_total", "Total RESP commands sent to Valkey.", "counter", valkey.operationsTotal());
            line(builder, "remote_control_mcp_valkey_errors_total", "Total Valkey socket or protocol errors.", "counter", valkey.errorsTotal());
            line(builder, "remote_control_mcp_valkey_fallbacks_total", "Total operations transparently fallen back to PostgreSQL.", "counter", valkey.fallbacksTotal());
            line(builder, "remote_control_mcp_valkey_pubsub_received_total", "Total cross-replica Pub/Sub messages delivered via Valkey.", "counter", valkey.pubSubReceivedTotal());
        }
        if (liveState != null) {
            line(builder, "remote_control_mcp_valkey_cache_hits_total", "Valkey Tier 1 auth and setting cache hits.", "counter", liveState.cacheHits());
            line(builder, "remote_control_mcp_valkey_cache_misses_total", "Valkey Tier 1 auth and setting cache misses.", "counter", liveState.cacheMisses());
        }
        if (outputBuffer != null) {
            line(builder, "remote_control_mcp_valkey_output_chunks_buffered_total", "Streaming task output chunks buffered in Valkey memory.", "counter", outputBuffer.chunksBuffered());
            line(builder, "remote_control_mcp_valkey_output_bytes_buffered_total", "Streaming task output bytes buffered in Valkey memory.", "counter", outputBuffer.bytesBuffered());
            line(builder, "remote_control_mcp_valkey_output_terminal_flushes_total", "Consolidated task output flushes from Valkey to PostgreSQL.", "counter", outputBuffer.terminalFlushes());
        }
        return builder.toString();
    }

    private static void appendAgentTelemetryMetrics(StringBuilder builder, List<MachineView> machines) {
        var telemetried = machines.stream()
                .filter(machine -> machine.online() && machine.telemetry() != null)
                .toList();
        if (telemetried.isEmpty()) return;

        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_rss_bytes",
                "Resident set size (physical memory) of the Agent process in bytes.",
                "gauge", AgentTelemetry::agentRssBytes);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_heap_used_bytes",
                "Live heap bytes currently in use inside the Agent process.",
                "gauge", AgentTelemetry::agentHeapUsedBytes);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_heap_committed_bytes",
                "Committed/reserved heap bytes reported by the Agent runtime.",
                "gauge", AgentTelemetry::agentHeapCommittedBytes);
        appendMachineDoubleMetric(builder, telemetried,
                "remote_control_mcp_agent_cpu_percent",
                "Recent CPU utilization percentage of the Agent process.",
                AgentTelemetry::agentCpuPercent);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_threads",
                "Live OS thread count of the Agent process.",
                "gauge", t -> t.agentThreads() == null ? null : t.agentThreads().longValue());
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_poll_rtt_ms",
                "Latest non-blocking HTTPS heartbeat poll round-trip time in milliseconds.",
                "gauge", t -> t.pollRttMs() == null ? null : t.pollRttMs().longValue());
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_gc_count",
                "Cumulative garbage collection count inside the Agent process.",
                "counter", AgentTelemetry::gcCount);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_gc_time_ms",
                "Cumulative garbage collection pause time in milliseconds inside the Agent process.",
                "counter", AgentTelemetry::gcTimeMs);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_agent_wake_websocket",
                "1 when the Agent is actively connected over WebSocket wake, 0 when falling back to long-poll.",
                "gauge", t -> t.wakeTransport() == null ? null
                        : ("websocket".equalsIgnoreCase(t.wakeTransport()) ? 1L : 0L));
        appendMachineDoubleMetric(builder, telemetried,
                "remote_control_mcp_host_cpu_percent",
                "Recent host-wide CPU utilization percentage.",
                AgentTelemetry::cpuPercent);
        appendMachineDoubleMetric(builder, telemetried,
                "remote_control_mcp_host_load_1m",
                "Host 1-minute system load average.",
                AgentTelemetry::hostLoad1m);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_host_memory_used_bytes",
                "Host memory currently used in bytes.",
                "gauge", AgentTelemetry::memoryUsedBytes);
        appendMachineLongMetric(builder, telemetried,
                "remote_control_mcp_host_memory_total_bytes",
                "Total physical host memory in bytes.",
                "gauge", AgentTelemetry::memoryTotalBytes);
    }

    private static void appendMachineLongMetric(StringBuilder builder, List<MachineView> machines,
                                                String name, String help, String type,
                                                Function<AgentTelemetry, Long> extractor) {
        var emittedHeader = false;
        for (var machine : machines) {
            var value = extractor.apply(machine.telemetry());
            if (value == null) continue;
            if (!emittedHeader) {
                builder.append("# HELP ").append(name).append(' ').append(help).append('\n');
                builder.append("# TYPE ").append(name).append(' ').append(type).append('\n');
                emittedHeader = true;
            }
            appendMachineLabels(builder, name, machine).append(' ').append(value).append('\n');
        }
    }

    private static void appendMachineDoubleMetric(StringBuilder builder, List<MachineView> machines,
                                                  String name, String help,
                                                  Function<AgentTelemetry, Double> extractor) {
        var emittedHeader = false;
        for (var machine : machines) {
            var value = extractor.apply(machine.telemetry());
            if (value == null || !Double.isFinite(value)) continue;
            if (!emittedHeader) {
                builder.append("# HELP ").append(name).append(' ').append(help).append('\n');
                builder.append("# TYPE ").append(name).append(" gauge\n");
                emittedHeader = true;
            }
            appendMachineLabels(builder, name, machine).append(' ').append(value).append('\n');
        }
    }

    private static StringBuilder appendMachineLabels(StringBuilder builder, String name, MachineView machine) {
        return builder.append(name)
                .append("{machine=\"").append(escapeLabel(machine.name()))
                .append("\",os=\"").append(escapeLabel(machine.os()))
                .append("\",arch=\"").append(escapeLabel(machine.arch()))
                .append("\"}");
    }

    private static void line(StringBuilder builder, String name, String help, String type, long value) {
        builder.append("# HELP ").append(name).append(' ').append(help).append('\n');
        builder.append("# TYPE ").append(name).append(' ').append(type).append('\n');
        builder.append(name).append(' ').append(value).append('\n');
    }

    private static void lineDouble(StringBuilder builder, String name, String help, double value) {
        builder.append("# HELP ").append(name).append(' ').append(help).append('\n');
        builder.append("# TYPE ").append(name).append(" gauge\n");
        builder.append(name).append(' ').append(Double.isFinite(value) ? value : 0.0).append('\n');
    }

    private static double ratio(long numerator, long denominator) {
        return denominator <= 0 ? 0.0 : Math.max(0.0, Math.min(1.0, (double) numerator / denominator));
    }

    private static String escapeLabel(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String bearerValue(String authorization) {
        if (authorization == null) return "";
        var parts = authorization.trim().split("\\s+", 2);
        return parts.length == 2 && "Bearer".equalsIgnoreCase(parts[0]) ? parts[1].trim() : "";
    }
}
