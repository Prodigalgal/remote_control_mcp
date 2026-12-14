package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import com.prodigalgal.remotecontrolmcp.protocol.SensitiveValueRedactor;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.beans.factory.ObjectProvider;

/** Small, versioned admin API consumed by the React console. */
@RestController
@RequestMapping("/api/v1/admin")
public final class AdminController {
    private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(AdminController.class.getName());
    private final CenterTokenConfig tokens;
    private final AgentRegistry agents;
    private final TaskService tasks;
    private final McpPrincipalService principals;
    private final ExecutionSessionService sessions;
    private final EnrollmentTokenService enrollments;
    private final UpgradeService upgrades;
    private final AgentConfigurationService configurations;
    private final CenterAsyncExecutor async;
    private final AgentWakeRegistry wakes;
    private final TaskChangeRegistry changes;
    private final ReleaseCatalogService releases;
    private final AuditService audit;
    private final McpQuotaService quota;
    private final ArtifactTransferService transfers;
    private final ReleaseManifestService manifests;
    private final GeminiOAuthClientService geminiOAuth;
    private final OAuthClientService oauthClients;
    private final McpOAuthService oauth;
    private final AgentTelemetryHistoryService telemetryHistory;

    @org.springframework.beans.factory.annotation.Autowired
    public AdminController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                           McpPrincipalService principals, ExecutionSessionService sessions,
                           EnrollmentTokenService enrollments, UpgradeService upgrades,
                           AgentConfigurationService configurations, CenterAsyncExecutor async,
                           ObjectProvider<AgentWakeRegistry> wakeProvider,
                           ObjectProvider<TaskChangeRegistry> changeProvider,
                           ObjectProvider<ReleaseCatalogService> releaseProvider,
                           ObjectProvider<AuditService> auditProvider,
                           ObjectProvider<McpQuotaService> quotaProvider,
                           ObjectProvider<ArtifactTransferService> transferProvider,
                           ObjectProvider<ReleaseManifestService> manifestProvider,
                           ObjectProvider<GeminiOAuthClientService> geminiOAuthProvider,
                           ObjectProvider<OAuthClientService> oauthClientProvider,
                           ObjectProvider<McpOAuthService> oauthProvider,
                           ObjectProvider<AgentTelemetryHistoryService> telemetryHistoryProvider) {
        this.tokens = tokens;
        this.agents = agents;
        this.tasks = tasks;
        this.principals = principals;
        this.sessions = sessions;
        this.enrollments = enrollments;
        this.upgrades = upgrades;
        this.configurations = configurations;
        this.async = async;
        this.wakes = wakeProvider == null ? null : wakeProvider.getIfAvailable();
        this.changes = changeProvider == null ? null : changeProvider.getIfAvailable();
        this.releases = releaseProvider == null ? null : releaseProvider.getIfAvailable();
        this.audit = auditProvider == null ? null : auditProvider.getIfAvailable();
        this.quota = quotaProvider == null ? null : quotaProvider.getIfAvailable();
        this.transfers = transferProvider == null ? null : transferProvider.getIfAvailable();
        this.manifests = manifestProvider == null ? null : manifestProvider.getIfAvailable();
        this.geminiOAuth = geminiOAuthProvider == null ? null : geminiOAuthProvider.getIfAvailable();
        this.oauthClients = oauthClientProvider == null ? null : oauthClientProvider.getIfAvailable();
        this.oauth = oauthProvider == null ? null : oauthProvider.getIfAvailable();
        this.telemetryHistory = telemetryHistoryProvider == null ? null : telemetryHistoryProvider.getIfAvailable();
    }

    /** Compatibility constructor used by focused tests without telemetry history. */
    AdminController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                    McpPrincipalService principals, ExecutionSessionService sessions,
                    EnrollmentTokenService enrollments, UpgradeService upgrades,
                    AgentConfigurationService configurations, CenterAsyncExecutor async,
                    ObjectProvider<AgentWakeRegistry> wakeProvider,
                    ObjectProvider<TaskChangeRegistry> changeProvider,
                    ObjectProvider<ReleaseCatalogService> releaseProvider,
                    ObjectProvider<AuditService> auditProvider,
                    ObjectProvider<McpQuotaService> quotaProvider,
                    ObjectProvider<ArtifactTransferService> transferProvider,
                    ObjectProvider<ReleaseManifestService> manifestProvider,
                    ObjectProvider<GeminiOAuthClientService> geminiOAuthProvider,
                    ObjectProvider<OAuthClientService> oauthClientProvider,
                    ObjectProvider<McpOAuthService> oauthProvider) {
        this(tokens, agents, tasks, principals, sessions, enrollments, upgrades, configurations, async,
                wakeProvider, changeProvider, releaseProvider, auditProvider, quotaProvider,
                transferProvider, manifestProvider, geminiOAuthProvider, oauthClientProvider, oauthProvider, null);
    }

    /** Compatibility constructor used by focused tests without generic OAuthClientService. */
    AdminController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                    McpPrincipalService principals, ExecutionSessionService sessions,
                    EnrollmentTokenService enrollments, UpgradeService upgrades,
                    AgentConfigurationService configurations, CenterAsyncExecutor async,
                    ObjectProvider<AgentWakeRegistry> wakeProvider,
                    ObjectProvider<TaskChangeRegistry> changeProvider,
                    ObjectProvider<ReleaseCatalogService> releaseProvider,
                    ObjectProvider<AuditService> auditProvider,
                    ObjectProvider<McpQuotaService> quotaProvider,
                    ObjectProvider<ArtifactTransferService> transferProvider,
                    ObjectProvider<ReleaseManifestService> manifestProvider,
                    ObjectProvider<GeminiOAuthClientService> geminiOAuthProvider,
                    ObjectProvider<McpOAuthService> oauthProvider) {
        this(tokens, agents, tasks, principals, sessions, enrollments, upgrades, configurations, async,
                wakeProvider, changeProvider, releaseProvider, auditProvider, quotaProvider,
                transferProvider, manifestProvider, geminiOAuthProvider, null, oauthProvider, null);
    }

    /** Construction overload used by focused controller tests. */
    AdminController(CenterTokenConfig tokens, AgentRegistry agents, TaskService tasks,
                    EnrollmentTokenService enrollments, UpgradeService upgrades,
                    AgentConfigurationService configurations, CenterAsyncExecutor async) {
        this(tokens, agents, tasks, null, null, enrollments, upgrades, configurations, async,
                null, null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * Long-polling control-plane changes. The response contains only an
     * opaque in-process sequence; callers re-fetch their bounded projections
     * after a change and never receive task output or credentials here.
     */
    @GetMapping("/events")
    public CompletableFuture<ResponseEntity<?>> events(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "0") long cursor,
            @RequestParam(value = "wait_ms", defaultValue = "25000") long waitMs) {
        return execute(() -> {
            authenticate(authorization);
            if (cursor < 0) throw new IllegalArgumentException("cursor must be non-negative");
            if (waitMs < 0 || waitMs > 25_000L) {
                throw new IllegalArgumentException("wait_ms must be between 0 and 25000");
            }
            if (changes == null) return noStore(Map.of("cursor", 0L, "changed", false));
            var observed = changes.version();
            if (cursor != observed || waitMs == 0) {
                return noStore(Map.of("cursor", observed, "changed", cursor != observed));
            }
            changes.awaitChange(observed, Duration.ofMillis(waitMs).toNanos());
            var next = changes.version();
            return noStore(Map.of("cursor", next, "changed", next != observed));
        });
    }

    private static ResponseEntity<Map<String, Object>> noStore(Map<String, Object> body) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }

    @GetMapping("/machines")
    public CompletableFuture<ResponseEntity<?>> machines(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                         @RequestParam(defaultValue = "0") int offset,
                                                         @RequestParam(defaultValue = "50") int limit) {
        return execute(() -> {
            authenticate(authorization);
            var globalTelemetry = configurations == null || configurations.globalTelemetryEnabled();
            var items = agents.listMachines(offset, limit, java.time.Instant.now()).stream()
                    .map(machine -> machine.withTelemetryEnabled(
                            globalTelemetry && (configurations == null || configurations.effectiveTelemetryEnabled(machine.id()))))
                    .toList();
            var total = agents.totalCount();
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    /** Update operator-owned semantic tags and description so AI can disambiguate machines. */
    @PutMapping("/machines/{machineId}/metadata")
    public CompletableFuture<ResponseEntity<?>> updateMachineMetadata(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String machineId,
            @RequestBody(required = false) UpdateMachineMetadataRequest request) {
        return execute(() -> {
            authenticate(authorization);
            var body = request == null ? new UpdateMachineMetadataRequest(java.util.List.of(), "") : request;
            var updated = agents.updateMachineMetadata(machineId, body.tags(), body.description());
            if (configurations != null) {
                updated = updated.withTelemetryEnabled(configurations.effectiveTelemetryEnabled(updated.id()));
            }
            if (audit != null) {
                audit.record("agent.metadata.update", "admin", updated.id(), null, "low", "accepted",
                        "tags=" + updated.tags().size() + ",description_len=" + updated.description().length());
            }
            return ResponseEntity.ok(updated);
        });
    }

    /** Bounded, redacted audit projection for the console; MCP never exposes this feed. */
    @GetMapping("/audit")
    public CompletableFuture<ResponseEntity<?>> audit(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(value = "event_type", required = false) String eventType,
            @RequestParam(value = "agent_id", required = false) String agentId,
            @RequestParam(value = "task_id", required = false) String taskId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit) {
        return execute(() -> {
            authenticate(authorization);
            var items = audit == null ? java.util.List.<AuditEventView>of()
                    : audit.list(eventType, agentId, taskId, offset, limit);
            var total = audit == null ? 0 : audit.count(eventType, agentId, taskId);
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    /** Explicit, bounded audit retention; never runs from a timer. */
    @PostMapping("/audit/gc")
    public CompletableFuture<ResponseEntity<?>> garbageCollectAudit(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "365") int retentionDays,
            @RequestParam(defaultValue = "500") int limit) {
        return execute(() -> {
            authenticate(authorization);
            var deleted = audit == null ? 0 : audit.purge(retentionDays, limit);
            if (audit != null) {
                audit.record("audit.gc", "admin", null, null, "medium", "accepted",
                        "deleted=" + deleted + ",retention_days=" + retentionDays);
            }
            return ResponseEntity.ok(Map.of("deleted", deleted, "retention_days", retentionDays, "limit", limit));
        });
    }

    @GetMapping("/tasks")
    public CompletableFuture<ResponseEntity<?>> taskList(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                         @RequestParam(defaultValue = "0") int offset,
                                                         @RequestParam(defaultValue = "50") int limit) {
        return execute(() -> {
            authenticate(authorization);
            var items = tasks.list(offset, limit);
            var total = tasks.totalCount();
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    @GetMapping("/tasks/{taskId}")
    public CompletableFuture<ResponseEntity<?>> task(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                     @PathVariable String taskId) {
        return execute(() -> {
            authenticate(authorization);
            return ResponseEntity.ok(tasks.find(taskId).map(TaskView::new).orElseThrow(() -> new IllegalArgumentException("task not found")));
        });
    }

    @GetMapping("/machines/{machineId}/config")
    public CompletableFuture<ResponseEntity<?>> machineConfig(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                               @PathVariable String machineId) {
        return execute(() -> {
            authenticate(authorization);
            agents.findMachine(machineId, java.time.Instant.now()).orElseThrow(() -> new IllegalArgumentException("machine not found"));
            var config = configurations.current(machineId);
            return ResponseEntity.ok(config == null ? com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate.defaults() : config);
        });
    }

    @PutMapping("/machines/{machineId}/config")
    public CompletableFuture<ResponseEntity<?>> updateMachineConfig(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                                     @PathVariable String machineId,
                                                                     @RequestBody(required = false) AgentConfigUpdateRequest request) {
        return execute(() -> {
            authenticate(authorization);
            agents.findMachine(machineId, java.time.Instant.now()).orElseThrow(() -> new IllegalArgumentException("machine not found"));
            var updated = configurations.update(machineId, request);
            // A WebSocket connection is only a wake-up accelerator; signal it
            // after the transaction commits so the Agent immediately fetches
            // the new generation over the authoritative HTTPS poll path.
            if (wakes != null) wakes.signal(machineId);
            signalChange();
            if (audit != null) audit.record("agent.config.update", "admin", machineId, null, "medium", "accepted",
                    "generation=" + updated.generation());
            return ResponseEntity.ok(updated);
        });
    }

    @PostMapping("/machines/{machineId}/config/rollback")
    public CompletableFuture<ResponseEntity<?>> rollbackMachineConfig(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String machineId) {
        return execute(() -> {
            authenticate(authorization);
            agents.findMachine(machineId, java.time.Instant.now()).orElseThrow(() -> new IllegalArgumentException("machine not found"));
            var rolledBack = configurations.rollback(machineId);
            if (wakes != null) wakes.signal(machineId);
            signalChange();
            if (audit != null) audit.record("agent.config.rollback", "admin", machineId, null, "medium", "accepted",
                    "generation=" + rolledBack.generation());
            return ResponseEntity.ok(rolledBack);
        });
    }

    @GetMapping("/machines/{machineId}/telemetry/history")
    public CompletableFuture<ResponseEntity<?>> machineTelemetryHistory(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String machineId,
            @RequestParam(defaultValue = "24") int hours) {
        return execute(() -> {
            authenticate(authorization);
            agents.findMachine(machineId, java.time.Instant.now())
                    .orElseThrow(() -> new IllegalArgumentException("machine not found"));
            if (telemetryHistory == null) {
                var clamped = Math.max(1, Math.min(AgentTelemetryHistoryService.MAX_HOURS,
                        hours <= 0 ? AgentTelemetryHistoryService.DEFAULT_HOURS : hours));
                return ResponseEntity.ok(new AgentTelemetryHistoryService.TelemetryHistoryResponse(
                        machineId, clamped, AgentTelemetryHistoryService.BUCKET_SECONDS, java.util.List.of()));
            }
            return ResponseEntity.ok(telemetryHistory.history(machineId, hours));
        });
    }

    @GetMapping("/telemetry/settings")
    public CompletableFuture<ResponseEntity<?>> telemetrySettings(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return execute(() -> {
            authenticate(authorization);
            var enabled = configurations == null || configurations.globalTelemetryEnabled();
            return ResponseEntity.ok(Map.of("enabled", enabled));
        });
    }

    @PutMapping("/telemetry/settings")
    public CompletableFuture<ResponseEntity<?>> updateTelemetrySettings(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) UpdateTelemetrySettingsRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (request == null || request.enabled() == null) {
                throw new IllegalArgumentException("enabled is required");
            }
            var enabled = configurations.setGlobalTelemetryEnabled(request.enabled());
            if (wakes != null) wakes.signalAll();
            signalChange();
            if (audit != null) {
                audit.record("telemetry.settings.update", "admin", null, null, "low", "accepted",
                        "global_telemetry_enabled=" + enabled);
            }
            return ResponseEntity.ok(Map.of("enabled", enabled));
        });
    }

    @GetMapping("/tasks/{taskId}/output")
    public CompletableFuture<ResponseEntity<?>> output(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                       @PathVariable String taskId,
                                                       @RequestParam(defaultValue = "0") long cursor,
                                                       @RequestParam(defaultValue = "16384") int limit,
                                                       @RequestParam(value = "wait_ms", defaultValue = "0") long waitMs,
                                                       @RequestParam(value = "change_seq", defaultValue = "-1") long changeSequence,
                                                       @RequestParam(value = "source_encoding", defaultValue = "auto") String sourceEncoding) {
        return execute(() -> {
            authenticate(authorization);
            if (cursor < 0) throw new IllegalArgumentException("cursor must be non-negative");
            if (limit < 1 || limit > 65536) throw new IllegalArgumentException("limit must be between 1 and 65536");
            if (waitMs < 0 || waitMs > 25_000L) throw new IllegalArgumentException("wait_ms must be between 0 and 25000");
            if (changeSequence < -1) throw new IllegalArgumentException("change_seq must be non-negative or -1");
            var encoding = TaskOutputText.validateEncoding(sourceEncoding);
            // Output chunks deliberately do not invalidate the global admin
            // feed. Subscribe to this task's existing wake path instead.
            var waitCursor = cursor;
            if (waitMs > 0) {
                var available = tasks.readTextOutput(taskId, cursor, limit, encoding);
                if (available.pendingBytes() > 0 && available.nextCursor() == cursor && !available.more())
                    waitCursor = Long.MAX_VALUE;
            }
            var task = tasks.waitForChange(taskId, waitCursor, changeSequence, Duration.ofMillis(waitMs));
            var page = tasks.readTextOutput(taskId, cursor, limit, encoding);
            var result = new LinkedHashMap<String, Object>();
            result.put("data_base64", Base64.getEncoder().encodeToString(page.raw()));
            result.put("text", page.text());
            result.put("encoding", "UTF-8");
            result.put("source_encoding", page.sourceEncoding());
            if (page.decodingError()) result.put("decoding_error", true);
            if (page.pendingBytes() > 0) result.put("pending_bytes", page.pendingBytes());
            result.put("cursor", page.cursor());
            result.put("next_cursor", page.nextCursor());
            result.put("more", page.more());
            result.put("task", task);
            return noStore(result);
        });
    }

    public CompletableFuture<ResponseEntity<?>> output(String authorization, String taskId, long cursor,
                                                       int limit, long waitMs, long changeSequence) {
        return output(authorization, taskId, cursor, limit, waitMs, changeSequence, "auto");
    }

    @GetMapping("/tasks/{taskId}/artifact")
    public CompletableFuture<ResponseEntity<?>> artifact(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                          @PathVariable String taskId) {
        return execute(() -> {
            authenticate(authorization);
            var artifact = tasks.readArtifact(taskId);
            if (artifact.isPresent()) {
                var value = artifact.get();
                MediaType mediaType;
                try {
                    mediaType = MediaType.parseMediaType(value.mimeType());
                } catch (IllegalArgumentException invalidMime) {
                    mediaType = MediaType.APPLICATION_OCTET_STREAM;
                }
                return ResponseEntity.ok()
                        .contentType(mediaType)
                        .contentLength(value.data().length)
                        .header("X-Artifact-SHA256", value.sha256())
                        .header("X-Content-Type-Options", "nosniff")
                        .header("Referrer-Policy", "no-referrer")
                        .header("Cache-Control", "private, no-store")
                        .body(value.data());
            }
            if (transfers == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
            var streamed = transfers.openForAdminTask(taskId);
            if (streamed.isEmpty()) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
            var value = streamed.get();
            var mediaType = safeMediaType(value.mimeType());
            StreamingResponseBody body = output -> {
                try (var input = value.body()) {
                    if (input == null) throw new IOException("artifact object is unavailable");
                    input.transferTo(output);
                }
            };
            var headers = new HttpHeaders();
            headers.setContentType(mediaType);
            headers.setContentLength(value.bytes());
            headers.setContentDisposition(ContentDisposition.attachment().filename(value.fileName()).build());
            headers.set("X-Artifact-SHA256", value.sha256());
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "no-referrer");
            headers.setCacheControl("private, no-store");
            return ResponseEntity.ok().headers(headers).body(body);
        });
    }

    private static MediaType safeMediaType(String value) {
        try {
            return value == null || value.isBlank() ? MediaType.APPLICATION_OCTET_STREAM
                    : MediaType.parseMediaType(value);
        } catch (IllegalArgumentException invalidMime) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    @PostMapping("/tasks")
    public CompletableFuture<ResponseEntity<?>> createTask(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                           @RequestBody AdminCreateTaskRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (request == null) throw new IllegalArgumentException("task request is required");
            var internal = request.toInternal();
            var machine = agents.findMachine(internal.machineId(), java.time.Instant.now())
                    .orElseThrow(() -> new IllegalArgumentException("machine not found"));
            var requestedCwd = request.cwd() == null ? "" : request.cwd().trim();
            var defaultCwd = machine.defaultCwd() == null ? "" : machine.defaultCwd().trim();
            var cwd = requestedCwd.isBlank() ? defaultCwd : requestedCwd;
            var original = internal.command();
            var normalizedCommand = new com.prodigalgal.remotecontrolmcp.protocol.TaskCommand(
                    "", original.kind(), original.requiredCapability(), original.command(), cwd,
                    original.env(), original.timeoutSeconds(), original.desktop(), original.createdAt(), original.contract(),
                    original.attempt(), original.fileTransfer());
            internal = new CreateTaskRequest(internal.machineId(), normalizedCommand, internal.idempotencyKey(),
                    internal.laneMode(), internal.sessionId(), internal.risk(),
                    internal.elevationRequired(), internal.origin());
            return ResponseEntity.status(HttpStatus.CREATED).body(tasks.create(internal, "console"));
        });
    }

    @PostMapping("/artifacts/gc")
    public CompletableFuture<ResponseEntity<?>> garbageCollectArtifacts(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "30") int retentionDays,
            @RequestParam(defaultValue = "7") int outputRetentionDays,
            @RequestParam(defaultValue = "100") int limit) {
        return execute(() -> {
            authenticate(authorization);
            if (limit < 1 || limit > 500) {
                throw new IllegalArgumentException("limit must be between 1 and 500");
            }
            var taskArtifacts = tasks.gcArtifacts(retentionDays, limit);
            var taskRetention = tasks.gcExpiredTasks(retentionDays, outputRetentionDays, limit);
            var fileArtifacts = transfers == null
                    ? new ArtifactTransferService.ArtifactGcResult(0, 0, 0, 0L, 0)
                    : transfers.gcExpiredArtifacts(limit);
            return ResponseEntity.ok(Map.of(
                    "task_artifacts", taskArtifacts,
                    "task_retention", taskRetention,
                    "file_artifacts", fileArtifacts,
                    "retention_days", retentionDays,
                    "output_retention_days", outputRetentionDays,
                    "limit", limit));
        });
    }

    /** Bounded first-class Artifact/Transfer projection for Console and support tooling. */
    @GetMapping("/artifacts")
    public CompletableFuture<ResponseEntity<?>> artifacts(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "") String principalId,
            @RequestParam(defaultValue = "") String machineId,
            @RequestParam(defaultValue = "") String sessionId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit) {
        return execute(() -> {
            authenticate(authorization);
            if (transfers == null) throw new IllegalStateException("artifact transfer service is unavailable");
            var items = transfers.listArtifacts(principalId, machineId, sessionId, offset, limit);
            var total = transfers.countArtifacts(principalId, machineId, sessionId);
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    @DeleteMapping("/artifacts/{artifactId}")
    public CompletableFuture<ResponseEntity<?>> deleteArtifact(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String artifactId,
            @RequestParam(defaultValue = "") String principalId) {
        return execute(() -> {
            authenticate(authorization);
            if (transfers == null) throw new IllegalStateException("artifact transfer service is unavailable");
            var deleted = transfers.deleteArtifact(artifactId, principalId);
            return deleted ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
        });
    }

    @PostMapping("/artifacts/{artifactId}/retention")
    public CompletableFuture<ResponseEntity<?>> extendArtifactRetention(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String artifactId,
            @RequestParam(defaultValue = "86400") long extensionSeconds,
            @RequestParam(defaultValue = "") String principalId,
            @RequestParam(defaultValue = "task-bound") String policy,
            @RequestParam(defaultValue = "false") boolean pinned) {
        return execute(() -> {
            authenticate(authorization);
            if (transfers == null) throw new IllegalStateException("artifact transfer service is unavailable");
            var extended = transfers.extendArtifactRetention(artifactId, principalId, Duration.ofSeconds(extensionSeconds), policy, pinned);
            return extended ? ResponseEntity.ok(Map.of("artifact_id", artifactId, "extended", true, "retention_policy", policy, "pinned", pinned))
                    : ResponseEntity.notFound().build();
        });
    }

    /** Issue one opaque user MCP token; plaintext is returned exactly once. */
    @PostMapping("/mcp-tokens")
    public CompletableFuture<ResponseEntity<?>> issueMcpToken(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) IssueMcpTokenRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (principals == null) throw new IllegalStateException("MCP principal service is unavailable");
            var body = request == null ? new IssueMcpTokenRequest("", "", null, java.util.Set.of(), java.util.Map.of()) : request;
            var issued = principals.issue(new McpPrincipalService.IssueRequest(body.principalId(), body.displayName(),
                    body.expiresInSeconds(), body.scopes(), body.machinePermissions()));
            signalChange();
            if (audit != null) audit.record("mcp-token.issue", "admin", null, null, "medium", "accepted",
                    "token_id=" + issued.tokenId() + ",principal_id=" + issued.principalId());
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                    "token_id", issued.tokenId(), "principal_id", issued.principalId(),
                    "display_name", issued.displayName(), "scopes", issued.scopes(),
                    "machine_permissions", issued.machinePermissions(),
                    "expires_at", issued.expiresAt() == null ? "" : issued.expiresAt(),
                    "token", issued.token()));
        });
    }

    @GetMapping("/mcp-tokens")
    public CompletableFuture<ResponseEntity<?>> mcpTokens(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit) {
        return execute(() -> {
            authenticate(authorization);
            if (principals == null) throw new IllegalStateException("MCP principal service is unavailable");
            var items = principals.list(offset, limit);
            var total = principals.count();
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    @PostMapping("/mcp-tokens/{tokenId}/revoke")
    public CompletableFuture<ResponseEntity<?>> revokeMcpToken(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String tokenId) {
        return execute(() -> {
            authenticate(authorization);
            if (principals == null) throw new IllegalStateException("MCP principal service is unavailable");
            var revoked = principals.revoke(tokenId);
            if (revoked) signalChange();
            if (audit != null) audit.record("mcp-token.revoke", "admin", null, null, "medium",
                    revoked ? "accepted" : "not_found", "token_id_present=" + (tokenId != null && !tokenId.isBlank()));
            return ResponseEntity.ok(Map.of("token_id", tokenId == null ? "" : tokenId, "revoked", revoked));
        });
    }

    /** Read current Gemini pre-registered OAuth client status without exposing any secret. */
    @GetMapping("/oauth/gemini")
    public CompletableFuture<ResponseEntity<?>> geminiOAuthStatus(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return execute(() -> {
            authenticate(authorization);
            if (geminiOAuth == null) throw new IllegalStateException("Gemini OAuth client service is unavailable");
            return noStore(geminiOAuthPayload(geminiOAuth.status(), null, false, false));
        });
    }

    /** Create or update the Console-managed Gemini OAuth client; plaintext secret is returned only when created or rotated. */
    @PostMapping("/oauth/gemini")
    public CompletableFuture<ResponseEntity<?>> configureGeminiOAuth(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) ConfigureGeminiOAuthRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (geminiOAuth == null) throw new IllegalStateException("Gemini OAuth client service is unavailable");
            var body = request == null ? new ConfigureGeminiOAuthRequest(java.util.List.of(), false) : request;
            var rotateSecret = Boolean.TRUE.equals(body.rotateSecret());
            var result = geminiOAuth.configure(body.redirectUris(), rotateSecret);
            signalChange();
            if (audit != null) {
                audit.record("oauth.gemini.configure", "admin", null, null, "medium", "accepted",
                        "client_id=" + result.status().clientId()
                                + ",redirect_count=" + result.status().redirectUris().size()
                                + ",created=" + result.created()
                                + ",secret_rotated=" + result.secretRotated());
            }
            var payload = geminiOAuthPayload(result.status(), result.clientSecret(), result.created(), result.secretRotated());
            var status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
            return ResponseEntity.status(status).header("Cache-Control", "no-store").body(payload);
        });
    }

    /** Disable the Console-managed Gemini OAuth client and revoke active Gemini OAuth tokens. */
    @DeleteMapping("/oauth/gemini")
    public CompletableFuture<ResponseEntity<?>> disableGeminiOAuth(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return execute(() -> {
            authenticate(authorization);
            if (geminiOAuth == null) throw new IllegalStateException("Gemini OAuth client service is unavailable");
            var disabledClientId = geminiOAuth.disable();
            if (disabledClientId.isPresent()) {
                if (oauth != null) oauth.revokeClientTokens(disabledClientId.get());
                signalChange();
            }
            if (audit != null) {
                audit.record("oauth.gemini.disable", "admin", null, null, "medium",
                        disabledClientId.isPresent() ? "accepted" : "not_found",
                        "client_id_present=" + disabledClientId.isPresent());
            }
            var payload = geminiOAuthPayload(geminiOAuth.status(), null, false, false);
            payload.put("disabled", disabledClientId.isPresent());
            return noStore(payload);
        });
    }

    private static Map<String, Object> geminiOAuthPayload(GeminiOAuthClientService.StatusView status,
                                                          String plaintextSecret,
                                                          boolean created,
                                                          boolean secretRotated) {
        var result = new LinkedHashMap<String, Object>();
        result.put("oauth_enabled", status.oauthEnabled());
        result.put("configured", status.configured());
        result.put("source", status.source());
        result.put("console_configured", status.consoleConfigured());
        result.put("env_configured", status.envConfigured());
        result.put("client_id", status.clientId());
        result.put("secret_hint", status.secretHint());
        result.put("redirect_uris", status.redirectUris());
        result.put("created_at", status.createdAt() == null ? "" : status.createdAt().toString());
        result.put("updated_at", status.updatedAt() == null ? "" : status.updatedAt().toString());
        result.put("env_client_id", status.envClientId());
        result.put("env_redirect_uris", status.envRedirectUris());
        result.put("issuer", status.issuer());
        result.put("mcp_url", status.mcpUrl());
        result.put("authorize_url", status.authorizeUrl());
        result.put("token_url", status.tokenUrl());
        result.put("scopes", status.scopes());
        if (plaintextSecret != null && !plaintextSecret.isEmpty()) {
            result.put("client_secret", plaintextSecret);
            result.put("created", created);
            result.put("secret_rotated", secretRotated);
        }
        return result;
    }

    /** List all vendor-agnostic OAuth clients (Console pre-registered, DCR, env) and runtime settings. */
    @GetMapping("/oauth/clients")
    public CompletableFuture<ResponseEntity<?>> listOAuthClients(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return execute(() -> {
            authenticate(authorization);
            if (oauthClients == null) throw new IllegalStateException("OAuth client service is unavailable");
            return noStore(oauthInventoryPayload(oauthClients.inventory()));
        });
    }

    /** Create a new Console-managed OAuth client (multi-account Gemini, custom web, or local PKCE). */
    @PostMapping("/oauth/clients")
    public CompletableFuture<ResponseEntity<?>> createOAuthClient(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) CreateOAuthClientRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (oauthClients == null) throw new IllegalStateException("OAuth client service is unavailable");
            var body = request == null ? new CreateOAuthClientRequest("", "confidential", java.util.List.of(), java.util.List.of(), "reuse") : request;
            var result = oauthClients.createConsoleClient(
                    body.displayName(), body.clientType(), body.redirectUris(),
                    body.extraFormOrigins(), body.refreshTokenPolicy());
            signalChange();
            if (audit != null) {
                audit.record("oauth.client.create", "admin", null, null, "medium", "accepted",
                        "client_id=" + result.client().clientId()
                                + ",type=" + result.client().clientType()
                                + ",redirect_count=" + result.client().redirectUris().size());
            }
            var payload = oauthClientPayload(result.client());
            if (result.clientSecret() != null && !result.clientSecret().isEmpty()) {
                payload.put("client_secret", result.clientSecret());
            }
            return ResponseEntity.status(HttpStatus.CREATED).header("Cache-Control", "no-store").body(payload);
        });
    }

    /** Update one OAuth client's name, callbacks, CSP origins, refresh policy, or enabled flag without rotating secret. */
    @PutMapping("/oauth/clients/{clientId}")
    public CompletableFuture<ResponseEntity<?>> updateOAuthClient(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String clientId,
            @RequestBody(required = false) UpdateOAuthClientRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (oauthClients == null) throw new IllegalStateException("OAuth client service is unavailable");
            var body = request == null ? new UpdateOAuthClientRequest(null, null, null, null, null) : request;
            var updated = oauthClients.updateClient(
                    clientId, body.displayName(), body.redirectUris(),
                    body.extraFormOrigins(), body.refreshTokenPolicy(), body.enabled());
            if (updated.tokensRevoked() && oauth != null) {
                oauth.revokeClientTokens(updated.client().clientId());
            }
            signalChange();
            if (audit != null) {
                audit.record("oauth.client.update", "admin", null, null, "medium", "accepted",
                        "client_id=" + updated.client().clientId()
                                + ",enabled=" + updated.client().enabled()
                                + ",redirect_count=" + updated.client().redirectUris().size());
            }
            return noStore(oauthClientPayload(updated.client()));
        });
    }

    /** Rotate client_secret for a single confidential OAuth client without impacting other clients. */
    @PostMapping("/oauth/clients/{clientId}/rotate-secret")
    public CompletableFuture<ResponseEntity<?>> rotateOAuthClientSecret(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String clientId) {
        return execute(() -> {
            authenticate(authorization);
            if (oauthClients == null) throw new IllegalStateException("OAuth client service is unavailable");
            var rotated = oauthClients.rotateSecret(clientId);
            signalChange();
            if (audit != null) {
                audit.record("oauth.client.rotate", "admin", null, null, "medium", "accepted",
                        "client_id=" + rotated.client().clientId());
            }
            var payload = oauthClientPayload(rotated.client());
            if (rotated.clientSecret() != null) {
                payload.put("client_secret", rotated.clientSecret());
            }
            return noStore(payload);
        });
    }

    /** Delete one OAuth client and revoke only that client's active OAuth tokens. */
    @DeleteMapping("/oauth/clients/{clientId}")
    public CompletableFuture<ResponseEntity<?>> deleteOAuthClient(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String clientId) {
        return execute(() -> {
            authenticate(authorization);
            if (oauthClients == null) throw new IllegalStateException("OAuth client service is unavailable");
            var deleted = oauthClients.deleteClient(clientId);
            if (deleted) {
                if (oauth != null) oauth.revokeClientTokens(clientId);
                signalChange();
            }
            if (audit != null) {
                audit.record("oauth.client.delete", "admin", null, null, "medium",
                        deleted ? "accepted" : "not_found", "client_id=" + clientId);
            }
            return noStore(Map.of("client_id", clientId, "deleted", deleted));
        });
    }

    /** Toggle dynamic client registration (RFC 7591 POST /oauth/register) without restarting Center. */
    @PutMapping("/oauth/settings")
    public CompletableFuture<ResponseEntity<?>> updateOAuthSettings(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) UpdateOAuthSettingsRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (oauthClients == null) throw new IllegalStateException("OAuth client service is unavailable");
            if (request == null || request.dcrEnabled() == null) {
                throw new IllegalArgumentException("dcr_enabled is required");
            }
            var enabled = oauthClients.setDcrEnabled(request.dcrEnabled());
            signalChange();
            if (audit != null) {
                audit.record("oauth.settings.update", "admin", null, null, "medium", "accepted",
                        "dcr_enabled=" + enabled);
            }
            return noStore(oauthInventoryPayload(oauthClients.inventory()));
        });
    }

    private static Map<String, Object> oauthInventoryPayload(OAuthClientService.InventoryView inventory) {
        var result = new LinkedHashMap<String, Object>();
        result.put("oauth_enabled", inventory.oauthEnabled());
        result.put("dcr_enabled", inventory.dcrEnabled());
        result.put("issuer", inventory.issuer());
        result.put("mcp_url", inventory.mcpUrl());
        result.put("authorize_url", inventory.authorizeUrl());
        result.put("token_url", inventory.tokenUrl());
        result.put("registration_url", inventory.registrationUrl());
        result.put("scopes", inventory.scopes());
        result.put("clients", inventory.clients().stream().map(AdminController::oauthClientPayload).toList());
        return result;
    }

    private static Map<String, Object> oauthClientPayload(OAuthClientService.ClientView client) {
        var result = new LinkedHashMap<String, Object>();
        result.put("client_id", client.clientId());
        result.put("display_name", client.displayName());
        result.put("client_type", client.clientType());
        result.put("registration_source", client.registrationSource());
        result.put("secret_hint", client.secretHint());
        result.put("redirect_uris", client.redirectUris());
        result.put("extra_form_origins", client.extraFormOrigins());
        result.put("refresh_token_policy", client.refreshTokenPolicy());
        result.put("enabled", client.enabled());
        result.put("created_at", client.createdAt() == null ? "" : client.createdAt().toString());
        result.put("updated_at", client.updatedAt() == null ? "" : client.updatedAt().toString());
        return result;
    }
    @GetMapping("/execution-sessions")
    public CompletableFuture<ResponseEntity<?>> executionSessions(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "") String principalId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit) {
        return execute(() -> {
            authenticate(authorization);
            if (sessions == null) throw new IllegalStateException("execution session service is unavailable");
            var items = sessions.list(principalId, offset, limit);
            var total = sessions.count(principalId);
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    /** Explicitly close one session; no background cleanup or timer is used. */
    @PostMapping("/execution-sessions/close")
    public CompletableFuture<ResponseEntity<?>> closeExecutionSession(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody(required = false) SessionCloseRequest request) {
        return execute(() -> {
            authenticate(authorization);
            if (sessions == null) throw new IllegalStateException("execution session service is unavailable");
            var body = request == null ? new SessionCloseRequest("", "") : request;
            var closed = sessions.close(new TaskOrigin(body.principalId(), "admin", "admin"), body.sessionId());
            if (closed) signalChange();
            return ResponseEntity.ok(Map.of("principal_id", body.principalId(), "session_id", body.sessionId(),
                    "closed", closed));
        });
    }

    /** Read a bounded principal quota projection for the Console. */
    @GetMapping("/quotas/{principalId}")
    public CompletableFuture<ResponseEntity<?>> quota(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String principalId) {
        return execute(() -> {
            authenticate(authorization);
            if (quota == null) throw new IllegalStateException("quota service is unavailable");
            return ResponseEntity.ok(quota.snapshot(principalId));
        });
    }


    @PostMapping("/tasks/{taskId}/cancel")
    public CompletableFuture<ResponseEntity<?>> cancelTask(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                           @PathVariable String taskId) {
        return execute(() -> {
            authenticate(authorization);
            var canceled = tasks.cancel(taskId);
            if (transfers != null && TaskStatus.CANCELED.equals(canceled.status())) {
                transfers.cancelForTask(canceled.id());
            }
            return ResponseEntity.ok(canceled);
        });
    }

    @GetMapping("/upgrades")
    public CompletableFuture<ResponseEntity<?>> upgrades(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                          @RequestParam(defaultValue = "0") int offset,
                                                          @RequestParam(defaultValue = "20") int limit) {
        return execute(() -> {
            authenticate(authorization);
            var items = upgrades.list(offset, limit);
            var total = upgrades.count();
            return ResponseEntity.ok(Map.of("items", items, "offset", offset, "limit", limit,
                    "total", total, "has_more", hasMore(offset, items.size(), total)));
        });
    }

    /**
     * List published Java Agent releases for the console selector.  Only
     * bounded metadata is returned; artifact URLs and checksums are resolved
     * again by UpgradeService when a campaign is created.
     */
    @GetMapping("/releases")
    public CompletableFuture<ResponseEntity<?>> releases(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "true") boolean includePrerelease,
            @RequestParam(defaultValue = "false") boolean refresh) {
        return execute(() -> {
            authenticate(authorization);
            if (releases == null) throw new IllegalStateException("release catalog is unavailable");
            return ResponseEntity.ok().header("Cache-Control", "no-store")
                    .body(releases.list(limit, includePrerelease, refresh));
        });
    }

    /**
     * Return the signed component plans available for one release.  This is a
     * bounded admin projection used by the Console's component selector; the
     * Agent offer still resolves/validates the immutable manifest at campaign
     * creation time, so a stale UI cannot inject an arbitrary download URL.
     */
    @GetMapping("/releases/{version}/components")
    public CompletableFuture<ResponseEntity<?>> releaseComponents(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String version) {
        return execute(() -> {
            authenticate(authorization);
            if (manifests == null) throw new IllegalStateException("release manifest service is unavailable");
            return ResponseEntity.ok().header("Cache-Control", "private, no-store")
                    .body(Map.of("version", version, "components", manifests.allComponents(version)));
        });
    }

    @PostMapping("/upgrades")
    public CompletableFuture<ResponseEntity<?>> createUpgrade(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                              @RequestBody(required = false) CreateUpgradeCampaignRequest request) {
        return execute(() -> {
            authenticate(authorization);
            return ResponseEntity.status(HttpStatus.CREATED).body(upgrades.create(request));
        });
    }

    @PostMapping("/upgrades/{campaignId}/{action}")
    public CompletableFuture<ResponseEntity<?>> controlUpgrade(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                               @PathVariable String campaignId,
                                                               @PathVariable String action) {
        return execute(() -> {
            authenticate(authorization);
            return ResponseEntity.ok(upgrades.control(campaignId, action));
        });
    }

    @PostMapping("/upgrades/{campaignId}/targets/{machineId}/retry")
    public CompletableFuture<ResponseEntity<?>> retryUpgradeTarget(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String campaignId,
            @PathVariable String machineId) {
        return execute(() -> {
            authenticate(authorization);
            var result = upgrades.retryTarget(campaignId, machineId);
            signalChange();
            return ResponseEntity.ok(result);
        });
    }

    @PostMapping("/enrollment-tokens")
    public CompletableFuture<ResponseEntity<?>> issueEnrollment(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                                @RequestBody(required = false) IssueEnrollmentRequest request) {
        return execute(() -> {
            authenticate(authorization);
            var body = request == null ? new IssueEnrollmentRequest("", null) : request;
            var seconds = body.expiresInSeconds() == null ? 24 * 60 * 60L : body.expiresInSeconds();
            var issued = enrollments.issue(body.requestedName(), Duration.ofSeconds(seconds));
            signalChange();
            if (audit != null) {
                // Never put the plaintext enrollment credential (or the
                // requested machine name) into audit storage.  The token is
                // returned once in the response and only its lifecycle event
                // is retained here.
                audit.record("enrollment.issue", "admin", null, null, "medium", "accepted",
                        "token_issued=true,expires_at=" + issued.expiresAt());
            }
            // The plaintext token is returned exactly once by this response;
            // database rows only contain the SHA-256 digest.
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                    "token_id", issued.tokenId(), "token", issued.token(),
                    "requested_name", issued.requestedName(), "expires_at", issued.expiresAt()));
        });
    }

    @PostMapping("/enrollment-tokens/{tokenId}/revoke")
    public CompletableFuture<ResponseEntity<?>> revokeEnrollment(@RequestHeader(value = "Authorization", required = false) String authorization,
                                                                 @PathVariable String tokenId) {
        return execute(() -> {
            authenticate(authorization);
            var revoked = enrollments.revoke(tokenId) > 0;
            if (revoked) signalChange();
            if (audit != null) {
                audit.record("enrollment.revoke", "admin", null, null, "medium",
                        revoked ? "accepted" : "not_found", "token_id_present=" + !tokenId.isBlank());
            }
            return ResponseEntity.ok(Map.of("token_id", tokenId, "revoked", revoked));
        });
    }

    private CompletableFuture<ResponseEntity<?>> execute(java.util.concurrent.Callable<ResponseEntity<?>> action) {
        return async.submit(action).exceptionally(failure -> error(unwrap(failure)));
    }

    private void signalChange() {
        if (changes != null) changes.signalGlobal();
    }

    private void authenticate(String authorization) {
        if (!tokens.acceptsAdmin(bearerValue(authorization))) {
            throw new SecurityException("invalid admin credentials");
        }
    }

    private static String bearerValue(String authorization) {
        if (authorization == null) return "";
        var parts = authorization.trim().split("\\s+", 2);
        return parts.length == 2 && "Bearer".equalsIgnoreCase(parts[0]) ? parts[1].trim() : "";
    }

    private static ResponseEntity<Map<String, String>> error(Throwable exception) {
        if (exception instanceof SecurityException) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", message(exception)));
        }
        if (exception instanceof IllegalArgumentException) {
            return ResponseEntity.badRequest().body(Map.of("error", message(exception)));
        }
        LOG.log(java.util.logging.Level.WARNING, "unexpected admin API error: " + message(exception), exception);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", "internal error"));
    }

    private static String message(Throwable exception) {
        var message = exception == null || exception.getMessage() == null || exception.getMessage().isBlank()
                ? "request failed" : exception.getMessage();
        return SensitiveValueRedactor.redact(message);
    }

    private static boolean hasMore(int offset, int size, int total) {
        return offset >= 0 && size > 0 && offset < total - size;
    }

    private static Throwable unwrap(Throwable failure) {
        if (failure instanceof CompletionException && failure.getCause() != null) {
            return unwrap(failure.getCause());
        }
        return failure;
    }

    public record IssueEnrollmentRequest(
            @JsonProperty("requested_name") String requestedName,
            @JsonProperty("expires_in_seconds") Long expiresInSeconds) {
    }

    public record IssueMcpTokenRequest(
            @JsonProperty("principal_id") String principalId,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("expires_in_seconds") Long expiresInSeconds,
            java.util.Set<String> scopes,
            @JsonProperty("machine_permissions") java.util.Map<String, java.util.Set<String>> machinePermissions) {
    }


    public record SessionCloseRequest(
            @JsonProperty("principal_id") String principalId,
            @JsonProperty("session_id") String sessionId) {
    }

    public record ConfigureGeminiOAuthRequest(
            @JsonProperty("redirect_uris") java.util.List<String> redirectUris,
            @JsonProperty("rotate_secret") Boolean rotateSecret) {
    }

    public record CreateOAuthClientRequest(
            @JsonProperty("display_name") String displayName,
            @JsonProperty("client_type") String clientType,
            @JsonProperty("redirect_uris") java.util.List<String> redirectUris,
            @JsonProperty("extra_form_origins") java.util.List<String> extraFormOrigins,
            @JsonProperty("refresh_token_policy") String refreshTokenPolicy) {
    }

    public record UpdateOAuthClientRequest(
            @JsonProperty("display_name") String displayName,
            @JsonProperty("redirect_uris") java.util.List<String> redirectUris,
            @JsonProperty("extra_form_origins") java.util.List<String> extraFormOrigins,
            @JsonProperty("refresh_token_policy") String refreshTokenPolicy,
            Boolean enabled) {
    }

    public record UpdateOAuthSettingsRequest(
            @JsonProperty("dcr_enabled") Boolean dcrEnabled) {
    }

    public record UpdateMachineMetadataRequest(
            @JsonProperty("tags") java.util.List<String> tags,
            @JsonProperty("description") String description) {
    }

    public record UpdateTelemetrySettingsRequest(
            @JsonProperty("enabled") Boolean enabled) {
    }
}
