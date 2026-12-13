package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessAsyncServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityValidator;
import io.modelcontextprotocol.spec.McpSchema;
import com.prodigalgal.remotecontrolmcp.protocol.ArtifactRequest;
import com.prodigalgal.remotecontrolmcp.protocol.ArtifactResponse;
import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.AgentMetadata;
import com.prodigalgal.remotecontrolmcp.protocol.AgentRuntimeDescriptor;
import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import com.prodigalgal.remotecontrolmcp.protocol.OutputRequest;
import com.prodigalgal.remotecontrolmcp.protocol.OutputResponse;
import com.prodigalgal.remotecontrolmcp.protocol.PollRequest;
import com.prodigalgal.remotecontrolmcp.protocol.PollResponse;
import com.prodigalgal.remotecontrolmcp.protocol.RegisterRequest;
import com.prodigalgal.remotecontrolmcp.protocol.RegisterResponse;
import com.prodigalgal.remotecontrolmcp.protocol.RuntimeEnvironment;
import com.prodigalgal.remotecontrolmcp.protocol.SensitiveValueRedactor;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import com.prodigalgal.remotecontrolmcp.protocol.TaskKind;
import com.prodigalgal.remotecontrolmcp.protocol.FileRequest;
import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import com.prodigalgal.remotecontrolmcp.protocol.TaskUpdateRequest;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradeArtifact;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradePlan;
import com.prodigalgal.remotecontrolmcp.protocol.UpgradeStatusRequest;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;

/** Streamable HTTP MCP endpoint with a deliberately bounded tool surface. */
@Configuration
@RegisterReflectionForBinding({McpConfiguration.MachinesCoreArgs.class, McpConfiguration.MachineInfoCoreArgs.class,
        McpConfiguration.CommandCoreArgs.class, McpConfiguration.DesktopCoreArgs.class,
        McpConfiguration.BrowserCoreArgs.class, McpConfiguration.TaskCancelCoreArgs.class,
        McpConfiguration.ArtifactFileCore.class, McpConfiguration.ArtifactPutCoreArgs.class,
        McpConfiguration.ArtifactGetCoreArgs.class, McpConfiguration.ArtifactReadCoreArgs.class,
        // accessors declared up front (otherwise initialize returns HTTP 500).
        McpSchema.JSONRPCRequest.class, McpSchema.JSONRPCResponse.class,
        McpSchema.JSONRPCResponse.JSONRPCError.class, McpSchema.JSONRPCNotification.class,
        McpSchema.InitializeRequest.class, McpSchema.InitializeResult.class,
        McpSchema.ClientCapabilities.class, McpSchema.Implementation.class,
        McpSchema.ServerCapabilities.class, McpSchema.ListToolsResult.class,
        McpSchema.CallToolRequest.class, McpSchema.CallToolResult.class,
        McpSchema.Tool.class, McpSchema.ToolAnnotations.class,
        McpSchema.Content.class, McpSchema.TextContent.class,
        McpSchema.ImageContent.class, McpSchema.AudioContent.class,
        McpSchema.EmbeddedResource.class, McpSchema.ResourceLink.class,
        McpSchema.Resource.class, McpSchema.ResourceContent.class,
        McpSchema.ResourceContents.class, McpSchema.TextResourceContents.class,
        McpSchema.BlobResourceContents.class, McpSchema.ReadResourceRequest.class,
        McpSchema.ReadResourceResult.class, McpSchema.ResourceTemplate.class,
        McpSchema.ListResourcesResult.class, McpSchema.ListResourceTemplatesResult.class,
        McpSchema.Prompt.class, McpSchema.PromptArgument.class, McpSchema.PromptMessage.class,
        McpSchema.GetPromptRequest.class, McpSchema.GetPromptResult.class,
        McpSchema.ListPromptsResult.class, McpSchema.Role.class, McpSchema.Annotations.class,
        McpSchema.Icon.class, McpSchema.PaginatedRequest.class,
        McpSchema.PaginatedResult.class,
        ArtifactRequest.class, ArtifactResponse.class, AgentMetadata.class, AgentRuntimeDescriptor.class,
        AgentTelemetry.class, com.prodigalgal.remotecontrolmcp.protocol.AgentUserContext.class,
        com.prodigalgal.remotecontrolmcp.protocol.ExecutionContract.class,
        com.prodigalgal.remotecontrolmcp.protocol.ExecutionContract.Budget.class,
        AgentConfigUpdate.class,
        OutputRequest.class, OutputResponse.class, PollRequest.class, PollResponse.class,
        RegisterRequest.class, RegisterResponse.class, TaskCommand.class,
        TaskCommand.DesktopAction.class, com.prodigalgal.remotecontrolmcp.protocol.FileTransferAction.class,
        FileRequest.class, AdminFilesController.OperationBody.class, AdminFilesController.DownloadBody.class,
        com.prodigalgal.remotecontrolmcp.protocol.FileTransferResponse.class, TaskUpdateRequest.class,
        com.prodigalgal.remotecontrolmcp.protocol.TaskProgressUpdate.class,
        UpgradeArtifact.class, UpgradePlan.class, UpgradeStatusRequest.class,
        com.prodigalgal.remotecontrolmcp.protocol.UpgradeComponentPlan.class,
        // Admin API projections/requests are also Java records.  They are
        // serialized outside the MCP handler (for example /machines and
        // /tasks), so Native Image must retain their record component
        // accessors as well.
        MachineView.class, TaskView.class, UpgradeCampaignView.class,
        UpgradeTargetView.class, AgentConfigUpdateRequest.class,
        CreateTaskRequest.class, AdminCreateTaskRequest.class, CreateUpgradeCampaignRequest.class,
        AuditEventView.class,
        AdminController.IssueEnrollmentRequest.class, AdminController.IssueMcpTokenRequest.class,
        AdminController.SessionCloseRequest.class, AdminController.UpdateMachineMetadataRequest.class,
        AdminController.CreateOAuthClientRequest.class, AdminController.UpdateOAuthClientRequest.class,
        AdminController.UpdateOAuthSettingsRequest.class, McpOAuthController.DcrRequest.class,
        OAuthClientService.ClientView.class, OAuthClientService.InventoryView.class,
        OAuthClientService.DcrRegistrationResult.class,
        McpPrincipalService.IssueRequest.class, McpPrincipalService.IssuedToken.class,
        McpTokenView.class,
        ExecutionSessionService.SessionView.class,
        McpQuotaService.QuotaView.class,
        ArtifactTransferService.TransferCreated.class, ArtifactTransferService.TransferDescriptor.class,
        ArtifactTransferService.AgentDownload.class, ArtifactTransferService.PublicArtifact.class,
        ArtifactTransferService.ArtifactAdminView.class,
        McpConfiguration.ArtifactFileCore.class, McpConfiguration.ArtifactPutCoreArgs.class,
        McpConfiguration.ArtifactGetCoreArgs.class, McpConfiguration.ArtifactReadCoreArgs.class,
        TaskService.ArtifactGcResult.class, TaskService.TaskRetentionGcResult.class,
        McpOAuthService.TokenResponse.class})
public class McpConfiguration {
    /** Stable Apps SDK resource URI; changing it would require reconnecting every client. */
    static final String ARTIFACT_VIEWER_URI = "ui://remote-control-mcp/artifact-viewer-v1.html";
    // MCP inventory responses are intentionally smaller than the Console
    // pages.  The model normally only needs an identifier and a few routing
    // hints; detailed runtime data is an explicit machines(detail) follow-up.
    private static final int DEFAULT_MACHINE_PAGE = 15;
    private static final int MAX_MACHINE_PAGE = 25;
    private static final int MAX_OUTPUT_PAGE = 64 * 1024;
    static final int DEFAULT_OUTPUT_PAGE = 8 * 1024;
    static final int DEFAULT_FILES_LIST_LIMIT = 25;
    private static final int MAX_MCP_JSON_CHARS = 96 * 1024;
    // Keep screenshots useful in model conversations without letting a single
    // image consume the context window. Larger files stay object-store handles.
    static final int DEFAULT_INLINE_IMAGE_BYTES = 1536 * 1024;
    private static final int MIN_INLINE_IMAGE_BYTES = 64 * 1024;
    private static final int MAX_CONFIGURABLE_INLINE_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_INLINE_IMAGE_BYTES = resolveInlineImageLimit(RuntimeEnvironment.snapshot());
    private static final int MAX_INLINE_CONTENT_BYTES = 5 * 1024 * 1024;
    private static final int DEFAULT_ONLINE_WAIT_MS = 5000;
    private static final int DEFAULT_INLINE_ARTIFACT_WAIT_MS = 15000;
    private static final int DEFAULT_EXPLICIT_INLINE_WAIT_MS = 20000;
    private static final int ARTIFACT_URL_WAIT_MS = 30000;
    private static final Set<String> ALL_MODEL_TOOLS = Set.of(
            "machines", "files_read", "files_write", "command",
            "desktop_observe", "desktop_act", "browser",
            "artifact", "file_card", "task_read", "task_cancel");
    private static final Set<String> DESKTOP_OBSERVE_OPS = Set.of(
            "screenshot", "screenshot_region", "screens", "windows", "ui_tree", "clipboard_read");
    private static final Set<String> DESKTOP_ACT_OPS = Set.of(
            "launch", "click", "double_click", "right_click", "move", "drag",
            "shortcut", "type", "clipboard_write", "focus");
    private static final Set<String> FILE_WRITE_OPS = Set.of(
            "write", "edit", "mkdir", "copy", "move", "delete", "archive", "extract");
    private static final Set<String> BROWSER_ACTIONS = Set.of(
            "navigate", "observe", "click", "fill", "select", "press",
            "wait", "extract", "download", "screenshot");

    @Bean
    public HttpServletStatelessServerTransport mcpTransport(McpAuthenticationService authentication) {
        ServerTransportSecurityValidator security = headers -> {
            var authorization = headers.entrySet().stream()
                    .filter(entry -> "authorization".equalsIgnoreCase(entry.getKey()))
                    .flatMap(entry -> entry.getValue().stream())
                    .findFirst()
                    .orElse("");
            var parts = authorization.trim().split("\\s+", 2);
            var bearer = parts.length == 2 && "Bearer".equalsIgnoreCase(parts[0]) ? parts[1].trim() : "";
            if (authentication.resolve(bearer).isEmpty()) {
                throw new ServerTransportSecurityException(401, "invalid MCP bearer token");
            }
        };
        return HttpServletStatelessServerTransport.builder()
                .messageEndpoint("/mcp")
                .maxRequestSize(256 * 1024)
                // Stateless Streamable HTTP: every POST carries the authenticated
                // bearer credential and optional session correlation hint, so any
                // Center replica can serve any request across rolling deployments.
                .contextExtractor((HttpServletRequest request) -> {
                    var principal = authentication.resolve(request.getHeader("Authorization") == null
                            ? "" : bearerValue(request.getHeader("Authorization")))
                            .orElseThrow(() -> new IllegalStateException("invalid MCP bearer token"));
                    var sessionHeader = normalizeSessionHint(request.getHeader("Mcp-Session-Id"), principal);
                    return McpTransportContext.create(Map.of(
                            "rcm.principal", principal,
                            "rcm.session_id", sessionHeader));
                })
                .securityValidator(security)
                .build();
    }

    private static String normalizeSessionHint(String rawHeader, McpPrincipal principal) {
        if (rawHeader != null) {
            var trimmed = rawHeader.trim();
            if (!trimmed.isEmpty() && trimmed.length() <= 128
                    && trimmed.chars().noneMatch(Character::isISOControl)) {
                return trimmed;
            }
        }
        var tokenKey = principal.tokenId() == null || principal.tokenId().isBlank()
                ? principal.principalId() : principal.tokenId();
        return "stateless-" + tokenKey;
    }

    @Bean
    public ServletRegistrationBean<HttpServlet> mcpServlet(HttpServletStatelessServerTransport transport) {
        var registration = new ServletRegistrationBean<HttpServlet>(transport, "/mcp");
        registration.setName("remoteConnectMcp");
        registration.setLoadOnStartup(1);
        return registration;
    }

    @Bean
    public ExecutorService mcpVirtualThreadExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("mcp-vt-", 1).factory());
    }

    @Bean
    public McpStatelessAsyncServer mcpServer(HttpServletStatelessServerTransport transport,
                                             AgentRegistry agents,
                                             TaskService tasks,
                                             McpAccessService access,
                                             ArtifactTransferService transfers,
                                             McpConversationService conversations,
                                             ExecutorService mcpVirtualThreadExecutor,
                                             CenterOAuthConfig oauth,
                                             @Value("${rcm.version:dev}") String version) {
        var scheduler = Schedulers.fromExecutor(mcpVirtualThreadExecutor);
        var server = McpServer.async(transport)
                .serverInfo("remote-control-mcp-center", version)
                .instructions("""
                        Remote machine routing:
                        1. Call machines(operation="list", query=...) first; pick machine_id using tags, description, online, telemetry, allowed_tools, and env_hint.
                        2. Choose the narrowest tool: files_read (roots/list/search/grep/stat/read with start_line..end_line), files_write (edit old_text->new_text/write/mkdir/copy/move/delete/zip), command (shell_session persists cwd+env; background=true manages daemons), desktop_observe (ui_tree refs + 1280px scaled screenshot), desktop_act (click/type by ref or coord_space), browser (web DOM), artifact/file_card, task_read/task_cancel.
                        3. Online tools wait 5s by default; offline machines queue immediately. Poll via task_read—never re-run to check progress. Pass idempotency_key only on exact retries.
                        4. Command output is ANSI/progress-bar sanitized by default (raw_output=true disables). Use include_output=false+change_seq for status polling, cursor forward, tail_bytes for log tail.""")
                .strictToolNameValidation(true)
                .validateToolInputs(true)
                .requestTimeout(Duration.ofSeconds(30))
                .resources(List.of(
                        artifactViewerResource(transfers),
                        machinesInventoryResource(agents, access, conversations, scheduler)))
                .resourceTemplates(mcpResourceTemplates(agents, tasks, access, transfers, conversations, scheduler))
                .prompts(mcpPrompts())
                .tools(modelToolSpecs(agents, tasks, access, transfers, conversations,
                        mcpVirtualThreadExecutor, oauth))
                .build();
        return server;
    }

    /**
     * Minimal Apps SDK component for file objects.  It is a resource, not a
     * tool response, so the normal MCP transcript only receives the compact
     * artifact handle while a capable host can render/download the file on
     * demand. Hosts that do not render MCP Apps still receive the compact
     * artifact handle in the normal tool result.
     */
    private static McpStatelessServerFeatures.AsyncResourceSpecification artifactViewerResource(ArtifactTransferService transfers) {
        var domains = viewerDomains(transfers == null ? "" : transfers.publicBaseUrl());
        var standardCsp = new LinkedHashMap<String, Object>();
        standardCsp.put("connectDomains", domains);
        standardCsp.put("resourceDomains", domains);
        standardCsp.put("frameDomains", domains);
        var resourceMeta = new LinkedHashMap<String, Object>();
        var resourceUi = new LinkedHashMap<String, Object>();
        resourceUi.put("csp", standardCsp);
        if (!domains.isEmpty()) resourceUi.put("domain", domains.getFirst());
        resourceMeta.put("ui", resourceUi);
        var resource = McpSchema.Resource.builder(ARTIFACT_VIEWER_URI, "Remote Control Artifact Viewer")
                .description("Render an artifact file object returned by artifact operation=read")
                .mimeType("text/html;profile=mcp-app")
                .meta(resourceMeta)
                .build();
        // MCP Apps hosts consume the standard metadata from the resource
        // contents as well as the discovery entry.
        var contentMeta = new LinkedHashMap<String, Object>();
        var contentUi = new LinkedHashMap<String, Object>();
        contentUi.put("csp", standardCsp);
        if (!domains.isEmpty()) contentUi.put("domain", domains.getFirst());
        contentMeta.put("ui", contentUi);
        return new McpStatelessServerFeatures.AsyncResourceSpecification(resource, (context, request) ->
                Mono.fromSupplier(() -> McpSchema.ReadResourceResult.builder(List.of(
                        McpSchema.TextResourceContents.builder(ARTIFACT_VIEWER_URI, artifactViewerHtml())
                                .mimeType("text/html;profile=mcp-app").meta(contentMeta).build())).build()));
    }

    private static McpStatelessServerFeatures.AsyncResourceSpecification machinesInventoryResource(
            AgentRegistry agents, McpAccessService access, McpConversationService conversations,
            reactor.core.scheduler.Scheduler scheduler) {
        var uri = "rcm://machines";
        var resource = McpSchema.Resource.builder(uri, "Authorized Remote Machines")
                .description("Live authorized machine inventory with tags, capabilities, and CPU/RAM/Disk telemetry")
                .mimeType("application/json")
                .build();
        return new McpStatelessServerFeatures.AsyncResourceSpecification(resource, (context, request) ->
                Mono.fromCallable(() -> {
                    requireScope(context, "mcp:read");
                    var taskOrigin = origin(context, conversations, null);
                    var scopes = principalScopes(context);
                    var visible = agents.listAllMachines(Instant.now()).stream()
                            .filter(machine -> access.canReadMachine(taskOrigin, machine.id()))
                            .limit(MAX_MACHINE_PAGE)
                            .map(machine -> machineSummary(machine, McpAccessService.visibleMcpTools(
                                    access.grantedToolsForMachine(taskOrigin, machine.id()), scopes, machine.capabilities())))
                            .toList();
                    var jsonBody = boundedJsonText(Map.of("machines", visible, "count", visible.size()));
                    return McpSchema.ReadResourceResult.builder(List.of(
                            McpSchema.TextResourceContents.builder(uri, jsonBody)
                                    .mimeType("application/json").build())).build();
                }).subscribeOn(scheduler));
    }

    private static List<McpStatelessServerFeatures.AsyncResourceTemplateSpecification> mcpResourceTemplates(
            AgentRegistry agents, TaskService tasks, McpAccessService access,
            ArtifactTransferService transfers, McpConversationService conversations,
            reactor.core.scheduler.Scheduler scheduler) {
        var machineTemplate = McpSchema.ResourceTemplate.builder()
                .uriTemplate("rcm://machines/{machineId}")
                .name("Remote Machine Runtime & Telemetry")
                .description("Detailed runtime capabilities, environment hints, and live CPU/RAM/Disk telemetry for one authorized machine")
                .mimeType("application/json")
                .build();
        var taskOutputTemplate = McpSchema.ResourceTemplate.builder()
                .uriTemplate("rcm://tasks/{taskId}/output")
                .name("Remote Task Sanitized Output")
                .description("Latest sanitized UTF-8 output tail (up to 64 KiB) of an authorized task")
                .mimeType("text/plain; charset=utf-8")
                .build();
        var taskTemplate = McpSchema.ResourceTemplate.builder()
                .uriTemplate("rcm://tasks/{taskId}")
                .name("Remote Task State")
                .description("Status, exit code, PID, progress, and artifact summary of an authorized task")
                .mimeType("application/json")
                .build();

        return List.of(
                new McpStatelessServerFeatures.AsyncResourceTemplateSpecification(machineTemplate, (context, req) ->
                        Mono.fromCallable(() -> {
                            requireScope(context, "mcp:read");
                            var taskOrigin = origin(context, conversations, null);
                            var scopes = principalScopes(context);
                            var machineId = extractTemplateSegment(req.uri(), "rcm://machines/", "");
                            if (!access.canReadMachine(taskOrigin, machineId)) {
                                throw new SecurityException("MCP credential cannot access machine: " + machineId);
                            }
                            var machine = agents.findMachine(machineId, Instant.now())
                                    .orElseThrow(() -> new IllegalArgumentException("machine not found: " + machineId));
                            var allowedTools = McpAccessService.visibleMcpTools(
                                    access.grantedToolsForMachine(taskOrigin, machine.id()), scopes, machine.capabilities());
                            var body = boundedJsonText(Map.of("machine", machineMap(machine, allowedTools)));
                            return McpSchema.ReadResourceResult.builder(List.of(
                                    McpSchema.TextResourceContents.builder(req.uri(), body)
                                            .mimeType("application/json").build())).build();
                        }).subscribeOn(scheduler)),
                new McpStatelessServerFeatures.AsyncResourceTemplateSpecification(taskOutputTemplate, (context, req) ->
                        Mono.fromCallable(() -> {
                            requireScope(context, "mcp:read");
                            var taskOrigin = origin(context, conversations, null);
                            var taskId = extractTemplateSegment(req.uri(), "rcm://tasks/", "/output");
                            var state = tasks.findFor(taskOrigin, taskId)
                                    .orElseThrow(() -> new IllegalArgumentException("task not found: " + taskId));
                            access.authorizeTool(taskOrigin, state.machineId(), "task_read");
                            var view = new TaskView(state);
                            long cursor = Math.max(0L, view.outputBytes() - MAX_OUTPUT_PAGE);
                            var page = tasks.readTextOutput(taskOrigin, taskId, cursor, MAX_OUTPUT_PAGE, "auto");
                            var text = "command".equals(view.kind())
                                    ? McpOutputSanitizer.sanitize(page.text()) : page.text();
                            return McpSchema.ReadResourceResult.builder(List.of(
                                    McpSchema.TextResourceContents.builder(req.uri(), text)
                                            .mimeType("text/plain; charset=utf-8").build())).build();
                        }).subscribeOn(scheduler)),
                new McpStatelessServerFeatures.AsyncResourceTemplateSpecification(taskTemplate, (context, req) ->
                        Mono.fromCallable(() -> {
                            requireScope(context, "mcp:read");
                            var taskOrigin = origin(context, conversations, null);
                            var taskId = extractTemplateSegment(req.uri(), "rcm://tasks/", "");
                            var state = tasks.findFor(taskOrigin, taskId)
                                    .orElseThrow(() -> new IllegalArgumentException("task not found: " + taskId));
                            access.authorizeTool(taskOrigin, state.machineId(), "task_read");
                            var view = new TaskView(state);
                            var map = new LinkedHashMap<String, Object>();
                            map.put("task", taskMap(view));
                            if (transfers != null) {
                                transfers.findByTask(taskId, taskOrigin)
                                        .ifPresent(t -> map.put("transfer", transferMap(t)));
                            }
                            return McpSchema.ReadResourceResult.builder(List.of(
                                    McpSchema.TextResourceContents.builder(req.uri(), boundedJsonText(map))
                                            .mimeType("application/json").build())).build();
                        }).subscribeOn(scheduler)));
    }

    private static String extractTemplateSegment(String uri, String prefix, String suffix) {
        if (uri == null || !uri.startsWith(prefix) || !uri.endsWith(suffix)) {
            throw new IllegalArgumentException("invalid resource URI");
        }
        var middle = uri.substring(prefix.length(), uri.length() - suffix.length()).trim();
        if (middle.isEmpty() || middle.length() > 180 || middle.contains("/")
                || middle.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid resource identifier");
        }
        return middle;
    }

    private static List<McpStatelessServerFeatures.AsyncPromptSpecification> mcpPrompts() {
        var healthPrompt = McpSchema.Prompt.builder("machine-health")
                .title("Remote Machine Health Triage")
                .description("Inspect live CPU/RAM/Disk telemetry and run non-destructive host health checks")
                .arguments(List.of(McpSchema.PromptArgument.builder("machine_id")
                        .description("Optional target machine_id (omit to inspect all online machines)")
                        .required(false)
                        .build()))
                .build();

        var logsPrompt = McpSchema.Prompt.builder("collect-error-logs")
                .title("Surgical Error Log Diagnosis")
                .description("Locate and slice error log context using files_read(grep + line range) without flooding context")
                .arguments(List.of(
                        McpSchema.PromptArgument.builder("machine_id").description("Target machine_id").required(true).build(),
                        McpSchema.PromptArgument.builder("target_path").description("Log file or directory path").required(true).build(),
                        McpSchema.PromptArgument.builder("keyword").description("Optional search pattern (default: ERROR|Exception|FATAL)").required(false).build()))
                .build();

        var bgPrompt = McpSchema.Prompt.builder("manage-background-service")
                .title("Start & Verify Background Process")
                .description("Launch a managed background daemon, verify startup readiness/PID, and explain log/cancel controls")
                .arguments(List.of(
                        McpSchema.PromptArgument.builder("machine_id").description("Target machine_id").required(true).build(),
                        McpSchema.PromptArgument.builder("command").description("Daemon startup command").required(true).build(),
                        McpSchema.PromptArgument.builder("cwd").description("Optional working directory").required(false).build()))
                .build();

        return List.of(
                new McpStatelessServerFeatures.AsyncPromptSpecification(healthPrompt, (context, req) ->
                        Mono.fromCallable(() -> {
                            requireScope(context, "mcp:read");
                            var args = req.arguments() == null ? Map.<String, Object>of() : req.arguments();
                            var machineId = asString(args.get("machine_id"));
                            var targetText = (machineId == null || machineId.isBlank())
                                    ? "all authorized online machines via machines(operation='list')"
                                    : "machine '" + machineId.trim() + "' via machines(operation='detail', machine_id='" + machineId.trim() + "')";
                            var text = "Perform a concise health check on " + targetText + ":\n"
                                    + "1. Review live telemetry (CPU%, memory usage, free disk space) and online status.\n"
                                    + "2. If any metric exceeds 80% or deeper diagnosis is needed and command tool is authorized, run a read-only diagnostic command for top CPU/memory processes and disk mounts.\n"
                                    + "3. Summarize status, bottlenecks, and concrete recommendations.";
                            return McpSchema.GetPromptResult.builder(List.of(
                                    new McpSchema.PromptMessage(McpSchema.Role.USER, new McpSchema.TextContent(text))))
                                    .description("Remote machine health check workflow")
                                    .build();
                        })),
                new McpStatelessServerFeatures.AsyncPromptSpecification(logsPrompt, (context, req) ->
                        Mono.fromCallable(() -> {
                            requireScope(context, "mcp:read");
                            var args = req.arguments() == null ? Map.<String, Object>of() : req.arguments();
                            var machineId = requiredPromptArg(args, "machine_id");
                            var targetPath = requiredPromptArg(args, "target_path");
                            var keyword = asString(args.get("keyword"));
                            var pattern = (keyword == null || keyword.isBlank()) ? "ERROR|Exception|FATAL|panic" : keyword.trim();
                            var useRegex = keyword == null || keyword.isBlank();
                            var text = "Diagnose errors on machine '" + machineId + "' under '" + targetPath + "' with minimal context usage:\n"
                                    + "1. Call files_read(machine_id='" + machineId + "', operation='grep', path='" + targetPath
                                    + "', pattern='" + pattern + "', regex=" + useRegex + ", context_lines=2, limit=30).\n"
                                    + "2. For the most relevant match lines, call files_read(machine_id='" + machineId
                                    + "', operation='read', path=..., start_line=..., end_line=..., number_lines=true) to inspect surrounding stack traces.\n"
                                    + "3. Report the root cause and exact file/line references.";
                            return McpSchema.GetPromptResult.builder(List.of(
                                    new McpSchema.PromptMessage(McpSchema.Role.USER, new McpSchema.TextContent(text))))
                                    .description("Surgical log grep and line-slice workflow")
                                    .build();
                        })),
                new McpStatelessServerFeatures.AsyncPromptSpecification(bgPrompt, (context, req) ->
                        Mono.fromCallable(() -> {
                            requireScope(context, "mcp:read");
                            var args = req.arguments() == null ? Map.<String, Object>of() : req.arguments();
                            var machineId = requiredPromptArg(args, "machine_id");
                            var cmd = requiredPromptArg(args, "command");
                            var cwd = asString(args.get("cwd"));
                            var cwdHint = (cwd == null || cwd.isBlank()) ? "" : ", cwd='" + cwd.trim() + "'";
                            var text = "Start and verify a managed background service on machine '" + machineId + "':\n"
                                    + "1. Call command(machine_id='" + machineId + "', command='" + cmd + "'" + cwdHint
                                    + ", background=true, startup_wait_ms=1500).\n"
                                    + "2. Confirm the returned task status is 'running', record task_id and pid, and inspect the initial startup output.\n"
                                    + "3. If additional readiness logs are needed, call task_read(task_id=..., tail_bytes=4096); remind the user that task_cancel(task_id=...) stops the process tree cleanly.";
                            return McpSchema.GetPromptResult.builder(List.of(
                                    new McpSchema.PromptMessage(McpSchema.Role.USER, new McpSchema.TextContent(text))))
                                    .description("Managed background daemon workflow")
                                    .build();
                        })));
    }

    private static String requiredPromptArg(Map<String, Object> args, String name) {
        var val = asString(args.get(name));
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException("missing required prompt argument: " + name);
        }
        return val.trim();
    }

    private static String artifactViewerHtml() {
        try (var stream = McpConfiguration.class.getResourceAsStream("/mcp/artifact-viewer-v1.html")) {
            if (stream == null) throw new IllegalStateException("artifact viewer resource is missing from the Center image");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("artifact viewer resource cannot be read", exception);
        }
    }

    private static List<String> viewerDomains(String rawPublicUrl) {
        if (rawPublicUrl == null || rawPublicUrl.isBlank()) return List.of();
        try {
            var uri = URI.create(rawPublicUrl.trim());
            var host = uri.getHost();
            if (host == null || host.isBlank()) return List.of();
            var port = uri.getPort();
            var origin = uri.getScheme() + "://" + host + (port > 0 ? ":" + port : "");
            return List.of(origin);
        } catch (IllegalArgumentException ignored) {
            return List.of();
        }
    }

    /**
     * Final model-facing surface.  The handlers deliberately share the
     * existing Center services, but their public arguments are strict,
     * semantic envelopes instead of implementation-level scheduling fields.
     */
    private static List<McpStatelessServerFeatures.AsyncToolSpecification> modelToolSpecs(AgentRegistry agents, TaskService tasks,
                                                                                    McpAccessService access,
                                                                                    ArtifactTransferService transfers,
                                                                                    McpConversationService conversations,
                                                                                    ExecutorService mcpVirtualThreadExecutor,
                                                                                    CenterOAuthConfig oauth) {
        var scheduler = Schedulers.fromExecutor(mcpVirtualThreadExecutor);
        // MCP Apps is the canonical UI contract.  ChatGPT consumes the same
        // nested metadata as other MCP Apps hosts; do not publish the old
        // flat resource metadata or ChatGPT-only output-template alias.  The
        // file parameter declaration is equally important: it tells
        // ChatGPT to inject its host file object (download_url + file_id)
        // instead of exposing an inaccessible /mnt/data path to the model.
        var artifactMeta = new LinkedHashMap<String, Object>();
        // Files are data results. Do not mount an iframe for pending tasks,
        // failures or every read; return standard MCP content to the host.
        artifactMeta.put("openai/fileParams", List.of("file"));
        return List.of(
                tool("machines",
                        "List authorized remote machines (query matches name/tags/description/hostname/OS/ID) or inspect one machine's full runtime detail.",
                        machinesModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:read");
                            return machinesModel(agents, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("files_read",
                        "Read-only filesystem: roots, list, search (glob), grep (content search), stat, or text read (byte cursor or start_line/end_line slice). Prefer over command for reading/searching.",
                        filesReadModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:read");
                            return filesReadModel(agents, tasks, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("files_write",
                        "Mutating filesystem: edit (exact old_text->new_text patch), write, mkdir, copy, move, delete, archive/extract ZIP. Prefer edit over full-file write for targeted changes.",
                        filesWriteModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:execute");
                            return filesWriteModel(agents, tasks, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("command",
                        "Run a shell command (check machines env_hint). Supports shell_session (persists cwd/env with zero idle processes) and background=true (managed daemon returning pid + task_id).",
                        commandModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:execute");
                            return commandModel(agents, tasks, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("desktop_observe",
                        "Read-only desktop inspection: ui_tree (UIA/AT-SPI element refs + bounds), screenshot (auto-scaled 1280px + viewport scale_x/y), screenshot_region, screens, windows, clipboard_read.",
                        desktopObserveModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:read");
                            return desktopObserveModel(agents, tasks, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("desktop_act",
                        "Mutating desktop GUI actions: click/double_click/right_click/move (by ref from ui_tree or x/y with coord_space), drag, shortcut, type (supports ref/clear/Unicode), launch, clipboard_write, focus.",
                        desktopActModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:execute");
                            return desktopActModel(agents, tasks, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("browser",
                        "Structured web automation: navigate, observe DOM, click/fill/select/press (by ref or selector), wait, extract, download, screenshot. Prefer over desktop_* for web pages.",
                        browserModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:execute");
                            return browserModel(agents, tasks, access, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("artifact",
                        "Transfer binary/large files (get from machine, put host file to machine) or inspect an existing artifact_id/transfer_id (read). Poll pending transfers with task_read.",
                        artifactModelSchema(), artifactMeta,
                        (exchange, request) -> {
                            requireScope(exchange,
                                    "read".equalsIgnoreCase(asString(modelArguments(request).get("operation"))) ? "mcp:read" : "mcp:execute");
                            return artifactModel(agents, tasks, access, transfers, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("file_card",
                        "Render an already-ready artifact_id as an interactive MCP Apps file card (never starts a new transfer).",
                        modelSchema(Map.of("artifact_id", modelString("ready artifact_id", 1, 180)), List.of("artifact_id")),
                        Map.of("ui", Map.of("resourceUri", ARTIFACT_VIEWER_URI, "visibility", List.of("model", "app"))),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:read");
                            return fileCardModel(agents, tasks, access, transfers, origin(exchange, conversations, request), principalScopes(exchange), request);
                        }, scheduler, oauth),
                tool("task_read",
                        "Poll status/progress or read paged logs/image artifacts of an existing task_id.",
                        taskReadModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:read");
                            return taskReadModel(tasks, access, transfers, origin(exchange, conversations, request), request);
                        }, scheduler, oauth),
                tool("task_cancel",
                        "Cancel one queued or running task_id owned by the current credential.",
                        taskCancelModelSchema(),
                        (exchange, request) -> {
                            requireScope(exchange, "mcp:execute");
                            return taskCancelModel(tasks, access, transfers, origin(exchange, conversations, request), request);
                        }, scheduler, oauth));
    }

    private static McpStatelessServerFeatures.AsyncToolSpecification tool(String name, String description, Map<String, Object> schema,
                                                                            BiFunction<McpTransportContext, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler,
                                                                            reactor.core.scheduler.Scheduler scheduler,
                                                                            CenterOAuthConfig oauth) {
        return tool(name, description, schema, Map.of(), handler, scheduler, oauth);
    }

    private static McpStatelessServerFeatures.AsyncToolSpecification tool(String name, String description, Map<String, Object> schema,
                                                                            Map<String, Object> meta,
                                                                            BiFunction<McpTransportContext, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler,
                                                                            reactor.core.scheduler.Scheduler scheduler,
                                                                            CenterOAuthConfig oauth) {
        var annotations = McpSchema.ToolAnnotations.builder()
                .readOnlyHint(Set.of("machines", "files_read", "desktop_observe", "file_card", "task_read").contains(name))
                .idempotentHint(Set.of("machines", "files_read", "desktop_observe", "file_card", "task_read", "task_cancel").contains(name))
                .destructiveHint(Set.of("files_write", "command", "desktop_act", "browser", "artifact", "task_cancel").contains(name))
                .openWorldHint(Set.of("command", "browser", "artifact").contains(name))
                .build();
        var toolMeta = new LinkedHashMap<String, Object>();
        if (meta != null) toolMeta.putAll(meta);
        // MCP Apps clients that implement the current OpenAI reference read
        // this compatibility mirror from _meta.  The Java MCP SDK 2.0.1 does
        // not yet expose a top-level securitySchemes builder field, so keeping
        // the declaration here is the wire-compatible option without forking
        // the SDK.  The Center still validates the token and scopes on every
        // request; this metadata is never an authorization decision.
        if (oauth != null && oauth.isConfigured()) {
            toolMeta.put("securitySchemes", List.of(Map.of("type", "oauth2",
                    "scopes", oauthScopesForTool(name))));
        }
        var toolBuilder = McpSchema.Tool.builder(name)
                .description(description)
                .inputSchema(schema)
                .annotations(annotations)
                .meta(toolMeta);
        if (ALL_MODEL_TOOLS.contains(name)) {
            toolBuilder.outputSchema(modelOutputSchema(name));
        }
        var tool = toolBuilder.build();
        return McpStatelessServerFeatures.AsyncToolSpecification.builder()
                .tool(tool)
                .callHandler((context, request) -> Mono.fromCallable(() -> handler.apply(context, request)).subscribeOn(scheduler))
                .build();
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        var result = new LinkedHashMap<String, Object>();
        result.put("type", "object");
        result.put("properties", properties);
        result.put("required", required);
        result.put("additionalProperties", false);
        return result;
    }

    private static Map<String, Object> string(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static Map<String, Object> integer(String description) {
        return Map.of("type", "integer", "description", description);
    }

    private static Map<String, Object> object(String description) {
        return Map.of("type", "object", "description", description, "additionalProperties", Map.of("type", "string"));
    }

    private static Map<String, Object> objectArray(String description) {
        return Map.of("type", "array", "description", description, "items", Map.of("type", "string"));
    }

    private static Map<String, Object> modelSchema(Map<String, Object> properties, List<String> required) {
        var result = new LinkedHashMap<String, Object>();
        result.put("type", "object");
        result.put("properties", properties);
        result.put("required", required);
        result.put("additionalProperties", false);
        return result;
    }

    private static Map<String, Object> modelString(String description, int min, int max) {
        return Map.of("type", "string", "description", description, "minLength", min, "maxLength", max);
    }

    private static Map<String, Object> modelEnum(String description, List<String> values) {
        return Map.of("type", "string", "description", description, "enum", values);
    }

    private static Map<String, Object> modelInteger(String description, long min, long max) {
        return Map.of("type", "integer", "description", description, "minimum", min, "maximum", max);
    }

    private static Map<String, Object> modelBoolean(String description) {
        return Map.of("type", "boolean", "description", description);
    }

    private static Map<String, Object> modelFileObjectSchema() {
        return modelSchema(Map.ofEntries(
                Map.entry("download_url", modelString("host download HTTPS URL", 8, 8192)),
                Map.entry("file_id", modelString("host file_id", 1, 512)),
                Map.entry("file_name", modelString("file name", 1, 512)),
                Map.entry("mime_type", modelString("MIME type", 1, 256)),
                Map.entry("bytes", modelInteger("byte size", 0L, 4L * 1024 * 1024 * 1024)),
                Map.entry("sha256", Map.of("type", "string", "description", "SHA-256", "pattern", "^[A-Fa-f0-9]{64}$"))),
                List.of("download_url", "file_id"));
    }

    static Map<String, Object> machinesModelSchema() {
        var properties = Map.<String, Object>ofEntries(
                Map.entry("operation", modelEnum("list or detail", List.of("list", "detail"))),
                Map.entry("machine_id", modelString("for detail: machine_id", 1, 180)),
                Map.entry("query", modelString("for list: filter substring", 1, 256)),
                Map.entry("offset", modelInteger("for list: page offset", 0, 1000000)),
                Map.entry("limit", modelInteger("for list: page size (default 15, max 25)", 1, MAX_MACHINE_PAGE)));
        return modelSchema(properties, List.of("operation"));
    }

    static Map<String, Object> commandModelSchema() {
        return modelSchema(Map.ofEntries(
                Map.entry("machine_id", modelString("target machine_id", 1, 180)),
                Map.entry("command", modelString("shell command", 1, 65536)),
                Map.entry("cwd", modelString("working directory hint", 1, 4096)),
                Map.entry("env", Map.of("type", "object", "description", "non-secret env vars", "additionalProperties", modelString("value", 0, 8192))),
                Map.entry("shell_session", Map.of("type", "string", "description", "session ID to persist cwd/env across calls", "minLength", 1, "maxLength", 64, "pattern", "^[A-Za-z0-9._-]+$")),
                Map.entry("close_session", modelBoolean("destroy shell_session after command")),
                Map.entry("background", modelBoolean("run as managed background process and return pid/task_id once alive")),
                Map.entry("startup_wait_ms", modelInteger("for background: readiness probe window ms (default 1500)", 200, 10000)),
                Map.entry("timeout_seconds", modelInteger("0 = agent default / durable", 0, 86400)),
                Map.entry("wait_ms", modelInteger("sync wait ms (default 5000 online, 0 offline)", 0, 15000)),
                Map.entry("limit", modelInteger("output UTF-8 byte budget (default 8192)", 1, MAX_OUTPUT_PAGE)),
                Map.entry("source_encoding", modelString("source charset (default auto)", 1, 64)),
                Map.entry("raw_output", modelBoolean("skip ANSI/CR sanitization (default false)")),
                Map.entry("idempotency_key", Map.of("type", "string", "description", "retry key (exact retry only)", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"))),
                List.of("machine_id", "command"));
    }

    static Map<String, Object> filesReadModelSchema() {
        return modelSchema(Map.ofEntries(
                Map.entry("machine_id", modelString("target machine_id", 1, 180)),
                Map.entry("operation", modelEnum("roots, list, search, grep, stat, read",
                        List.of("roots", "list", "search", "grep", "stat", "read"))),
                Map.entry("path", modelString("host path (omit for roots)", 1, 16384)),
                Map.entry("pattern", modelString("search glob or grep query", 1, 512)),
                Map.entry("regex", modelBoolean("for grep: treat pattern as regex (default false)")),
                Map.entry("case_sensitive", modelBoolean("for grep: case-sensitive match (default false)")),
                Map.entry("glob", modelString("for grep: file glob filter e.g. '*.java'", 1, 512)),
                Map.entry("context_lines", modelInteger("for grep: surrounding lines 0-3", 0, 3)),
                Map.entry("start_line", modelInteger("for read: 1-based start line", 1, 10000000)),
                Map.entry("end_line", modelInteger("for read: 1-based inclusive end line", 1, 10000000)),
                Map.entry("number_lines", modelBoolean("for read: prefix line numbers")),
                Map.entry("encoding", modelEnum("charset (default auto)",
                        List.of("auto", "UTF-8", "GB18030", "UTF-16LE", "UTF-16BE"))),
                Map.entry("offset", modelInteger("entry offset (list/search) or byte cursor (read)", 0, Long.MAX_VALUE)),
                Map.entry("limit", modelInteger("list/search 1-100; grep 1-200; read 256-65536 bytes", 1, 65536)),
                Map.entry("max_depth", modelInteger("search/grep depth (default 8)", 1, 32)),
                Map.entry("max_entries", modelInteger("scan cap (default 10000)", 1, 100000)),
                Map.entry("cwd", modelString("cwd hint for relative paths", 1, 4096)),
                Map.entry("wait_ms", modelInteger("sync wait ms (default 5000 online, 0 offline)", 0, 15000)),
                Map.entry("idempotency_key", Map.of("type", "string", "description", "retry key (exact retry only)", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"))),
                List.of("machine_id", "operation"));
    }

    static Map<String, Object> filesWriteModelSchema() {
        return modelSchema(Map.ofEntries(
                Map.entry("machine_id", modelString("target machine_id", 1, 180)),
                Map.entry("operation", modelEnum("write, edit, mkdir, copy, move, delete, archive, extract",
                        List.of("write", "edit", "mkdir", "copy", "move", "delete", "archive", "extract"))),
                Map.entry("path", modelString("target/source path", 1, 16384)),
                Map.entry("destination_path", modelString("for copy/move/archive/extract: destination path", 1, 16384)),
                Map.entry("content", modelString("for write: UTF-8 text (<=65536 bytes)", 0, 65536)),
                Map.entry("old_text", modelString("for edit: exact existing text snippet", 1, 65536)),
                Map.entry("new_text", modelString("for edit: replacement text", 0, 65536)),
                Map.entry("replace_all", modelBoolean("for edit: replace every match (default false = unique match)")),
                Map.entry("encoding", modelEnum("target encoding (default UTF-8 for write, auto for edit)",
                        List.of("auto", "UTF-8", "GB18030", "UTF-16LE", "UTF-16BE"))),
                Map.entry("bom", modelBoolean("for write: include BOM")),
                Map.entry("recursive", modelBoolean("recursive mkdir/copy/delete (default false)")),
                Map.entry("overwrite", modelBoolean("replace existing target (default false)")),
                Map.entry("expected_sha256", modelString("for write/edit: conflict guard SHA-256", 64, 64)),
                Map.entry("max_entries", modelInteger("entry cap (default 10000)", 1, 100000)),
                Map.entry("max_bytes", modelInteger("byte cap (default 256 MiB)", 1, 4L * 1024 * 1024 * 1024)),
                Map.entry("cwd", modelString("cwd hint for relative paths", 1, 4096)),
                Map.entry("wait_ms", modelInteger("sync wait ms (default 5000 online, 0 offline)", 0, 15000)),
                Map.entry("idempotency_key", Map.of("type", "string", "description", "retry key (exact retry only)", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"))),
                List.of("machine_id", "operation", "path"));
    }

    static Map<String, Object> desktopObserveModelSchema() {
        var properties = new LinkedHashMap<String, Object>();
        properties.put("machine_id", modelString("target machine_id", 1, 180));
        properties.put("operation", modelEnum("desktop observe operation",
                List.of("screenshot", "screenshot_region", "screens", "windows", "ui_tree", "clipboard_read")));
        properties.put("screen", modelInteger("for screenshot: monitor index", 0, 32));
        properties.put("window_title", modelString("for ui_tree: optional window title filter", 1, 512));
        properties.put("max_width", modelInteger("for screenshot*: max width px (default 1280, 0=native)", 0, 16000));
        properties.put("format", modelEnum("for screenshot*: jpeg (default) or png", List.of("jpeg", "png")));
        properties.put("quality", modelInteger("for jpeg: quality 10-100 (default 80)", 10, 100));
        properties.put("x", modelInteger("for screenshot_region: left x", -100000, 100000));
        properties.put("y", modelInteger("for screenshot_region: top y", -100000, 100000));
        properties.put("x2", modelInteger("for screenshot_region: right x", -100000, 100000));
        properties.put("y2", modelInteger("for screenshot_region: bottom y", -100000, 100000));
        properties.put("timeout_seconds", modelInteger("timeout seconds", 0, 86400));
        properties.put("wait_ms", modelInteger("sync wait ms (default 5000 online, 0 offline)", 0, 15000));
        properties.put("limit", modelInteger("output byte budget (default 8192)", 1, MAX_OUTPUT_PAGE));
        properties.put("idempotency_key", Map.of("type", "string", "description", "retry key", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"));
        return modelSchema(properties, List.of("machine_id", "operation"));
    }

    static Map<String, Object> desktopActModelSchema() {
        var properties = new LinkedHashMap<String, Object>();
        properties.put("machine_id", modelString("target machine_id", 1, 180));
        properties.put("operation", modelEnum("desktop GUI action",
                List.of("launch", "click", "double_click", "right_click", "move", "drag", "shortcut", "type", "clipboard_write", "focus")));
        properties.put("executable", modelString("for launch: executable path/name", 1, 4096));
        properties.put("args", Map.of("type", "array", "description", "for launch: args", "items", modelString("arg", 0, 4096), "maxItems", 128));
        properties.put("cwd", modelString("for launch: cwd", 1, 4096));
        properties.put("ref", Map.of("type", "string", "description", "element ref from ui_tree e.g. 'e3'", "pattern", "^e[0-9]{1,6}$"));
        properties.put("coord_space", modelEnum("native (default) or image (auto-scales from last screenshot)", List.of("native", "image")));
        properties.put("text", modelString("for type (1..16384) or clipboard_write (0..65536)", 0, 65536));
        properties.put("clear", modelBoolean("for type: Ctrl+A & Backspace before typing"));
        properties.put("keys", Map.of("type", "array", "description", "for shortcut: key chord e.g. ['Control','S']", "items", modelString("key", 1, 64), "minItems", 1, "maxItems", 16));
        properties.put("key", modelString("for shortcut: single key e.g. 'Enter'", 1, 64));
        properties.put("x", modelInteger("start x", -100000, 100000));
        properties.put("y", modelInteger("start y", -100000, 100000));
        properties.put("x2", modelInteger("for drag: end x", -100000, 100000));
        properties.put("y2", modelInteger("for drag: end y", -100000, 100000));
        properties.put("duration_ms", modelInteger("for drag: ms", 0, 10000));
        properties.put("window_title", modelString("for focus: partial title", 1, 512));
        properties.put("timeout_seconds", modelInteger("timeout seconds", 0, 86400));
        properties.put("wait_ms", modelInteger("sync wait ms (default 5000 online, 0 offline)", 0, 15000));
        properties.put("limit", modelInteger("output byte budget (default 8192)", 1, MAX_OUTPUT_PAGE));
        properties.put("idempotency_key", Map.of("type", "string", "description", "retry key", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"));
        return modelSchema(properties, List.of("machine_id", "operation"));
    }

    static Map<String, Object> browserModelSchema() {
        var properties = new LinkedHashMap<String, Object>();
        properties.put("machine_id", modelString("target machine_id", 1, 180));
        properties.put("action", modelEnum("browser action",
                List.of("navigate", "observe", "click", "fill", "select", "press", "wait", "extract", "download", "screenshot")));
        properties.put("url", modelString("for navigate: HTTP(S) URL", 1, 4096));
        properties.put("ref", modelString("snapshot ref (XOR selector)", 1, 2048));
        properties.put("selector", modelString("CSS/text selector (XOR ref)", 1, 2048));
        properties.put("text", modelString("for fill: input text ('' clears)", 0, 65536));
        properties.put("value", modelString("for select: option value", 1, 2048));
        properties.put("keys", Map.of("type", "array", "description", "for press: key names", "items", modelString("key", 1, 64), "minItems", 1, "maxItems", 16));
        properties.put("duration_ms", modelInteger("for wait: browser pause ms", 0, 15000));
        properties.put("action_timeout_ms", modelInteger("per-action timeout ms", 1, 300000));
        properties.put("include_snapshot", modelBoolean("return updated DOM snapshot"));
        properties.put("detail", modelBoolean("include network/console diagnostics"));
        properties.put("cwd", modelString("cwd hint", 1, 4096));
        properties.put("timeout_seconds", modelInteger("task timeout seconds", 1, 86400));
        properties.put("wait_ms", modelInteger("sync wait ms (default 5000 online, 0 offline)", 0, 15000));
        properties.put("limit", modelInteger("output byte budget (default 8192)", 1, MAX_OUTPUT_PAGE));
        properties.put("idempotency_key", Map.of("type", "string", "description", "retry key", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"));
        return modelSchema(properties, List.of("machine_id", "action"));
    }

    static Map<String, Object> artifactModelSchema() {
        var file = modelFileObjectSchema();
        file.put("description", "for put: host file object");
        return modelSchema(Map.ofEntries(
                Map.entry("operation", modelEnum("put (upload), get (download), read (inspect)", List.of("put", "get", "read"))),
                Map.entry("delivery_mode", modelEnum("auto, inline, or async", List.of("auto", "inline", "async"))),
                Map.entry("wait_ms", modelInteger("for put/get: sync wait ms", 0, 25000)),
                Map.entry("machine_id", modelString("for put/get: machine_id", 1, 180)),
                Map.entry("file", file),
                Map.entry("artifact_id", modelString("for read: artifact_id (XOR transfer_id)", 1, 180)),
                Map.entry("transfer_id", modelString("for read: transfer_id (XOR artifact_id)", 1, 180)),
                Map.entry("cursor", modelInteger("for read inline: text offset", 0, Long.MAX_VALUE)),
                Map.entry("limit", modelInteger("for inline text: byte budget (default 8192)", 1, MAX_OUTPUT_PAGE)),
                Map.entry("destination_path", modelString("for put: destination path", 1, 4096)),
                Map.entry("source_path", modelString("for get: source path", 1, 4096)),
                Map.entry("file_name", modelString("display name", 1, 512)),
                Map.entry("mime_type", modelString("MIME type", 1, 256)),
                Map.entry("expected_bytes", modelInteger("for put: expected bytes", 0L, 4L * 1024 * 1024 * 1024)),
                Map.entry("expected_sha256", Map.of("type", "string", "description", "for put: SHA-256", "pattern", "^[A-Fa-f0-9]{64}$")),
                Map.entry("overwrite", modelBoolean("for put: replace existing file")),
                Map.entry("cwd", modelString("for put/get: cwd hint", 1, 4096)),
                Map.entry("idempotency_key", Map.of("type", "string", "description", "retry key", "minLength", 8, "maxLength", 128, "pattern", "^[A-Za-z0-9._:-]+$"))),
                List.of("operation"));
    }

    private static List<Map<String, Object>> exclusiveFields(String first, String second) {
        return List.of(Map.of("required", List.of(first), "not", Map.of("required", List.of(second))),
                Map.of("required", List.of(second), "not", Map.of("required", List.of(first))));
    }

    static Map<String, Object> taskReadModelSchema() {
        return modelSchema(Map.ofEntries(
                Map.entry("task_id", modelString("task_id", 1, 180)),
                Map.entry("cursor", modelInteger("forward byte offset (XOR tail_bytes)", 0, Integer.MAX_VALUE)),
                Map.entry("tail_bytes", modelInteger("latest output bytes (XOR cursor)", 1, MAX_OUTPUT_PAGE)),
                Map.entry("wait_ms", modelInteger("sync wait ms for change", 0, 20000)),
                Map.entry("change_seq", modelInteger("wait until change_seq advances", 0, Long.MAX_VALUE)),
                Map.entry("detail", modelBoolean("include timing/command metadata")),
                Map.entry("include_output", modelBoolean("read output (default false with change_seq only)")),
                Map.entry("include_artifact", modelBoolean("fetch image bytes inline")),
                Map.entry("source_encoding", modelString("source charset (default auto)", 1, 64)),
                Map.entry("raw_output", modelBoolean("skip ANSI/CR sanitization (default false)")),
                Map.entry("limit", modelInteger("UTF-8 output byte budget (default 8192)", 1, MAX_OUTPUT_PAGE))),
                List.of("task_id"));
    }

    private static Map<String, Object> taskCancelModelSchema() {
        return modelSchema(Map.of("task_id", modelString("task_id", 1, 180)), List.of("task_id"));
    }

    static Map<String, Object> modelOutputSchema(String toolName) {
        var task = modelSchema(Map.of(
                "id", Map.of("type", "string"),
                "machine_id", Map.of("type", "string"),
                "kind", Map.of("type", "string"),
                "status", Map.of("type", "string", "enum", List.of(TaskStatus.QUEUED,
                        TaskStatus.DISPATCHING, TaskStatus.RUNNING, TaskStatus.CANCEL_REQUESTED,
                        TaskStatus.COMPLETED, TaskStatus.FAILED, TaskStatus.CANCELED)),
                "change_seq", Map.of("type", "integer"),
                "exit_code", Map.of("type", "integer"),
                "error", Map.of("type", "string")),
                List.of("id", "machine_id", "kind", "status", "change_seq"));
        task.put("additionalProperties", true);
        var hasStructuredData = "browser".equals(toolName) || "task_read".equals(toolName);
        var outputProps = new LinkedHashMap<String, Object>();
        outputProps.put("text", Map.of("type", "string"));
        if (hasStructuredData) {
            outputProps.put("data", Map.of("type", "object", "additionalProperties", true));
        }
        outputProps.put("cursor", Map.of("type", "integer"));
        outputProps.put("next_cursor", Map.of("type", "integer"));
        outputProps.put("more", Map.of("type", "boolean"));
        outputProps.put("total_bytes", Map.of("type", "integer"));
        outputProps.put("omitted_bytes", Map.of("type", "integer"));
        outputProps.put("encoding", Map.of("const", "UTF-8"));
        outputProps.put("source_encoding", Map.of("type", "string"));
        outputProps.put("decoding_error", Map.of("type", "boolean"));
        outputProps.put("pending_bytes", Map.of("type", "integer"));
        var output = modelSchema(outputProps, List.of("cursor", "next_cursor", "more"));
        if (hasStructuredData) {
            output.put("oneOf", exclusiveFields("text", "data"));
        }
        var transfer = modelSchema(Map.of(
                "transfer_id", Map.of("type", "string"),
                "artifact_id", Map.of("type", "string"),
                "status", Map.of("type", "string")), List.of("transfer_id", "artifact_id", "status"));
        transfer.put("additionalProperties", true);
        var file = modelSchema(Map.of(
                "artifact_id", Map.of("type", "string"),
                "download_url", Map.of("type", List.of("string", "null"))), List.of("artifact_id"));
        file.put("additionalProperties", true);
        var properties = new LinkedHashMap<String, Object>();
        if ("machines".equals(toolName)) {
            properties.put("machines", Map.of("type", "array", "items", Map.of("type", "object"), "maxItems", MAX_MACHINE_PAGE));
            properties.put("machine", Map.of("type", "object"));
            for (var key : List.of("offset", "limit", "total")) properties.put(key, Map.of("type", "integer"));
            properties.put("has_more", Map.of("type", "boolean"));
        } else if ("file_card".equals(toolName)) {
            properties.put("transfer", transfer);
            properties.put("file", file);
        } else {
            properties.put("task", task);
            if (!"task_cancel".equals(toolName)) {
                properties.put("failure", Map.of("type", "object", "additionalProperties", true));
                if ("files_read".equals(toolName) || "files_write".equals(toolName)) {
                    properties.put("result", Map.of("type", "object", "additionalProperties", true));
                } else {
                    properties.put("output", output);
                    if ("desktop_observe".equals(toolName) || "desktop_act".equals(toolName)
                            || "browser".equals(toolName) || "task_read".equals(toolName)) {
                        properties.put("artifact", Map.of("type", "object", "additionalProperties", true));
                    }
                    if ("task_read".equals(toolName)) {
                        properties.put("result", Map.of("type", "object", "additionalProperties", true));
                    }
                }
            }
            if ("artifact".equals(toolName) || "task_read".equals(toolName)) {
                properties.put("transfer", transfer);
                properties.put("file", file);
            }
            if ("artifact".equals(toolName)) {
                properties.put("delivery_mode", Map.of("const", "inline"));
            }
        }
        properties.put("next_hint", Map.of("type", "string"));
        properties.put("kind", Map.of("const", "error"));
        properties.put("error", Map.of("type", "object", "required", List.of("code", "message", "retryable"),
                "properties", Map.of("code", Map.of("type", "string"), "message", Map.of("type", "string"),
                        "retryable", Map.of("type", "boolean"), "hint", Map.of("type", "string")),
                "additionalProperties", true));
        var result = modelSchema(properties, List.of());
        var variants = new java.util.ArrayList<Map<String, Object>>();
        variants.add(Map.of("required", List.of("error")));
        if ("machines".equals(toolName)) {
            variants.add(Map.of("required", List.of("machines")));
            variants.add(Map.of("required", List.of("machine")));
        } else {
            variants.add(Map.of("required", List.of(Set.of("artifact", "file_card").contains(toolName) ? "transfer" : "task")));
        }
        result.put("anyOf", variants);
        result.put("additionalProperties", true);
        return result;
    }

    static McpSchema.CallToolResult machinesModel(AgentRegistry agents, McpAccessService access,
                                                  TaskOrigin origin, McpSchema.CallToolRequest request) {
        return machinesModel(agents, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult machinesModel(AgentRegistry agents, McpAccessService access,
                                                  TaskOrigin origin, Set<String> scopes,
                                                  McpSchema.CallToolRequest request) {
        try {
            var arguments = modelArguments(request);
            var operation = requiredModelString(arguments, "operation");
            if ("detail".equals(operation)) {
                rejectDisallowedFields(arguments, "machines detail", Set.of("operation", "machine_id"),
                        "machines(operation='detail') only accepts machine_id; use operation='list' for query/offset/limit.");
                var normalized = Map.<String, Object>of("machine_id", requiredModelString(arguments, "machine_id"));
                return machineInfoCore(agents, access, origin, scopes, modelRequest("machines", normalized));
            }
            if (!"list".equals(operation)) {
                throw new McpHintException("INVALID_ARGUMENT", "operation must be list or detail",
                        "Use machines(operation='list') to discover machines or machines(operation='detail', machine_id=...) for full runtime details.", false);
            }
            rejectDisallowedFields(arguments, "machines list", Set.of("operation", "query", "offset", "limit"),
                    "Use operation='detail' with machine_id to inspect a specific machine, or use query with operation='list'.");
            var normalized = new LinkedHashMap<String, Object>();
            copyIfPresent(arguments, normalized, "offset");
            copyIfPresent(arguments, normalized, "limit");
            copyIfPresent(arguments, normalized, "query");
            return machinesListCore(agents, access, origin, scopes, modelRequest("machines", normalized));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    static McpSchema.CallToolResult commandModel(AgentRegistry agents, TaskService tasks,
                                                 McpAccessService access,
                                                 TaskOrigin origin, McpSchema.CallToolRequest request) {
        return commandModel(agents, tasks, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult commandModel(AgentRegistry agents, TaskService tasks,
                                                 McpAccessService access,
                                                 TaskOrigin origin, Set<String> scopes,
                                                 McpSchema.CallToolRequest request) {
        try {
            var arguments = modelArguments(request);
            var normalized = new LinkedHashMap<String, Object>();
            normalized.put("machine_id", requiredModelString(arguments, "machine_id"));
            normalized.put("command", requiredModelString(arguments, "command"));
            copyIfPresent(arguments, normalized, "env");
            copyIfPresent(arguments, normalized, "shell_session");
            copyIfPresent(arguments, normalized, "close_session");
            copyIfPresent(arguments, normalized, "background");
            copyIfPresent(arguments, normalized, "startup_wait_ms");
            copyIfPresent(arguments, normalized, "source_encoding");
            copyIfPresent(arguments, normalized, "raw_output");
            copyIfPresent(arguments, normalized, "timeout_seconds");
            copyIfPresent(arguments, normalized, "wait_ms");
            copyIfPresent(arguments, normalized, "limit");
            normalized.put("idempotency_key", modelRetryKey(arguments));
            copyIfPresent(arguments, normalized, "cwd");
            return commandCore(agents, tasks, access, origin, scopes, modelRequest("command", normalized));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    static McpSchema.CallToolResult filesReadModel(AgentRegistry agents, TaskService tasks, McpAccessService access,
                                                   TaskOrigin origin, McpSchema.CallToolRequest request) {
        return filesReadModel(agents, tasks, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult filesReadModel(AgentRegistry agents, TaskService tasks, McpAccessService access,
                                                   TaskOrigin origin, Set<String> scopes,
                                                   McpSchema.CallToolRequest request) {
        return filesOperationModel(agents, tasks, access, origin, scopes, request, true);
    }

    static McpSchema.CallToolResult filesWriteModel(AgentRegistry agents, TaskService tasks, McpAccessService access,
                                                    TaskOrigin origin, McpSchema.CallToolRequest request) {
        return filesWriteModel(agents, tasks, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult filesWriteModel(AgentRegistry agents, TaskService tasks, McpAccessService access,
                                                    TaskOrigin origin, Set<String> scopes,
                                                    McpSchema.CallToolRequest request) {
        return filesOperationModel(agents, tasks, access, origin, scopes, request, false);
    }

    private static McpSchema.CallToolResult filesOperationModel(AgentRegistry agents, TaskService tasks,
                                                                McpAccessService access, TaskOrigin origin,
                                                                Set<String> scopes, McpSchema.CallToolRequest request,
                                                                boolean readOnly) {
        try {
            var arguments = modelArguments(request);
            var machineId = requiredModelString(arguments, "machine_id");
            var operation = requiredModelString(arguments, "operation").toLowerCase(java.util.Locale.ROOT);
            if (readOnly && FILE_WRITE_OPS.contains(operation)) {
                throw new McpHintException("INVALID_ARGUMENT",
                        "operation '" + operation + "' modifies the filesystem and is not allowed on files_read",
                        "Call files_write(machine_id='" + machineId + "', operation='" + operation + "', ...) instead.", false);
            }
            if (!readOnly && FileRequest.READ_ONLY.contains(operation)) {
                throw new McpHintException("INVALID_ARGUMENT",
                        "operation '" + operation + "' is read-only and belongs on files_read",
                        "Call files_read(machine_id='" + machineId + "', operation='" + operation + "', ...) instead.", false);
            }
            if (!FileRequest.FIELDS.containsKey(operation)) {
                var validOps = readOnly ? "roots, list, search, grep, stat, read" : "write, edit, mkdir, copy, move, delete, archive, extract";
                throw new McpHintException("INVALID_ARGUMENT", "unsupported file operation: " + operation,
                        "Use one of: " + validOps + ".", false);
            }
            authorizeMachineTool(agents, access, origin, scopes, machineId, "files");
            var wait = smartWaitMs(agents, machineId, optionalModelIntOrNull(arguments, "wait_ms", 0, 15000),
                    DEFAULT_ONLINE_WAIT_MS, 15000);
            var fileFields = new LinkedHashMap<String, Object>();
            arguments.forEach((key, value) -> {
                if (value != null && !Set.of("machine_id", "cwd", "wait_ms", "idempotency_key").contains(key)) {
                    fileFields.put(key, "operation".equals(key) ? operation : value);
                }
            });
            if (readOnly && !fileFields.containsKey("limit")) {
                if ("list".equals(operation) || "search".equals(operation)) {
                    fileFields.put("limit", DEFAULT_FILES_LIST_LIMIT);
                } else if ("grep".equals(operation)) {
                    fileFields.put("limit", 50);
                } else if ("read".equals(operation)) {
                    fileFields.put("limit", DEFAULT_OUTPUT_PAGE);
                }
            }
            FileRequest action;
            try {
                action = FileRequest.from(fileFields);
            } catch (IllegalArgumentException invalid) {
                var allowed = FileRequest.FIELDS.get(operation).stream().sorted().toList();
                throw new McpHintException("INVALID_ARGUMENT", invalid.getMessage(),
                        "Allowed fields for operation='" + operation + "': " + String.join(", ", allowed) + ".", false);
            }
            var task = FileOperationService.create(agents, tasks, origin, machineId, action,
                    asString(arguments.get("cwd")), modelRetryKey(arguments));
            if (wait > 0) task = tasks.waitForTerminal(origin, task.id(), Duration.ofMillis(wait));
            return taskResult(tasks, origin, task, 0, DEFAULT_OUTPUT_PAGE, false, true, false);
        } catch (InterruptedException canceled) { Thread.currentThread().interrupt(); return error(canceled); }
        catch (Exception failure) { return error(failure); }
    }

    static McpSchema.CallToolResult fileCardModel(AgentRegistry agents, TaskService tasks, McpAccessService access,
                                                  ArtifactTransferService transfers, TaskOrigin origin,
                                                  McpSchema.CallToolRequest request) {
        return fileCardModel(agents, tasks, access, transfers, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult fileCardModel(AgentRegistry agents, TaskService tasks, McpAccessService access,
                                                  ArtifactTransferService transfers, TaskOrigin origin,
                                                  Set<String> scopes, McpSchema.CallToolRequest request) {
        try {
            return artifactModel(agents, tasks, access, transfers, origin, scopes,
                    modelRequest("artifact", Map.of("operation", "read", "artifact_id", requiredModelString(modelArguments(request), "artifact_id"))));
        } catch (Exception failure) { return error(failure); }
    }

    static McpSchema.CallToolResult desktopObserveModel(AgentRegistry agents, TaskService tasks,
                                                        McpAccessService access, TaskOrigin origin,
                                                        McpSchema.CallToolRequest request) {
        return desktopObserveModel(agents, tasks, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult desktopObserveModel(AgentRegistry agents, TaskService tasks,
                                                        McpAccessService access, TaskOrigin origin,
                                                        Set<String> scopes, McpSchema.CallToolRequest request) {
        return desktopOperationModel(agents, tasks, access, origin, scopes, request, true);
    }

    static McpSchema.CallToolResult desktopActModel(AgentRegistry agents, TaskService tasks,
                                                    McpAccessService access, TaskOrigin origin,
                                                    McpSchema.CallToolRequest request) {
        return desktopActModel(agents, tasks, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult desktopActModel(AgentRegistry agents, TaskService tasks,
                                                    McpAccessService access, TaskOrigin origin,
                                                    Set<String> scopes, McpSchema.CallToolRequest request) {
        return desktopOperationModel(agents, tasks, access, origin, scopes, request, false);
    }

    private static McpSchema.CallToolResult desktopOperationModel(AgentRegistry agents, TaskService tasks,
                                                                  McpAccessService access, TaskOrigin origin,
                                                                  Set<String> scopes, McpSchema.CallToolRequest request,
                                                                  boolean observeOnly) {
        try {
            var arguments = modelArguments(request);
            var machineId = requiredModelString(arguments, "machine_id");
            var rawOp = requiredModelString(arguments, "operation").toLowerCase(java.util.Locale.ROOT);
            if (observeOnly && DESKTOP_ACT_OPS.contains(rawOp)) {
                throw new McpHintException("INVALID_ARGUMENT",
                        "operation '" + rawOp + "' modifies desktop state and is not allowed on desktop_observe",
                        "Call desktop_act(machine_id='" + machineId + "', operation='" + rawOp + "', ...) instead.", false);
            }
            if (!observeOnly && DESKTOP_OBSERVE_OPS.contains(rawOp)) {
                throw new McpHintException("INVALID_ARGUMENT",
                        "operation '" + rawOp + "' is read-only and belongs on desktop_observe",
                        "Call desktop_observe(machine_id='" + machineId + "', operation='" + rawOp + "', ...) instead.", false);
            }
            var validSet = observeOnly ? DESKTOP_OBSERVE_OPS : DESKTOP_ACT_OPS;
            if (!validSet.contains(rawOp)) {
                throw new McpHintException("INVALID_ARGUMENT", "unsupported desktop operation: " + rawOp,
                        "Allowed operations: " + String.join(", ", validSet.stream().sorted().toList()) + ".", false);
            }
            var allowedExtra = switch (rawOp) {
                case "screenshot" -> Set.of("screen", "max_width", "format", "quality");
                case "screenshot_region" -> Set.of("x", "y", "x2", "y2", "max_width", "format", "quality");
                case "ui_tree" -> Set.of("window_title");
                case "launch" -> Set.of("executable", "args", "cwd");
                case "click", "double_click", "right_click", "move" -> Set.of("x", "y", "ref", "coord_space");
                case "drag" -> Set.of("x", "y", "x2", "y2", "duration_ms", "coord_space");
                case "shortcut" -> Set.of("keys", "key");
                case "type" -> Set.of("text", "ref", "x", "y", "clear", "coord_space");
                case "clipboard_write" -> Set.of("text");
                case "focus" -> Set.of("window_title");
                default -> Set.<String>of();
            };
            var allowedFields = new java.util.LinkedHashSet<String>(
                    List.of("machine_id", "operation", "timeout_seconds", "wait_ms", "limit", "idempotency_key"));
            if (!observeOnly) allowedFields.add("cwd");
            allowedFields.addAll(allowedExtra);
            rejectDisallowedFields(arguments, "desktop operation '" + rawOp + "'", allowedFields,
                    "Allowed parameters for " + rawOp + ": " + String.join(", ", allowedExtra.stream().sorted().toList()) + ".");
            var normalized = new LinkedHashMap<String, Object>();
            normalized.put("operation", "shortcut".equals(rawOp) ? "key" : rawOp);
            normalized.put("machine_id", machineId);
            switch (rawOp) {
                case "launch" -> requiredModelString(arguments, "executable");
                case "click", "double_click", "right_click", "move" -> {
                    var refVal = asString(arguments.get("ref"));
                    if (refVal == null || refVal.isBlank()) {
                        requiredModelInt(arguments, "x", -100000, 100000,
                                rawOp + " requires either ref (from desktop_observe ui_tree) or integer coordinates x and y.");
                        requiredModelInt(arguments, "y", -100000, 100000,
                                rawOp + " requires either ref (from desktop_observe ui_tree) or integer coordinates x and y.");
                    }
                }
                case "drag" -> {
                    requiredModelInt(arguments, "x", -100000, 100000, "drag requires x, y, x2, and y2 coordinates.");
                    requiredModelInt(arguments, "y", -100000, 100000, "drag requires x, y, x2, and y2 coordinates.");
                    requiredModelInt(arguments, "x2", -100000, 100000, "drag requires x, y, x2, and y2 coordinates.");
                    requiredModelInt(arguments, "y2", -100000, 100000, "drag requires x, y, x2, and y2 coordinates.");
                }
                case "screenshot_region" -> {
                    var x = requiredModelInt(arguments, "x", -100000, 100000, "screenshot_region requires x, y, x2, and y2.");
                    var y = requiredModelInt(arguments, "y", -100000, 100000, "screenshot_region requires x, y, x2, and y2.");
                    var x2 = requiredModelInt(arguments, "x2", -100000, 100000, "screenshot_region requires x, y, x2, and y2.");
                    var y2 = requiredModelInt(arguments, "y2", -100000, 100000, "screenshot_region requires x, y, x2, and y2.");
                    if (x2 <= x || y2 <= y || (long) x2 - x > 16000 || (long) y2 - y > 16000) {
                        throw new McpHintException("INVALID_ARGUMENT",
                                "screenshot_region requires an ordered region within 16000x16000",
                                "Ensure x2 > x, y2 > y, and width/height <= 16000.", false);
                    }
                }
                case "shortcut" -> {
                    var hasKeys = arguments.get("keys") != null;
                    var hasKey = arguments.get("key") != null;
                    if (hasKeys == hasKey) {
                        throw new McpHintException("INVALID_ARGUMENT", "shortcut requires exactly one of keys or key",
                                "Pass either keys=['Control','S'] for a chord or key='Enter' for a single key.", false);
                    }
                }
                case "type" -> {
                    var value = arguments.get("text");
                    if (!(value instanceof String text) || text.isEmpty() || text.length() > 16384) {
                        throw new McpHintException("INVALID_ARGUMENT", "type requires text of 1 to 16384 characters",
                                "Pass non-empty text (<= 16384 chars), or use clipboard_write for larger/empty clipboard content.", false);
                    }
                }
                case "clipboard_write" -> {
                    var value = arguments.get("text");
                    if (!(value instanceof String text) || text.length() > 65536) {
                        throw new McpHintException("INVALID_ARGUMENT", "clipboard_write requires text up to 65536 characters",
                                "Pass text (empty string clears the clipboard).", false);
                    }
                }
                case "focus" -> requiredModelString(arguments, "window_title");
                default -> {}
            }
            for (var key : List.of("executable", "args", "text", "x", "y", "x2", "y2",
                    "duration_ms", "screen", "window_title", "max_width", "format", "quality",
                    "ref", "clear", "coord_space", "timeout_seconds", "wait_ms", "limit")) {
                copyIfPresent(arguments, normalized, key);
            }
            if (arguments.get("keys") != null) {
                var keys = stringList(arguments.get("keys"), "keys", 16, 64);
                normalized.put("key", String.join("+", keys));
            } else {
                copyIfPresent(arguments, normalized, "key");
            }
            normalized.put("idempotency_key", modelRetryKey(arguments));
            copyIfPresent(arguments, normalized, "cwd");
            return desktopCore(agents, tasks, access, origin, scopes, modelRequest("desktop", normalized));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    static McpSchema.CallToolResult browserModel(AgentRegistry agents, TaskService tasks,
                                                 McpAccessService access, TaskOrigin origin,
                                                 McpSchema.CallToolRequest request) {
        return browserModel(agents, tasks, access, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult browserModel(AgentRegistry agents, TaskService tasks,
                                                 McpAccessService access, TaskOrigin origin,
                                                 Set<String> scopes, McpSchema.CallToolRequest request) {
        try {
            var arguments = modelArguments(request);
            var machineId = requiredModelString(arguments, "machine_id");
            var action = requiredModelString(arguments, "action").toLowerCase(java.util.Locale.ROOT);
            if (!BROWSER_ACTIONS.contains(action)) {
                throw new McpHintException("INVALID_ARGUMENT", "unsupported browser action: " + action,
                        "Allowed actions: navigate, observe, click, fill, select, press, wait, extract, download, screenshot.", false);
            }
            var allowedExtra = switch (action) {
                case "navigate" -> Set.of("url");
                case "click", "extract", "download" -> Set.of("ref", "selector");
                case "fill" -> Set.of("ref", "selector", "text");
                case "select" -> Set.of("ref", "selector", "value");
                case "press" -> Set.of("ref", "selector", "keys");
                case "wait" -> Set.of("duration_ms");
                default -> Set.<String>of();
            };
            var allowedFields = new java.util.LinkedHashSet<String>(List.of(
                    "machine_id", "action", "action_timeout_ms", "include_snapshot", "detail",
                    "cwd", "timeout_seconds", "wait_ms", "limit", "idempotency_key"));
            allowedFields.addAll(allowedExtra);
            rejectDisallowedFields(arguments, "browser action '" + action + "'", allowedFields,
                    "Allowed action parameters for " + action + ": " + String.join(", ", allowedExtra.stream().sorted().toList()) + ".");
            var browserRequest = new LinkedHashMap<String, Object>();
            browserRequest.put("action", action);
            if (allowedExtra.contains("ref")) {
                var hasRef = arguments.get("ref") != null && !asString(arguments.get("ref")).isBlank();
                var hasSelector = arguments.get("selector") != null && !asString(arguments.get("selector")).isBlank();
                if (hasRef == hasSelector) {
                    throw new McpHintException("INVALID_ARGUMENT",
                            action + " requires exactly one of ref or selector",
                            "Pass ref from browser(action='observe') OR a CSS/text selector—not both.", false);
                }
                if (hasRef) browserRequest.put("ref", requiredModelString(arguments, "ref"));
                if (hasSelector) browserRequest.put("selector", requiredModelString(arguments, "selector"));
            }
            switch (action) {
                case "navigate" -> browserRequest.put("url", requiredModelString(arguments, "url"));
                case "fill" -> {
                    var value = arguments.get("text");
                    if (!(value instanceof String text)) {
                        throw new McpHintException("INVALID_ARGUMENT", "fill requires text",
                                "Pass text (empty string '' clears the input field).", false);
                    }
                    browserRequest.put("text", text);
                }
                case "select" -> browserRequest.put("value", requiredModelString(arguments, "value"));
                case "press" -> browserRequest.put("keys", stringList(arguments.get("keys"), "keys", 16, 64));
                case "wait" -> browserRequest.put("wait_ms", requiredModelInt(arguments, "duration_ms", 0, 15000,
                        "wait requires duration_ms (0..15000)."));
                default -> {}
            }
            var actionTimeoutMs = optionalModelIntOrNull(arguments, "action_timeout_ms", 1, 300000);
            if (actionTimeoutMs != null) browserRequest.put("timeout_ms", actionTimeoutMs);
            if (arguments.get("include_snapshot") != null) {
                if (!(arguments.get("include_snapshot") instanceof Boolean flag)) {
                    throw new IllegalArgumentException("include_snapshot must be a boolean");
                }
                browserRequest.put("include_snapshot", flag);
            }
            if (arguments.get("detail") != null) {
                if (!(arguments.get("detail") instanceof Boolean flag)) {
                    throw new IllegalArgumentException("detail must be a boolean");
                }
                browserRequest.put("detail", flag);
            }
            for (var field : List.of("url", "ref", "selector", "text", "value")) {
                var maximum = switch (field) {
                    case "url" -> 4096;
                    case "ref", "selector", "value" -> 2048;
                    default -> MAX_OUTPUT_PAGE;
                };
                var value = browserRequest.get(field);
                if (value instanceof String text && (text.indexOf('\0') >= 0
                        || text.getBytes(StandardCharsets.UTF_8).length > maximum)) {
                    throw new IllegalArgumentException(field + " exceeds its UTF-8 byte limit or contains NUL");
                }
            }
            var serialized = McpJsonDefaults.getMapper().writeValueAsString(browserRequest);
            if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_PAGE) {
                throw new IllegalArgumentException("browser request exceeds 65536 UTF-8 bytes");
            }
            var normalized = new LinkedHashMap<String, Object>();
            normalized.put("machine_id", machineId);
            normalized.put("command", serialized);
            copyIfPresent(arguments, normalized, "timeout_seconds");
            copyIfPresent(arguments, normalized, "wait_ms");
            copyIfPresent(arguments, normalized, "limit");
            normalized.put("idempotency_key", modelRetryKey(arguments));
            copyIfPresent(browserRequest, normalized, "detail");
            copyIfPresent(arguments, normalized, "cwd");
            return browserCore(agents, tasks, access, origin, scopes, modelRequest("browser", normalized));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    static McpSchema.CallToolResult artifactModel(AgentRegistry agents, TaskService tasks,
                                                  McpAccessService access, ArtifactTransferService transfers,
                                                  TaskOrigin origin, McpSchema.CallToolRequest request) {
        return artifactModel(agents, tasks, access, transfers, origin, Set.of(), request);
    }

    static McpSchema.CallToolResult artifactModel(AgentRegistry agents, TaskService tasks,
                                                  McpAccessService access, ArtifactTransferService transfers,
                                                  TaskOrigin origin, Set<String> scopes,
                                                  McpSchema.CallToolRequest request) {
        try {
            var arguments = modelArguments(request);
            var operation = requiredModelString(arguments, "operation");
            if ("read".equals(operation)) {
                rejectModelFields(arguments, operation, "machine_id", "file", "destination_path", "source_path",
                        "file_name", "mime_type", "expected_bytes", "expected_sha256", "overwrite",
                        "cwd", "idempotency_key", "wait_ms");
                var artifactId = asString(arguments.get("artifact_id"));
                var transferId = asString(arguments.get("transfer_id"));
                var hasArtifactId = artifactId != null && !artifactId.isBlank();
                var hasTransferId = transferId != null && !transferId.isBlank();
                if (hasArtifactId == hasTransferId) {
                    throw new McpHintException("INVALID_ARGUMENT", "read requires exactly one artifact_id or transfer_id",
                            "Pass either artifact_id or transfer_id from an earlier artifact/task_read result.", false);
                }
                if ((arguments.get("cursor") != null || arguments.get("limit") != null)
                        && !"inline".equalsIgnoreCase(asString(arguments.get("delivery_mode")))) {
                    throw new McpHintException("INVALID_ARGUMENT", "cursor and limit require delivery_mode='inline'",
                            "Pass delivery_mode='inline' when reading paged inline text with cursor or limit.", false);
                }
                var normalized = new LinkedHashMap<String, Object>();
                copyIfPresent(arguments, normalized, "artifact_id");
                copyIfPresent(arguments, normalized, "transfer_id");
                copyIfPresent(arguments, normalized, "delivery_mode");
                copyIfPresent(arguments, normalized, "cursor");
                copyIfPresent(arguments, normalized, "limit");
                return artifactReadCore(agents, access, transfers, origin, scopes, modelRequest("artifact", normalized));
            }
            if (!"put".equals(operation) && !"get".equals(operation)) {
                throw new McpHintException("INVALID_ARGUMENT", "operation must be put, get, or read",
                        "Use get to retrieve a file from a machine, put to upload a host file, or read to inspect an existing artifact_id.", false);
            }
            var normalized = new LinkedHashMap<String, Object>();
            normalized.put("machine_id", requiredModelString(arguments, "machine_id"));
            var retryKey = modelRetryKey(arguments);
            normalized.put("idempotency_key", retryKey.isBlank() ? java.util.UUID.randomUUID().toString() : retryKey);
            if ("put".equals(operation)) {
                rejectModelFields(arguments, operation, "source_path", "artifact_id", "transfer_id",
                        "delivery_mode", "cursor", "limit");
                normalized.put("file", requiredModelMap(arguments, "file"));
                normalized.put("destination_path", requiredModelString(arguments, "destination_path"));
                for (var key : List.of("file_name", "mime_type", "expected_bytes", "expected_sha256", "overwrite", "wait_ms")) {
                    copyIfPresent(arguments, normalized, key);
                }
                copyIfPresent(arguments, normalized, "cwd");
                return artifactPutCore(agents, tasks, access, transfers, origin, scopes, modelRequest("artifact", normalized));
            }
            rejectModelFields(arguments, operation, "file", "destination_path", "artifact_id", "transfer_id",
                    "expected_bytes", "expected_sha256", "overwrite", "cursor");
            if (arguments.get("limit") != null
                    && !"inline".equalsIgnoreCase(asString(arguments.get("delivery_mode")))) {
                throw new McpHintException("INVALID_ARGUMENT", "limit requires delivery_mode='inline'",
                        "Pass delivery_mode='inline' when bounding inline text from artifact(get).", false);
            }
            normalized.put("source_path", requiredModelString(arguments, "source_path"));
            for (var key : List.of("file_name", "mime_type", "delivery_mode", "wait_ms", "limit")) copyIfPresent(arguments, normalized, key);
            copyIfPresent(arguments, normalized, "cwd");
            return artifactGetCore(agents, tasks, access, transfers, origin, scopes, modelRequest("artifact", normalized));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    static McpSchema.CallToolResult taskReadModel(TaskService tasks, McpAccessService access,
                                                  TaskOrigin origin, McpSchema.CallToolRequest request) {
        return taskReadModel(tasks, access, null, origin, request);
    }

    static McpSchema.CallToolResult taskReadModel(TaskService tasks, McpAccessService access,
                                                  ArtifactTransferService transfers, TaskOrigin origin,
                                                  McpSchema.CallToolRequest request) {
        try {
            var arguments = modelArguments(request);
            var taskId = requiredModelString(arguments, "task_id");
            var tailBytes = optionalModelInt(arguments, "tail_bytes", 1, MAX_OUTPUT_PAGE, 0);
            if (tailBytes > 0 && arguments.get("cursor") != null) {
                throw new McpHintException("INVALID_ARGUMENT", "tail_bytes cannot be combined with cursor",
                        "Use tail_bytes to read the latest logs, or cursor (+ optional limit) to read forward.", false);
            }
            var cursor = optionalModelInt(arguments, "cursor", 0, Integer.MAX_VALUE, 0);
            var waitMs = optionalModelInt(arguments, "wait_ms", 0, 20000, 0);
            var changeSequence = optionalModelLong(arguments, "change_seq", 0L, Long.MAX_VALUE, -1L);
            var hasLimit = arguments.get("limit") != null;
            var limit = optionalModelInt(arguments, "limit", 1, MAX_OUTPUT_PAGE, DEFAULT_OUTPUT_PAGE);
            var effectiveTail = tailBytes > 0 && hasLimit ? Math.min(tailBytes, limit) : tailBytes;
            var detail = Boolean.TRUE.equals(arguments.get("detail"));
            var sourceEncoding = TaskOutputText.validateEncoding(asString(arguments.get("source_encoding")));
            var strictOutputSelector = arguments.get("cursor") != null || arguments.get("tail_bytes") != null
                    || arguments.get("source_encoding") != null;
            var anyOutputSelector = strictOutputSelector || hasLimit;
            var includeOutput = arguments.containsKey("include_output")
                    ? Boolean.TRUE.equals(arguments.get("include_output"))
                    : changeSequence < 0 || anyOutputSelector;
            if (!includeOutput && strictOutputSelector) {
                throw new McpHintException("INVALID_ARGUMENT",
                        "include_output=false cannot be combined with cursor, tail_bytes, or source_encoding",
                        "Omit include_output=false (or set include_output=true) when reading or decoding task output.", false);
            }
            var includeArtifact = Boolean.TRUE.equals(arguments.get("include_artifact"));
            var rawOutput = Boolean.TRUE.equals(arguments.get("raw_output"));
            var current = tasks.findFor(origin, taskId).orElseThrow(() -> new IllegalArgumentException("task not found"));
            access.authorizeTool(origin, current.machineId(), "task_read");
            // State/progress observation must not replay or be woken by old logs.
            var waitCursor = !includeOutput ? Long.MAX_VALUE : effectiveTail > 0 ? current.outputBytes() : cursor;
            if (waitMs > 0 && includeOutput && effectiveTail == 0 && "command".equals(current.command().kind().wireValue())) {
                var available = tasks.readTextOutput(origin, taskId, cursor, limit, sourceEncoding);
                if (available.pendingBytes() > 0 && available.nextCursor() == cursor && !available.more())
                    waitCursor = Long.MAX_VALUE;
            }
            var view = waitMs == 0 ? new TaskView(current)
                    : tasks.waitForChange(origin, taskId, waitCursor, changeSequence, Duration.ofMillis(waitMs));
            var outputCursor = effectiveTail > 0 ? Math.max(0L, view.outputBytes() - effectiveTail) : cursor;
            var result = taskResult(tasks, origin, view, outputCursor, effectiveTail > 0 ? effectiveTail : limit,
                    detail, includeOutput, includeArtifact, sourceEncoding, rawOutput);
            if (transfers == null || !TaskKind.FILE_TRANSFER.wireValue().equals(view.kind())) return result;
            var transfer = transfers.findByTask(taskId, origin).orElse(null);
            if (transfer == null) return result;
            @SuppressWarnings("unchecked")
            var payload = new LinkedHashMap<>((Map<String, Object>) result.structuredContent());
            payload.put("transfer", detail ? transferDetailMap(transfer, false) : transferMap(transfer));
            if (com.prodigalgal.remotecontrolmcp.protocol.FileTransferAction.AGENT_TO_WEB.equals(transfer.direction()) && fileReady(transfer)) {
                payload.put("file", artifactFileMap(transfer, transfers, origin));
            }
            return artifactHandleResult(payload);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return error(exception);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult taskCancelModel(TaskService tasks, McpAccessService access,
                                                            ArtifactTransferService transfers,
                                                            TaskOrigin origin, McpSchema.CallToolRequest request) {
        try {
            var arguments = modelArguments(request);
            var normalized = Map.<String, Object>of("task_id", requiredModelString(arguments, "task_id"));
            return taskCancelCore(tasks, access, transfers, origin, modelRequest("task_cancel", normalized));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static Map<String, Object> modelArguments(McpSchema.CallToolRequest request) {
        return request == null || request.arguments() == null ? Map.of() : request.arguments();
    }

    private static String requiredModelString(Map<String, Object> values, String key) {
        var value = asString(values.get(key));
        if (value == null || value.isBlank()) throw new IllegalArgumentException(key + " is required");
        return value.trim();
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requiredModelMap(Map<String, Object> values, String key) {
        var value = values.get(key);
        if (!(value instanceof Map<?, ?> raw)) throw new IllegalArgumentException(key + " must be an object");
        var result = new LinkedHashMap<String, Object>();
        raw.forEach((entryKey, entryValue) -> result.put(String.valueOf(entryKey), entryValue));
        return result;
    }

    private static void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        if (source.containsKey(key) && source.get(key) != null) target.put(key, source.get(key));
    }

    private static void rejectModelFields(Map<String, Object> arguments, String operation, String... fields) {
        for (var field : fields) {
            if (arguments.get(field) != null) {
                throw new IllegalArgumentException(field + " is not valid for artifact " + operation);
            }
        }
    }

    private static void rejectDisallowedFields(Map<String, Object> arguments, String context,
                                               Set<String> allowed, String hint) {
        for (var entry : arguments.entrySet()) {
            if (entry.getValue() != null && !allowed.contains(entry.getKey())) {
                throw new McpHintException("INVALID_ARGUMENT",
                        entry.getKey() + " is not valid for " + context, hint, false);
            }
        }
    }

    private static int requiredModelInt(Map<String, Object> values, String key, int min, int max, String hint) {
        var value = values.get(key);
        if (value == null) throw new McpHintException("INVALID_ARGUMENT", key + " is required", hint, false);
        if (!(value instanceof Number number)) throw new IllegalArgumentException(key + " must be an integer");
        var result = number.intValue();
        if (result < min || result > max) throw new IllegalArgumentException(key + " is outside the allowed range");
        return result;
    }

    private static Integer optionalModelIntOrNull(Map<String, Object> values, String key, int min, int max) {
        var value = values.get(key);
        if (value == null) return null;
        if (!(value instanceof Number number)) throw new IllegalArgumentException(key + " must be an integer");
        var result = number.intValue();
        if (result < min || result > max) throw new IllegalArgumentException(key + " is outside the allowed range");
        return result;
    }

    private static int optionalModelInt(Map<String, Object> values, String key, int min, int max, int fallback) {
        var value = values.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number number)) throw new IllegalArgumentException(key + " must be an integer");
        var result = number.intValue();
        if (result < min || result > max) throw new IllegalArgumentException(key + " is outside the allowed range");
        return result;
    }

    private static long optionalModelLong(Map<String, Object> values, String key, long min, long max, long fallback) {
        var value = values.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number number)) throw new IllegalArgumentException(key + " must be an integer");
        var result = number.longValue();
        if (result < min || result > max) throw new IllegalArgumentException(key + " is outside the allowed range");
        return result;
    }

    private static List<String> stringList(Object value, String key, int maxItems, int maxItemLength) {
        if (!(value instanceof List<?> raw)) throw new IllegalArgumentException(key + " must be an array");
        if (raw.size() < 1 || raw.size() > maxItems) throw new IllegalArgumentException(key + " has too many items");
        return raw.stream().map(item -> {
            var text = asString(item);
            if (text == null || text.isBlank() || text.length() > maxItemLength) throw new IllegalArgumentException(key + " contains an invalid item");
            return text.trim();
        }).toList();
    }

    static String modelRetryKey(Map<String, Object> values) {
        var explicit = asString(values.get("idempotency_key"));
        // Matching arguments can describe distinct intentional operations.
        return explicit == null ? "" : explicit.trim();
    }

    private static McpSchema.CallToolRequest modelRequest(String name, Map<String, Object> arguments) {
        return new McpSchema.CallToolRequest(name, arguments, Map.of());
    }

    private static McpSchema.CallToolResult artifactPutCore(AgentRegistry agents, TaskService tasks,
                                                        McpAccessService access, ArtifactTransferService transfers,
                                                        TaskOrigin origin, Set<String> scopes, McpSchema.CallToolRequest request) {
        try {
            var args = args(request, ArtifactPutCoreArgs.class);
            if (args.file() == null) throw new IllegalArgumentException("file is required");
            authorizeMachineTool(agents, access, origin, scopes, args.machineId(), "artifact");
            var waitMs = smartWaitMs(agents, args.machineId(), args.waitMs(), DEFAULT_ONLINE_WAIT_MS, 25000);
            var cwd = resolveCwd(agents, args.machineId(), args.cwd());
            var command = new TaskCommand("", TaskKind.FILE_TRANSFER, "file_transfer", null, cwd, Map.of(), 0, null, Instant.now(), null, 0, null);
            var create = new CreateTaskRequest(args.machineId(), command, args.idempotencyKey(),
                    null, "", "low", false, origin);
            var file = args.file();
            var name = firstNonBlank(args.fileName(), file.fileName());
            var mime = firstNonBlank(args.mimeType(), file.mimeType());
            var result = transfers.createWebToAgent(origin, create, file.fileId(), args.destinationPath(), name, mime,
                    URI.create(file.downloadUrl()), args.expectedBytes() == null ? file.bytes() : args.expectedBytes(),
                    firstNonBlank(args.expectedSha256(), file.sha256()), Boolean.TRUE.equals(args.overwrite()));
            var finalTask = waitMs == 0 ? result.task()
                    : tasks.waitForTerminal(origin, result.task().id(), Duration.ofMillis(waitMs));
            var finalTransfer = waitMs == 0 ? result.transfer()
                    : transfers.findByTransfer(result.transfer().transferId(), origin).orElse(result.transfer());
            var payload = new LinkedHashMap<String, Object>();
            payload.put("task", taskMap(finalTask));
            payload.put("transfer", transferMap(finalTransfer));
            if (!TaskStatus.terminal(finalTask.status())) {
                payload.put("next_hint", pendingTaskHint(finalTask, isMachineOffline(agents, args.machineId())));
            }
            return structuredJson(payload);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return error(exception);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult artifactGetCore(AgentRegistry agents, TaskService tasks,
                                                         McpAccessService access, ArtifactTransferService transfers,
                                                        TaskOrigin origin, Set<String> scopes, McpSchema.CallToolRequest request) {
        try {
            var args = args(request, ArtifactGetCoreArgs.class);
            var deliveryMode = normalizeDeliveryMode(args.deliveryMode());
            authorizeMachineTool(agents, access, origin, scopes, args.machineId(), "artifact");
            var waitMs = args.waitMs() == null && isMachineOffline(agents, args.machineId())
                    ? 0 : artifactWaitMs(deliveryMode, args.waitMs());
            var cwd = resolveCwd(agents, args.machineId(), args.cwd());
            var command = new TaskCommand("", TaskKind.FILE_TRANSFER, "file_transfer", null, cwd, Map.of(), 0, null, Instant.now(), null, 0, null);
            var create = new CreateTaskRequest(args.machineId(), command, args.idempotencyKey(),
                    null, "", "low", false, origin);
            var result = transfers.createAgentToWeb(origin, create, args.sourcePath(), args.fileName(), args.mimeType());
            var finalTask = waitMs == 0
                    ? result.task()
                    : tasks.waitForTerminal(origin, result.task().id(), Duration.ofMillis(waitMs));
            var finalTransfer = transfers.findByTransfer(result.transfer().transferId(), origin).orElse(result.transfer());
            var inline = inlineArtifactResult(finalTask, finalTransfer, deliveryMode, 0,
                    initialOutputLimit(args.limit()), transfers, origin);
            if (inline != null) return inline;
            var payload = new LinkedHashMap<String, Object>();
            payload.put("task", taskMap(finalTask));
            payload.put("transfer", transferMap(finalTransfer));
            if (fileReady(finalTransfer)) {
                payload.put("file", artifactFileMap(finalTransfer, transfers, origin));
            } else if (!TaskStatus.terminal(finalTask.status())) {
                payload.put("next_hint", pendingTaskHint(finalTask, isMachineOffline(agents, args.machineId())));
            }
            return artifactHandleResult(payload);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return error(exception);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult artifactReadCore(AgentRegistry agents, McpAccessService access,
                                                             ArtifactTransferService transfers,
                                                             TaskOrigin origin, Set<String> scopes,
                                                             McpSchema.CallToolRequest request) {
        try {
            var args = args(request, ArtifactReadCoreArgs.class);
            var deliveryMode = normalizeDeliveryMode(args.deliveryMode());
            var descriptor = args.artifactId() == null || args.artifactId().isBlank()
                    ? transfers.findByTransfer(args.transferId(), origin).orElseThrow(() -> new IllegalArgumentException("artifact or transfer id is required"))
                    : transfers.findByArtifact(args.artifactId(), origin).orElseThrow(() -> new IllegalArgumentException("artifact not found"));
            authorizeMachineTool(agents, access, origin, scopes, descriptor.machineId(), "artifact");
            var payload = new LinkedHashMap<String, Object>();
            payload.put("transfer", transferDetailMap(descriptor, fileReady(descriptor)));
            if (fileReady(descriptor)) {
                payload.put("file", artifactFileMap(descriptor, transfers, origin));
            }
            var inline = inlineArtifactResult(null, descriptor, deliveryMode,
                    args.cursor() == null ? 0L : args.cursor(), initialOutputLimit(args.limit()), transfers, origin);
            if (inline != null) return inline;
            return artifactHandleResult(payload);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult inlineArtifactResult(TaskView task,
                                                                  ArtifactTransferService.TransferDescriptor descriptor,
                                                                  String deliveryMode, long cursor, int limit,
                                                                  ArtifactTransferService transfers, TaskOrigin origin) {
        if (!fileReady(descriptor) || "async".equals(deliveryMode)
                || (task != null && !TaskStatus.COMPLETED.equals(task.status()))) return null;
        if ("inline".equals(deliveryMode) && isInlineText(descriptor.mimeType(), descriptor.fileName())) {
            var page = transfers.readTextPage(descriptor.artifactId(), origin, cursor, limit);
            if (page.isEmpty()) return null;
            var payload = new LinkedHashMap<String, Object>();
            if (task != null) payload.put("task", taskMap(task));
            payload.put("transfer", task == null ? transferDetailMap(descriptor, true) : transferMap(descriptor));
            payload.put("file", artifactFileMap(descriptor, transfers, origin));
            payload.put("delivery_mode", "inline");
            var value = page.get();
            payload.put("output", Map.of("text", new String(value.data(), StandardCharsets.UTF_8),
                    "cursor", value.cursor(), "next_cursor", value.nextCursor(), "more", value.more()));
            return artifactHandleResult(payload);
        }
        if (cursor != 0) throw new IllegalArgumentException("cursor is supported only for inline text");
        // Inspect metadata before opening bytes. Auto non-image delivery is a
        // handle, so it must not read and discard the entire object.
        if (!"inline".equals(deliveryMode) && !isInlineImage(descriptor.mimeType(), descriptor.bytes())) return null;
        var inline = transfers.readInlineContent(descriptor.artifactId(), origin, MAX_INLINE_CONTENT_BYTES);
        return inline.isEmpty() ? null : artifactInlineContentResult(task, descriptor, inline.get(), transfers, origin);
    }

    private static McpSchema.CallToolResult artifactInlineContentResult(TaskView task,
                                                                         ArtifactTransferService.TransferDescriptor descriptor,
                                                                         ArtifactTransferService.InlineArtifact inline,
                                                                         ArtifactTransferService transfers,
                                                                         TaskOrigin origin) {
        var payload = new LinkedHashMap<String, Object>();
        if (task != null) payload.put("task", taskMap(task));
        payload.put("transfer", task == null ? transferDetailMap(descriptor, true) : transferMap(descriptor));
        var file = artifactFileMap(descriptor, transfers, origin);
        file.put("mime_type", inline.mimeType());
        file.put("bytes", inline.data().length);
        file.put("sha256", inline.sha256());
        if (inline.fileName() != null && !inline.fileName().isBlank()) file.put("file_name", inline.fileName());
        payload.put("file", file);
        payload.put("delivery_mode", "inline");
        var builder = McpSchema.CallToolResult.builder()
                .structuredContent(payload)
                .addTextContent(jsonText(payload));
        var mime = inline.mimeType() == null || inline.mimeType().isBlank()
                ? "application/octet-stream" : inline.mimeType();
        if (mime.toLowerCase(java.util.Locale.ROOT).startsWith("image/")) {
            builder.addContent(McpSchema.ImageContent.builder(
                    java.util.Base64.getEncoder().encodeToString(inline.data()), mime).build());
        } else if (mime.toLowerCase(java.util.Locale.ROOT).startsWith("audio/")) {
            builder.addContent(McpSchema.AudioContent.builder(
                    java.util.Base64.getEncoder().encodeToString(inline.data()), mime).build());
        } else {
            var resource = McpSchema.BlobResourceContents.builder(
                            "artifact:" + inline.artifactId(),
                            java.util.Base64.getEncoder().encodeToString(inline.data()))
                    .mimeType(mime)
                    .build();
            builder.addContent(McpSchema.EmbeddedResource.builder(resource).build());
        }
        return builder.build();
    }

    private static boolean isInlineText(String mimeType, String fileName) {
        var mime = mimeType == null ? "" : mimeType.toLowerCase(java.util.Locale.ROOT);
        var name = fileName == null ? "" : fileName.toLowerCase(java.util.Locale.ROOT);
        return mime.startsWith("text/") || mime.contains("json") || mime.contains("xml")
                || mime.contains("yaml") || mime.contains("javascript") || mime.contains("markdown")
                || name.matches(".*\\.(txt|log|md|markdown|csv|json|ya?ml|toml|ini|xml|html?|css|js|ts|java|go|py|sh|ps1|sql)$");
    }

    private static String normalizeDeliveryMode(String value) {
        var mode = value == null || value.isBlank() ? "auto" : value.trim().toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("auto", "inline", "async").contains(mode)) {
            throw new IllegalArgumentException("delivery_mode must be auto, inline, or async");
        }
        return mode;
    }

    static int artifactWaitMs(String deliveryMode, Integer requested) {
        var bounded = requested == null ? ("async".equals(deliveryMode) ? 0 : "inline".equals(deliveryMode)
                ? DEFAULT_EXPLICIT_INLINE_WAIT_MS : DEFAULT_INLINE_ARTIFACT_WAIT_MS) : requested;
        if (bounded < 0 || bounded > 25000) throw new IllegalArgumentException("wait_ms must be between 0 and 25000");
        // MCP request timeout is 30 seconds; keep the synchronous branch below
        // that transport ceiling so a caller receives a structured fallback.
        return bounded;
    }

    static int smartWaitMs(AgentRegistry agents, String machineId, Integer requested, int onlineDefaultMs, int maxWaitMs) {
        if (requested != null) {
            if (requested < 0 || requested > maxWaitMs) {
                throw new IllegalArgumentException("wait_ms must be between 0 and " + maxWaitMs);
            }
            return requested;
        }
        return isMachineOffline(agents, machineId) ? 0 : onlineDefaultMs;
    }

    private static boolean isMachineOffline(AgentRegistry agents, String machineId) {
        if (agents == null || machineId == null || machineId.isBlank()) return true;
        return !agents.findMachine(machineId, Instant.now()).map(MachineView::online).orElse(false);
    }

    private static Map<String, Object> artifactFileMap(ArtifactTransferService.TransferDescriptor descriptor,
                                                        ArtifactTransferService transfers, TaskOrigin origin) {
        var waitForDelivery = !Set.of("ready", "delivered", "failed", "canceled")
                .contains(descriptor.status());
        var downloadUrl = descriptor.downloadUrl();
        if ((downloadUrl == null || downloadUrl.isBlank()) && waitForDelivery) {
            downloadUrl = transfers.publicUrl(descriptor.artifactId(), origin,
                    transfers.sessionForTask(descriptor.taskId()), "download");
        }
        var previewUrl = transfers.publicUrl(descriptor.artifactId(), origin,
                transfers.sessionForTask(descriptor.taskId()), "preview");
        if (waitForDelivery) {
            downloadUrl = withWaitQuery(downloadUrl);
            previewUrl = withWaitQuery(previewUrl);
        }
        var file = new LinkedHashMap<String, Object>();
        // This is an RCM artifact id, not a host-registered ChatGPT file id.
        file.put("artifact_id", descriptor.artifactId());
        file.put("download_url", downloadUrl);
        file.put("preview_url", previewUrl);
        file.put("file_name", descriptor.fileName());
        file.put("mime_type", descriptor.mimeType());
        file.put("bytes", descriptor.bytes());
        file.put("sha256", descriptor.sha256());
        return file;
    }

    private static String withWaitQuery(String url) {
        if (url == null || url.isBlank()) return url;
        return url + (url.indexOf('?') >= 0 ? '&' : '?') + "wait_ms=" + ARTIFACT_URL_WAIT_MS;
    }

    static Map<String, Object> transferMap(ArtifactTransferService.TransferDescriptor value) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("transfer_id", value.transferId());
        payload.put("artifact_id", value.artifactId());
        payload.put("status", value.status());
        if (value.bytes() > 0 && value.bytesTransferred() < value.bytes())
            payload.put("bytes", value.bytes());
        if (value.bytesTransferred() > 0 && (value.bytes() == 0 || value.bytesTransferred() < value.bytes()))
            payload.put("bytes_transferred", value.bytesTransferred());
        if (value.error() != null && !value.error().isBlank()) payload.put("error", compact(value.error(), 1024));
        return payload;
    }

    static Map<String, Object> transferDetailMap(ArtifactTransferService.TransferDescriptor value, boolean hasFile) {
        var payload = new LinkedHashMap<>(transferMap(value));
        payload.put("direction", value.direction());
        if (value.taskId() != null && !value.taskId().isBlank()) payload.put("task_id", value.taskId());
        if (value.machineId() != null && !value.machineId().isBlank()) payload.put("machine_id", value.machineId());
        if (!hasFile) {
            if (value.fileName() != null && !value.fileName().isBlank()) payload.put("file_name", value.fileName());
            if (value.mimeType() != null && !value.mimeType().isBlank()) payload.put("mime_type", value.mimeType());
            payload.put("bytes", value.bytes());
            if (value.sha256() != null && !value.sha256().isBlank()) payload.put("sha256", value.sha256());
        }
        return payload;
    }

    private static McpSchema.CallToolResult machinesListCore(AgentRegistry agents, McpAccessService access,
                                                             TaskOrigin origin, Set<String> scopes,
                                                             McpSchema.CallToolRequest request) {
        try {
            var args = args(request, MachinesCoreArgs.class);
            var offset = Math.max(0, args.offset() == null ? 0 : args.offset());
            var limit = args.limit() == null ? DEFAULT_MACHINE_PAGE : args.limit();
            if (limit < 1 || limit > MAX_MACHINE_PAGE) {
                throw new IllegalArgumentException("limit must be between 1 and " + MAX_MACHINE_PAGE);
            }
            var all = agents.listAllMachines(Instant.now());
            var query = args.query() == null ? "" : args.query().trim().toLowerCase(java.util.Locale.ROOT);
            if (query.length() > 256 || query.indexOf('\u0000') >= 0) throw new IllegalArgumentException("query is invalid");
            var visible = all.stream().filter(machine -> access.canReadMachine(origin, machine.id()))
                    .filter(machine -> query.isEmpty() || matchesMachineQuery(machine, query)).toList();
            var machines = offset >= visible.size() ? List.<MachineView>of()
                    : visible.subList(offset, Math.min(visible.size(), offset + limit));
            var values = machines.stream()
                    .map(machine -> machineSummary(machine, McpAccessService.visibleMcpTools(
                            access.grantedToolsForMachine(origin, machine.id()), scopes, machine.capabilities())))
                    .toList();
            var total = visible.size();
            var payload = new LinkedHashMap<String, Object>();
            payload.put("machines", values);
            payload.put("offset", offset);
            payload.put("limit", limit);
            payload.put("total", total);
            var hasMore = offset + values.size() < total;
            payload.put("has_more", hasMore);
            return json(payload);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static boolean matchesMachineQuery(MachineView machine, String query) {
        var tagsText = machine.tags() == null ? "" : String.join(" ", machine.tags());
        var searchable = String.join(" ",
                textOrEmpty(machine.id()),
                textOrEmpty(machine.name()),
                textOrEmpty(machine.hostname()),
                textOrEmpty(machine.os()),
                tagsText,
                textOrEmpty(machine.description())).toLowerCase(java.util.Locale.ROOT);
        return searchable.contains(query);
    }

    private static McpSchema.CallToolResult machineInfoCore(AgentRegistry agents, McpAccessService access,
                                                            TaskOrigin origin, Set<String> scopes,
                                                            McpSchema.CallToolRequest request) {
        try {
            var args = args(request, MachineInfoCoreArgs.class);
            if (!access.canReadMachine(origin, args.machineId())) {
                throw new McpHintException("FORBIDDEN", "MCP credential cannot access this machine",
                        "Call machines(operation='list') to inspect the machines authorized for this credential.", false);
            }
            var machine = agents.findMachine(args.machineId(), Instant.now()).orElseThrow(() -> new IllegalArgumentException("machine not found"));
            var allowedTools = McpAccessService.visibleMcpTools(
                    access.grantedToolsForMachine(origin, machine.id()), scopes, machine.capabilities());
            return json(Map.of("machine", machineMap(machine, allowedTools)));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult commandCore(AgentRegistry agents, TaskService tasks,
                                                         McpAccessService access,
                                                         TaskOrigin origin, Set<String> scopes,
                                                         McpSchema.CallToolRequest request) {
        try {
            var args = args(request, CommandCoreArgs.class);
            var limit = initialOutputLimit(args.limit());
            var sourceEncoding = TaskOutputText.validateEncoding(args.sourceEncoding());
            authorizeMachineTool(agents, access, origin, scopes, args.machineId(), "command");
            var background = Boolean.TRUE.equals(args.background());
            var startupWaitMs = args.startupWaitMs() == null ? 1500 : args.startupWaitMs();
            if (startupWaitMs < 200 || startupWaitMs > 10000) {
                throw new IllegalArgumentException("startup_wait_ms must be between 200 and 10000");
            }
            var waitMs = smartWaitMs(agents, args.machineId(), args.waitMs(), DEFAULT_ONLINE_WAIT_MS, 15000);
            var timeout = args.timeoutSeconds() == null ? 0 : args.timeoutSeconds();
            var cwd = resolveCwd(agents, args.machineId(), args.cwd());
            var taskEnv = new LinkedHashMap<String, String>();
            if (args.env() != null) {
                args.env().forEach((k, v) -> {
                    if (k != null && !k.startsWith("__RCM_") && v != null) taskEnv.put(k, v);
                });
            }
            if (args.shellSession() != null && !args.shellSession().isBlank()) {
                var rawSession = args.shellSession().trim();
                if (!rawSession.matches("^[A-Za-z0-9._-]{1,64}$")) {
                    throw new IllegalArgumentException("shell_session must match ^[A-Za-z0-9._-]{1,64}$");
                }
                var principalPrefix = origin == null || origin.principalId() == null ? "default" : origin.principalId();
                taskEnv.put("__RCM_SHELL_SESSION", principalPrefix + ":" + rawSession);
                if (Boolean.TRUE.equals(args.closeSession())) {
                    taskEnv.put("__RCM_SHELL_SESSION_CLOSE", "true");
                }
            }
            var command = new com.prodigalgal.remotecontrolmcp.protocol.TaskCommand("", com.prodigalgal.remotecontrolmcp.protocol.TaskKind.COMMAND,
                    null, args.command(), cwd, taskEnv, timeout, null, Instant.now(), null, 0, null);
            var task = tasks.create(new CreateTaskRequest(args.machineId(), command, args.idempotencyKey(),
                    null, "", "low", false, origin), "mcp", origin);
            if (background) {
                var offline = isMachineOffline(agents, args.machineId());
                if (!offline) {
                    var dispatchDeadline = System.nanoTime() + Duration.ofMillis(Math.max(waitMs, DEFAULT_ONLINE_WAIT_MS)).toNanos();
                    var view = task;
                    while ((TaskStatus.QUEUED.equals(view.status()) || TaskStatus.DISPATCHING.equals(view.status()))
                            && System.nanoTime() < dispatchDeadline) {
                        var remainingMs = Math.max(1L, Duration.ofNanos(dispatchDeadline - System.nanoTime()).toMillis());
                        view = tasks.waitForChange(origin, task.id(), Long.MAX_VALUE, view.changeSequence(), Duration.ofMillis(remainingMs));
                    }
                    if (!TaskStatus.terminal(view.status()) && TaskStatus.RUNNING.equals(view.status())) {
                        view = tasks.waitForTerminal(origin, task.id(), Duration.ofMillis(startupWaitMs));
                    }
                    if (TaskStatus.terminal(view.status())) {
                        var cursor = TaskStatus.FAILED.equals(view.status()) ? Math.max(0L, view.outputBytes() - limit) : 0L;
                        return taskResult(tasks, origin, view, cursor, limit, false, true, true,
                                sourceEncoding, Boolean.TRUE.equals(args.rawOutput()));
                    }
                    return backgroundTaskResult(tasks, origin, view, limit, sourceEncoding, Boolean.TRUE.equals(args.rawOutput()), false);
                }
                return backgroundTaskResult(tasks, origin, task, limit, sourceEncoding, Boolean.TRUE.equals(args.rawOutput()), true);
            }
            if (waitMs > 0) {
                var view = tasks.waitForTerminal(origin, task.id(), Duration.ofMillis(waitMs));
                var cursor = TaskStatus.FAILED.equals(view.status()) ? Math.max(0L, view.outputBytes() - limit) : 0L;
                return taskResult(tasks, origin, view, cursor, limit, false, true, true,
                        sourceEncoding, Boolean.TRUE.equals(args.rawOutput()));
            }
            var payload = new LinkedHashMap<String, Object>();
            payload.put("task", taskMap(task));
            payload.put("next_hint", pendingTaskHint(task, isMachineOffline(agents, args.machineId())));
            return json(payload);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return error(exception);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult backgroundTaskResult(TaskService tasks, TaskOrigin origin,
                                                                 TaskView view, int limit,
                                                                 String sourceEncoding, boolean rawOutput,
                                                                 boolean offline) {
        var base = taskResult(tasks, origin, view, 0L, limit, false, true, true, sourceEncoding, rawOutput);
        if (base.isError() != null && base.isError()) return base;
        if (base.structuredContent() instanceof Map<?, ?> structured) {
            @SuppressWarnings("unchecked")
            var mutable = new LinkedHashMap<String, Object>((Map<String, Object>) structured);
            if (mutable.get("task") instanceof Map<?, ?> tMap) {
                @SuppressWarnings("unchecked")
                var taskCopy = new LinkedHashMap<String, Object>((Map<String, Object>) tMap);
                taskCopy.put("background", true);
                mutable.put("task", taskCopy);
            }
            var pidText = "pid".equals(view.progressUnit()) && view.progressCurrent() != null
                    ? " (pid=" + view.progressCurrent() + ")" : "";
            mutable.put("next_hint", offline
                    ? "Machine is offline; background command is queued (" + view.id() + ")."
                    : "Managed background process is " + view.status() + pidText
                    + ". Read incremental logs with task_read(task_id='" + view.id()
                    + "', cursor=...) or stop cleanly with task_cancel(task_id='" + view.id() + "').");
            return json(mutable);
        }
        return base;
    }

    private static McpSchema.CallToolResult browserCore(AgentRegistry agents, TaskService tasks,
                                                    McpAccessService access,
                                                    TaskOrigin origin, Set<String> scopes,
                                                    McpSchema.CallToolRequest request) {
        try {
            var args = args(request, BrowserCoreArgs.class);
            var limit = initialOutputLimit(args.limit());
            authorizeMachineTool(agents, access, origin, scopes, args.machineId(), "browser");
            var waitMs = smartWaitMs(agents, args.machineId(), args.waitMs(), DEFAULT_ONLINE_WAIT_MS, 15000);
            var machine = agents.findMachine(args.machineId(), Instant.now()).orElseThrow(() -> new IllegalArgumentException("machine not found"));
            if (!machine.capabilities().contains("browser")) throw new IllegalArgumentException("machine does not advertise browser capability");
            var timeout = args.timeoutSeconds() == null ? 300 : args.timeoutSeconds();
            var cwd = resolveCwd(agents, args.machineId(), args.cwd());
            var command = new com.prodigalgal.remotecontrolmcp.protocol.TaskCommand("", com.prodigalgal.remotecontrolmcp.protocol.TaskKind.BROWSER,
                    "browser", args.command(), cwd, Map.of(), timeout, null, Instant.now(), null, 0, null);
            var created = tasks.create(new CreateTaskRequest(args.machineId(), command, args.idempotencyKey(),
                    null, "", "low", false, origin), "mcp", origin);
            if (waitMs > 0) return immediateTaskResult(tasks, origin,
                    tasks.waitForTerminal(origin, created.id(), Duration.ofMillis(waitMs)), limit, Boolean.TRUE.equals(args.detail()));
            var payload = new LinkedHashMap<String, Object>();
            payload.put("task", taskMap(created));
            payload.put("next_hint", pendingTaskHint(created, !machine.online()));
            return json(payload);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return error(exception);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static McpSchema.CallToolResult desktopCore(AgentRegistry agents, TaskService tasks,
                                                    McpAccessService access,
                                                    TaskOrigin origin, Set<String> scopes,
                                                    McpSchema.CallToolRequest request) {
        try {
            var args = args(request, DesktopCoreArgs.class);
            var operation = args.operation() == null ? "" : args.operation().trim().toLowerCase(java.util.Locale.ROOT);
            var limit = initialOutputLimit(args.limit());
            if (!"screenshot".equals(operation) && !"screenshot_region".equals(operation) && !"screens".equals(operation)
                    && !"windows".equals(operation) && !"ui_tree".equals(operation) && !"launch".equals(operation)
                    && !"click".equals(operation) && !"double_click".equals(operation) && !"right_click".equals(operation)
                    && !"move".equals(operation) && !"drag".equals(operation) && !"key".equals(operation)
                    && !"type".equals(operation) && !"clipboard_read".equals(operation)
                    && !"clipboard_write".equals(operation) && !"focus".equals(operation)) {
                throw new IllegalArgumentException("unsupported desktop operation");
            }
            authorizeMachineTool(agents, access, origin, scopes, args.machineId(), "desktop");
            var waitMs = smartWaitMs(agents, args.machineId(), args.waitMs(), DEFAULT_ONLINE_WAIT_MS, 15000);
            var machine = agents.findMachine(args.machineId(), Instant.now()).orElseThrow(() -> new IllegalArgumentException("machine not found"));
            if (!machine.capabilities().contains("desktop")) throw new IllegalArgumentException("machine does not advertise desktop capability");
            var timeout = args.timeoutSeconds() == null ? 30 : args.timeoutSeconds();
            var cwd = resolveCwd(agents, args.machineId(), args.cwd());
            var action = new com.prodigalgal.remotecontrolmcp.protocol.TaskCommand.DesktopAction(operation,
                    args.executable(), args.args(), cwd, args.text(), args.x(), args.y(), args.key(),
                    args.x2(), args.y2(), args.durationMs(), args.screen(), args.windowTitle(),
                    args.maxWidth(), args.format(), args.quality(), args.ref(), args.clear(), args.coordSpace());
            var command = new com.prodigalgal.remotecontrolmcp.protocol.TaskCommand("", com.prodigalgal.remotecontrolmcp.protocol.TaskKind.DESKTOP,
                    "desktop", null, cwd, Map.of(), timeout, action, Instant.now(), null, 0, null);
            var created = tasks.create(new CreateTaskRequest(args.machineId(), command, args.idempotencyKey(),
                    null, "", "low", false, origin), "mcp", origin);
            if (waitMs > 0) return immediateTaskResult(tasks, origin,
                    tasks.waitForTerminal(origin, created.id(), Duration.ofMillis(waitMs)), limit);
            var payload = new LinkedHashMap<String, Object>();
            payload.put("task", taskMap(created));
            payload.put("next_hint", pendingTaskHint(created, !machine.online()));
            return json(payload);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return error(exception);
        } catch (Exception exception) {
            return error(exception);
        }
    }

    private static String jsonText(Object value) {
        try {
            return boundedJsonText(value);
        } catch (IOException exception) {
            return "{\"message\":\"response omitted; use task_read cursor or the Console detail endpoint\"}";
        }
    }

    private static McpSchema.CallToolResult taskCancelCore(TaskService tasks, McpAccessService access,
                                                       ArtifactTransferService transfers,
                                                       TaskOrigin origin, McpSchema.CallToolRequest request) {
        try {
            var args = args(request, TaskCancelCoreArgs.class);
            var task = tasks.findFor(origin, args.taskId()).orElseThrow(() -> new IllegalArgumentException("task not found"));
            access.authorizeTool(origin, task.machineId(), "task_cancel");
            var canceled = tasks.cancel(origin, args.taskId());
            if (transfers != null && TaskStatus.CANCELED.equals(canceled.status())) {
                transfers.cancelForTask(canceled.id());
            }
            return json(Map.of("task", taskMap(canceled)));
        } catch (Exception exception) {
            return error(exception);
        }
    }

    static McpSchema.CallToolResult immediateTaskResult(TaskService tasks, TaskOrigin origin,
                                                          TaskView view) {
        return immediateTaskResult(tasks, origin, view, DEFAULT_OUTPUT_PAGE);
    }

    private static int initialOutputLimit(Integer requested) {
        if (requested != null && (requested < 1 || requested > MAX_OUTPUT_PAGE))
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_OUTPUT_PAGE);
        return requested == null ? DEFAULT_OUTPUT_PAGE : requested;
    }

    static McpSchema.CallToolResult immediateTaskResult(TaskService tasks, TaskOrigin origin,
                                                        TaskView view, int limit) {
        return immediateTaskResult(tasks, origin, view, limit, false);
    }

    static McpSchema.CallToolResult immediateTaskResult(TaskService tasks, TaskOrigin origin,
                                                        TaskView view, int limit, boolean detail) {
        // Failed short-wait calls should show the useful end of a long log in
        // the same response. task_read(cursor=0) still explicitly reads its start.
        var cursor = TaskStatus.FAILED.equals(view.status())
                ? Math.max(0L, view.outputBytes() - limit) : 0L;
        if ("browser".equals(view.kind())) cursor = 0;
        return taskResult(tasks, origin, view, cursor, limit, detail, true, true);
    }

    static McpSchema.CallToolResult taskResult(TaskService tasks, TaskOrigin origin,
                                                 TaskView view, long cursor, int limit) {
        return taskResult(tasks, origin, view, cursor, limit, false);
    }

    static McpSchema.CallToolResult taskResult(TaskService tasks, TaskOrigin origin,
                                                TaskView view, long cursor, int limit, boolean detail) {
        return taskResult(tasks, origin, view, cursor, limit, detail, true, false);
    }

    static McpSchema.CallToolResult taskResult(TaskService tasks, TaskOrigin origin,
                                              TaskView view, long cursor, int limit, boolean detail,
                                              boolean includeOutput, boolean includeArtifact) {
        return taskResult(tasks, origin, view, cursor, limit, detail, includeOutput, includeArtifact, "auto");
    }

    static McpSchema.CallToolResult taskResult(TaskService tasks, TaskOrigin origin,
                                              TaskView view, long cursor, int limit, boolean detail,
                                              boolean includeOutput, boolean includeArtifact, String sourceEncoding) {
        return taskResult(tasks, origin, view, cursor, limit, detail, includeOutput, includeArtifact, sourceEncoding, false);
    }

    static McpSchema.CallToolResult taskResult(TaskService tasks, TaskOrigin origin,
                                              TaskView view, long cursor, int limit, boolean detail,
                                              boolean includeOutput, boolean includeArtifact, String sourceEncoding,
                                              boolean rawOutput) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("task", detail ? taskDetailMap(view) : taskMap(view));
        if (TaskStatus.FAILED.equals(view.status())) {
            payload.put("failure", Map.of("code", "TASK_FAILED", "message", view.error() == null ? "task failed" : view.error(),
                    "retryable", false, "outcome_unknown", view.error() != null && view.error().contains("outcome unknown")));
        }
        if (includeOutput && "files".equals(view.kind())) {
            var fileResult = FileOperationService.result(tasks, origin, view);
            if (fileResult != null) {
                payload.put("result", fileResult);
                if (Boolean.TRUE.equals(fileResult.get("has_more"))) {
                    if (fileResult.get("next_offset") != null) {
                        payload.put("next_hint", "More entries available; call files_read with offset=" + fileResult.get("next_offset") + ".");
                    } else if (fileResult.get("next_cursor") != null) {
                        payload.put("next_hint", "More file text available; call files_read(operation='read') with offset=" + fileResult.get("next_cursor") + ".");
                    }
                }
            } else if (!TaskStatus.terminal(view.status())) {
                payload.put("next_hint", pendingTaskHint(view, false));
            }
            return json(payload);
        }
        var hasMoreOutput = false;
        var nextCursorForHint = 0L;
        if (includeOutput) {
            var structuredBrowser = "browser".equals(view.kind()) && cursor == 0;
            var page = structuredBrowser ? tasks.readOutput(origin, view.id(), cursor, MAX_OUTPUT_PAGE) : null;
            Map<String, Object> browserData = null;
            if (structuredBrowser && page.data().length > 0 && !page.more() && !view.outputTruncated()) {
                try {
                    var parsed = McpJsonDefaults.getMapper().readValue(new String(page.data(), StandardCharsets.UTF_8),
                            new io.modelcontextprotocol.json.TypeRef<Map<String, Object>>() {});
                    if (parsed != null) browserData = compactBrowserOutput(parsed, limit, detail);
                } catch (IOException ignored) {
                    // An older/custom adapter can return plain text.
                }
            }
            if (browserData == null) {
                var text = tasks.readTextOutput(origin, view.id(), cursor, limit,
                        "command".equals(view.kind()) ? sourceEncoding : "UTF-8");
                if (!text.text().isEmpty() || text.more() || text.pendingBytes() > 0 || text.nextCursor() > cursor) {
                    var output = new LinkedHashMap<String, Object>();
                    var rendered = ("command".equals(view.kind()) && !rawOutput)
                            ? McpOutputSanitizer.sanitize(text.text()) : text.text();
                    output.put("text", rendered);
                    output.put("encoding", "UTF-8");
                    output.put("source_encoding", text.sourceEncoding());
                    if (text.decodingError()) output.put("decoding_error", true);
                    if (text.pendingBytes() > 0) output.put("pending_bytes", text.pendingBytes());
                    output.put("cursor", text.cursor());
                    output.put("next_cursor", text.nextCursor());
                    output.put("more", text.more());
                    if (view.outputBytes() > 0 && (text.more() || text.cursor() > 0)) {
                        output.put("total_bytes", view.outputBytes());
                        var omitted = Math.max(0L, view.outputBytes() - Math.max(0L, text.nextCursor() - text.cursor()));
                        if (omitted > 0) output.put("omitted_bytes", omitted);
                    }
                    payload.put("output", output);
                    if (text.more()) {
                        hasMoreOutput = true;
                        nextCursorForHint = text.nextCursor();
                    }
                }
            } else if (page.data().length > 0 || page.more()) {
                var output = new LinkedHashMap<String, Object>();
                output.put("data", browserData);
                output.put("cursor", page.cursor());
                output.put("next_cursor", page.nextCursor());
                output.put("more", page.more());
                if (view.outputBytes() > 0 && page.more()) {
                    output.put("total_bytes", view.outputBytes());
                    var omitted = Math.max(0L, view.outputBytes() - Math.max(0L, page.nextCursor() - page.cursor()));
                    if (omitted > 0) output.put("omitted_bytes", omitted);
                }
                payload.put("output", output);
                if (page.more()) {
                    hasMoreOutput = true;
                    nextCursorForHint = page.nextCursor();
                }
            }
        }
        // Browser and desktop tasks can finish with a screenshot or another
        // bounded artifact. Return metadata for every artifact, and inline only
        // compact image bytes bounded by MAX_INLINE_IMAGE_BYTES (default 1.5 MiB)
        // so one large screenshot never crowds out the conversation context.
        if (view.artifactBytes() <= 0) {
            if (!TaskStatus.terminal(view.status())) {
                payload.put("next_hint", pendingTaskHint(view, false));
            } else if (hasMoreOutput) {
                var remaining = Math.max(0L, view.outputBytes() - nextCursorForHint);
                payload.put("next_hint", remaining > 0
                        ? remaining + " bytes remaining (total " + view.outputBytes()
                                + "); call task_read(task_id='" + view.id() + "', cursor="
                                + nextCursorForHint + ") or tail_bytes=4096 for the end."
                        : "More output is available; call task_read(task_id='" + view.id()
                                + "', cursor=" + nextCursorForHint + ") or tail_bytes=4096 for the end.");
            }
            return json(payload);
        }
        var metadata = new LinkedHashMap<String, Object>();
        metadata.put("sha256", view.artifactSha256());
        metadata.put("bytes", view.artifactBytes());
        metadata.put("mime_type", view.artifactMime());
        var imageMime = view.artifactMime() != null
                && view.artifactMime().toLowerCase(java.util.Locale.ROOT).startsWith("image/");
        var fitsInlineImage = isInlineImage(view.artifactMime(), view.artifactBytes());
        var inlineImage = includeArtifact && fitsInlineImage;
        if (inlineImage) metadata.put("inline", true);
        if (imageMime && !fitsInlineImage && view.artifactBytes() > MAX_INLINE_IMAGE_BYTES) {
            metadata.put("inline_skipped_reason", "exceeds_inline_budget");
            metadata.put("max_inline_bytes", MAX_INLINE_IMAGE_BYTES);
        }
        payload.put("artifact", metadata);
        if (!inlineImage) {
            if (!TaskStatus.terminal(view.status())) {
                payload.put("next_hint", pendingTaskHint(view, false));
            } else if (fitsInlineImage) {
                payload.put("next_hint", "Image artifact ready; call task_read(task_id='" + view.id()
                        + "', include_artifact=true) to inspect the image.");
            } else if (imageMime && view.artifactBytes() > MAX_INLINE_IMAGE_BYTES) {
                payload.put("next_hint", "Image (" + view.artifactBytes() + " bytes) exceeds the "
                        + MAX_INLINE_IMAGE_BYTES + "-byte inline context budget; use desktop_observe(operation='screenshot_region') for a smaller region or inspect it in Console.");
            }
            return json(payload);
        }
        var artifact = tasks.readArtifact(origin, view.id());
        if (artifact.isEmpty()) return json(payload);
        var value = artifact.get();
        metadata.put("sha256", value.sha256());
        metadata.put("bytes", value.data().length);
        metadata.put("mime_type", value.mimeType());
        if (!isInlineImage(value.mimeType(), value.data().length)) {
            metadata.remove("inline");
            return json(payload);
        }
        var text = jsonText(payload);
        return McpSchema.CallToolResult.builder()
                .structuredContent(payload)
                .addTextContent(text)
                .addContent(McpSchema.ImageContent.builder(
                        java.util.Base64.getEncoder().encodeToString(value.data()), value.mimeType()).build())
                .build();
    }

    static Map<String, Object> compactBrowserOutput(Map<String, Object> full, int limit, boolean detail)
            throws IOException {
        var value = new LinkedHashMap<>(full);
        if (!detail && value.remove("diagnostics") != null) value.put("detail_available", true);
        if (browserOutputBytes(value) <= limit) return value;
        value.put("truncated", true);
        value.put("detail_available", true);
        if (value.remove("diagnostics") != null && browserOutputBytes(value) <= limit) return value;
        for (var key : List.of("snapshot", "text")) {
            while (browserOutputBytes(value) > limit && value.get(key) instanceof String text && !text.isEmpty()) {
                var end = text.length() / 2;
                if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
                if (end == 0) value.remove(key);
                else value.put(key, text.substring(0, end));
            }
        }
        for (var key : List.of("elements", "warnings")) {
            if (value.get(key) instanceof List<?> entries) {
                var bounded = new java.util.ArrayList<>(entries);
                value.put(key, bounded);
                while (browserOutputBytes(value) > limit && !bounded.isEmpty()) bounded.removeLast();
            }
        }
        if (browserOutputBytes(value) > limit) {
            // Very small caller budgets still return an intact omission marker.
            return Map.of("truncated", true, "detail_available", true);
        }
        return value;
    }

    private static int browserOutputBytes(Map<String, Object> value) throws IOException {
        return McpJsonDefaults.getMapper().writeValueAsString(value).getBytes(StandardCharsets.UTF_8).length;
    }

    private static List<String> oauthScopesForTool(String name) {
        return switch (name) {
            case "machines", "files_read", "desktop_observe", "task_read", "file_card" -> List.of("mcp:read");
            case "artifact" -> List.of("mcp:read", "mcp:execute");
            default -> List.of("mcp:execute");
        };
    }

    static int resolveInlineImageLimit(Map<String, String> environment) {
        if (environment == null) return DEFAULT_INLINE_IMAGE_BYTES;
        var raw = environment.get("RCM_CENTER_MCP_MAX_INLINE_IMAGE_BYTES");
        if (raw == null || raw.isBlank()) return DEFAULT_INLINE_IMAGE_BYTES;
        try {
            var parsed = Long.parseLong(raw.trim());
            if (parsed < MIN_INLINE_IMAGE_BYTES) return MIN_INLINE_IMAGE_BYTES;
            if (parsed > MAX_CONFIGURABLE_INLINE_IMAGE_BYTES) return MAX_CONFIGURABLE_INLINE_IMAGE_BYTES;
            return (int) parsed;
        } catch (NumberFormatException ignored) {
            return DEFAULT_INLINE_IMAGE_BYTES;
        }
    }

    static boolean isInlineImage(String mimeType, long bytes) {
        return isInlineImage(mimeType, bytes, MAX_INLINE_IMAGE_BYTES);
    }

    static boolean isInlineImage(String mimeType, long bytes, int maxBytes) {
        return mimeType != null && mimeType.toLowerCase(java.util.Locale.ROOT).startsWith("image/")
                && bytes > 0 && bytes <= maxBytes;
    }

    /**
     * Compact machine discovery card for routing: includes semantic tags,
     * description, credential-authorized tools, and minimal environment hints
     * without copying full runtime budgets or timestamps into the transcript.
     */
    private static Map<String, Object> machineSummary(MachineView machine, List<String> allowedTools) {
        var value = new LinkedHashMap<String, Object>();
        value.put("id", machine.id());
        value.put("name", machine.name());
        value.put("os", machine.os());
        value.put("arch", machine.arch());
        if (machine.version() != null && !machine.version().isBlank()) {
            value.put("version", machine.version());
        }
        if (machine.tags() != null && !machine.tags().isEmpty()) {
            value.put("tags", machine.tags());
        }
        if (machine.description() != null && !machine.description().isBlank()) {
            value.put("description", machine.description());
        }
        var capabilities = machine.capabilities() == null ? List.<String>of() : machine.capabilities();
        var visibleCapabilities = capabilities.stream().limit(16).toList();
        value.put("capabilities", visibleCapabilities);
        if (capabilities.size() > visibleCapabilities.size()) value.put("capabilities_truncated", true);
        value.put("allowed_tools", allowedTools == null ? List.of() : allowedTools);
        var envHint = new LinkedHashMap<String, Object>();
        envHint.put("shell", textOrEmpty(machine.os()).toLowerCase(java.util.Locale.ROOT).startsWith("win") ? "powershell" : "sh");
        if (machine.defaultCwd() != null && !machine.defaultCwd().isBlank()) {
            envHint.put("default_cwd", machine.defaultCwd());
        }
        var runtime = machine.runtime();
        if (runtime != null && runtime.userContext() != null) {
            var context = runtime.userContext();
            if (context.desktopPath() != null && !context.desktopPath().isBlank()) {
                envHint.put("desktop_path", context.desktopPath());
            }
            if (context.interactiveUser() != null && !context.interactiveUser().isBlank()) {
                envHint.put("interactive_user", context.interactiveUser());
            }
        }
        value.put("env_hint", envHint);
        value.put("online", machine.online());
        if (machine.online() && machine.telemetry() != null) {
            var telemetry = compactTelemetry(machine.telemetry());
            if (!telemetry.isEmpty()) value.put("telemetry", telemetry);
        }
        return value;
    }

    private static Map<String, Object> compactTelemetry(AgentTelemetry telemetry) {
        var result = new LinkedHashMap<String, Object>();
        if (telemetry.cpuPercent() != null) {
            result.put("cpu_pct", Math.round(telemetry.cpuPercent() * 10.0) / 10.0);
        }
        if (telemetry.memoryUsedBytes() != null && telemetry.memoryTotalBytes() != null
                && telemetry.memoryTotalBytes() > 0) {
            var memPct = (telemetry.memoryUsedBytes() * 100.0) / telemetry.memoryTotalBytes();
            result.put("mem_pct", Math.round(memPct * 10.0) / 10.0);
        }
        if (telemetry.diskFreeBytes() != null) {
            var freeGb = telemetry.diskFreeBytes() / (1024.0 * 1024.0 * 1024.0);
            result.put("disk_free_gb", Math.round(freeGb * 10.0) / 10.0);
        }
        return result;
    }

    private static String textOrEmpty(String value) {
        return value == null ? "" : value;
    }

    private static Map<String, Object> machineMap(MachineView machine, List<String> allowedTools) {
        var value = new LinkedHashMap<String, Object>();
        value.put("id", machine.id());
        value.put("name", machine.name());
        value.put("host_id", machine.hostId());
        value.put("hostname", machine.hostname());
        value.put("os", machine.os());
        value.put("arch", machine.arch());
        value.put("version", machine.version());
        if (machine.tags() != null && !machine.tags().isEmpty()) {
            value.put("tags", machine.tags());
        }
        if (machine.description() != null && !machine.description().isBlank()) {
            value.put("description", machine.description());
        }
        value.put("default_cwd", machine.defaultCwd());
        value.put("capabilities", machine.capabilities());
        value.put("allowed_tools", allowedTools == null ? List.of() : allowedTools);
        if (machine.telemetry() != null) {
            var t = machine.telemetry();
            var telemetry = new LinkedHashMap<String, Object>();
            if (t.cpuPercent() != null) telemetry.put("cpu_percent", t.cpuPercent());
            if (t.memoryUsedBytes() != null) telemetry.put("memory_used_bytes", t.memoryUsedBytes());
            if (t.memoryTotalBytes() != null) telemetry.put("memory_total_bytes", t.memoryTotalBytes());
            if (t.diskFreeBytes() != null) telemetry.put("disk_free_bytes", t.diskFreeBytes());
            if (t.diskTotalBytes() != null) telemetry.put("disk_total_bytes", t.diskTotalBytes());
            if (t.sampledAt() != null) telemetry.put("sampled_at", t.sampledAt().toString());
            if (!telemetry.isEmpty()) value.put("telemetry", telemetry);
        }
        // Runtime self-description is a fixed-size, non-secret projection.
        // Keep it on the machine record rather than exposing raw process or
        // environment details to the MCP client.
        var runtime = machine.runtime();
        if (runtime.userContext() != null) {
            var context = runtime.userContext();
            var environment = new LinkedHashMap<String, Object>();
            if (!context.commandUser().isBlank()) environment.put("command_user", context.commandUser());
            if (!context.commandHome().isBlank()) environment.put("command_home", context.commandHome());
            if (!context.interactiveUser().isBlank()) environment.put("interactive_user", context.interactiveUser());
            if (!context.desktopPath().isBlank()) environment.put("desktop_path", context.desktopPath());
            if (!environment.isEmpty()) value.put("environment", environment);
        }
        value.put("runtime", Map.ofEntries(
                Map.entry("schema_version", runtime.schemaVersion()),
                Map.entry("config_generation", runtime.configGeneration()),
                Map.entry("max_concurrency", runtime.maxConcurrency()),
                Map.entry("max_browser_workers", runtime.maxBrowserWorkers()),
                Map.entry("max_output_bytes", runtime.maxOutputBytes()),
                Map.entry("max_aggregate_output_bytes", runtime.maxAggregateOutputBytes()),
                Map.entry("max_child_processes", runtime.maxChildProcesses()),
                Map.entry("max_total_child_processes", runtime.maxTotalChildProcesses()),
                Map.entry("max_task_duration_seconds", runtime.maxTaskDurationSeconds()),
                Map.entry("max_rss_bytes", runtime.maxRssBytes()),
                Map.entry("max_cpu_seconds", runtime.maxCpuSeconds()),
                Map.entry("desktop_enabled", runtime.desktopEnabled()),
                Map.entry("browser_adapter_configured", runtime.browserAdapterConfigured()),
                Map.entry("resource_enforcement", runtime.resourceEnforcement()),
                Map.entry("desktop_session_available", runtime.desktopSessionAvailable()),
                Map.entry("browser_session_available", runtime.browserSessionAvailable())));
        value.put("created_at", machine.createdAt());
        value.put("last_seen", machine.lastSeen());
        value.put("online", machine.online());
        return value;
    }

    static Map<String, Object> taskMap(TaskView task) {
        var value = new LinkedHashMap<String, Object>();
        value.put("id", task.id());
        value.put("machine_id", task.machineId());
        value.put("kind", task.kind());
        value.put("status", task.status());
        value.put("change_seq", task.changeSequence());
        if (task.exitCode() != null) value.put("exit_code", task.exitCode());
        if (task.error() != null && !task.error().isBlank()) value.put("error", compact(task.error(), 1024));
        if (task.outputBytes() > 0) value.put("output_bytes", task.outputBytes());
        if (task.outputTruncated()) value.put("output_truncated", true);
        if (task.attempt() > 1) value.put("attempt", task.attempt());
        if ("pid".equals(task.progressUnit()) && task.progressCurrent() != null) {
            value.put("pid", task.progressCurrent());
        }
        if (!TaskStatus.terminal(task.status())) addProgress(value, task);
        return value;
    }

    private static void addProgress(Map<String, Object> value, TaskView task) {
        if (task.progressPhase() != null && !task.progressPhase().isBlank())
            value.put("progress_phase", task.progressPhase());
        if (task.progressPercent() != null) value.put("progress_percent", task.progressPercent());
        if (task.progressMessage() != null && !task.progressMessage().isBlank())
            value.put("progress_message", compact(task.progressMessage(), 256));
        if (task.progressPercent() == null) {
            if (task.progressCurrent() != null) value.put("progress_current", task.progressCurrent());
            if (task.progressTotal() != null) value.put("progress_total", task.progressTotal());
            if (task.progressUnit() != null && !task.progressUnit().isBlank())
                value.put("progress_unit", task.progressUnit());
        }
    }

    static Map<String, Object> taskDetailMap(TaskView task) {
        var value = new LinkedHashMap<>(taskMap(task));
        // Retain the last reported progress for diagnostics, without
        // presenting it as live progress in terminal task summaries.
        addProgress(value, task);
        if (task.requiredCapability() != null && !task.requiredCapability().isBlank())
            value.put("required_capability", task.requiredCapability());
        // Browser requests can contain credentials and selectors; the returned
        // browser output is the detail surface for those requests.
        if ("command".equals(task.kind()) && task.command() != null && !task.command().isBlank())
            value.put("command", compact(task.command(), 2048));
        if (task.cwd() != null && !task.cwd().isBlank()) value.put("cwd", compact(task.cwd(), 1024));
        value.put("timeout_seconds", task.timeoutSeconds());
        value.put("attempt", task.attempt());
        value.put("output_bytes", task.outputBytes());
        value.put("output_truncated", task.outputTruncated());
        if (task.error() != null && !task.error().isBlank()) value.put("error", compact(task.error(), 2048));
        value.put("created_at", task.createdAt());
        if (task.dispatchedAt() != null) value.put("dispatched_at", task.dispatchedAt());
        if (task.startedAt() != null) value.put("started_at", task.startedAt());
        if (task.finishedAt() != null) value.put("finished_at", task.finishedAt());
        if (task.progressMessage() != null && !task.progressMessage().isBlank())
            value.put("progress_message", compact(task.progressMessage(), 1024));
        if (task.progressCurrent() != null) value.put("progress_current", task.progressCurrent());
        if (task.progressTotal() != null) value.put("progress_total", task.progressTotal());
        if (task.progressUnit() != null && !task.progressUnit().isBlank())
            value.put("progress_unit", task.progressUnit());
        if (task.progressUpdatedAt() != null) value.put("progress_updated_at", task.progressUpdatedAt());
        if (task.metadataExpiresAt() != null) value.put("metadata_expires_at", task.metadataExpiresAt());
        if (task.outputExpiresAt() != null) value.put("output_expires_at", task.outputExpiresAt());
        value.put("pinned", task.pinned());
        if (task.archivedAt() != null) value.put("archived_at", task.archivedAt());
        return value;
    }

    private static String compact(String value, int max) {
        if (value == null || value.length() <= max) {
            return SensitiveValueRedactor.redact(value);
        }
        return SensitiveValueRedactor.redact(value.substring(0, max));
    }

    private static String resolveCwd(AgentRegistry agents, String machineId, String requestedCwd) {
        var machine = agents.findMachine(machineId, Instant.now())
                .orElseThrow(() -> new IllegalArgumentException("machine not found"));
        var defaultCwd = machine.defaultCwd() == null ? "" : machine.defaultCwd().trim();
        var cwd = requestedCwd == null || requestedCwd.isBlank()
                ? (defaultCwd.isBlank() ? null : defaultCwd)
                : requestedCwd.trim();
        return cwd;
    }

    private static TaskOrigin origin(McpTransportContext context, McpConversationService conversations,
                                     McpSchema.CallToolRequest request) {
        var principal = requirePrincipal(context);
        var rawSession = context.get("rcm.session_id");
        var sessionId = rawSession instanceof String s && !s.isBlank() ? s : "stateless-" + principal.tokenId();
        var origin = conversationOrigin(principal, sessionId, request);
        if (conversations != null) conversations.touch(origin, sessionId, "streamable-http");
        return origin;
    }

    private static McpPrincipal requirePrincipal(McpTransportContext context) {
        if (context == null) {
            throw new SecurityException("MCP transport principal is missing");
        }
        var value = context.get("rcm.principal");
        if (!(value instanceof McpPrincipal principal)) {
            throw new SecurityException("MCP transport principal is missing");
        }
        return principal;
    }

    static TaskOrigin conversationOrigin(McpPrincipal principal, String connectionId,
                                         McpSchema.CallToolRequest request) {
        // A host-provided session is a correlation hint, never authentication.
        // Namespace it by authenticated identity so unrelated credentials cannot
        // pin each other's contracts even if they send the same hint.
        var meta = request == null ? null : request.meta();
        Object hint = null;
        if (meta != null) {
            hint = meta.get("rcm/session");
            if (hint == null) hint = meta.get("session_id");
            if (hint == null) hint = meta.get("openai/session");
        }
        if (!(hint instanceof String session) || session.isBlank() || session.length() > 256
                || session.chars().anyMatch(Character::isISOControl)) return principal.taskOrigin(connectionId);
        try {
            var raw = principal.principalId() + '\u0000' + principal.tokenId() + '\u0000' + session;
            var digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return principal.taskOrigin("host-" + java.util.HexFormat.of().formatHex(digest));
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    private static boolean fileReady(ArtifactTransferService.TransferDescriptor descriptor) {
        return Set.of("ready", "delivered").contains(descriptor.status());
    }

    static McpSchema.CallToolResult artifactHandleResult(Map<String, Object> payload) {
        try {
            var builder = McpSchema.CallToolResult.builder().structuredContent(payload)
                    .addTextContent(boundedJsonText(payload));
            if (payload.get("file") instanceof Map<?, ?> file
                    && file.get("download_url") instanceof String url && !url.isBlank()) {
                var name = asString(file.get("file_name"));
                if (name == null || name.isBlank()) name = "artifact";
                var link = McpSchema.ResourceLink.builder().name(name).title(name).uri(url);
                var mime = asString(file.get("mime_type"));
                if (mime != null && !mime.isBlank()) link.mimeType(mime);
                if (file.get("bytes") instanceof Number bytes && bytes.longValue() >= 0) link.size(bytes.longValue());
                builder.addContent(link.build());
            }
            return builder.build();
        } catch (IOException exception) {
            return error(exception);
        }
    }

    private static Set<String> principalScopes(McpTransportContext context) {
        if (context == null) return Set.of();
        var value = context.get("rcm.principal");
        return value instanceof McpPrincipal principal ? principal.scopes() : Set.of();
    }

    private static void authorizeMachineTool(AgentRegistry agents, McpAccessService access,
                                             TaskOrigin origin, Set<String> scopes,
                                             String machineId, String bucket) {
        try {
            access.authorizeTool(origin, machineId, bucket);
        } catch (SecurityException denied) {
            if (access.canReadMachine(origin, machineId)) {
                var caps = agents == null ? null
                        : agents.findMachine(machineId, Instant.now()).map(MachineView::capabilities).orElse(null);
                var allowed = McpAccessService.visibleMcpTools(
                        access.grantedToolsForMachine(origin, machineId), scopes, caps);
                var hint = allowed.isEmpty()
                        ? "This credential has no executable tools enabled on machine '" + machineId + "'."
                        : "Authorized tools on machine '" + machineId + "': " + String.join(", ", allowed) + ".";
                throw new McpHintException("FORBIDDEN", denied.getMessage(), hint, false);
            }
            throw new McpHintException("FORBIDDEN", denied.getMessage(),
                    "Call machines(operation='list') to inspect the machines and tools authorized for this credential.", false);
        }
    }

    private static String pendingTaskHint(TaskView task, boolean offline) {
        if (offline) {
            return "Machine is currently offline; task is queued. Check machines(operation='list') or poll later with task_read(task_id='"
                    + task.id() + "', include_output=false, change_seq=" + task.changeSequence() + ").";
        }
        return "Task is still " + task.status() + "; call task_read(task_id='" + task.id()
                + "', change_seq=" + task.changeSequence() + ", wait_ms=5000) to continue—do not re-run the action.";
    }

    private static void requireScope(McpTransportContext context, String scope) {
        var principal = requirePrincipal(context);
        if (!principal.allows(scope)) {
            throw new SecurityException("MCP token is missing required scope: " + scope);
        }
    }

    private static String bearerValue(String authorization) {
        if (authorization == null) return "";
        var parts = authorization.trim().split("\\s+", 2);
        return parts.length == 2 && "Bearer".equalsIgnoreCase(parts[0]) ? parts[1].trim() : "";
    }

    private static McpSchema.CallToolResult json(Object value) {
        return structuredJson(value);
    }

    private static McpSchema.CallToolResult structuredJson(Object value) {
        try {
            var text = boundedJsonText(value);
            return McpSchema.CallToolResult.builder()
                    .structuredContent(value)
                    .addTextContent(text)
                    .build();
        } catch (IOException exception) {
            return error(exception);
        }
    }

    /**
     * Last-resort guard for accidental future projections. Normal list/task
     * paths are much smaller; this prevents an unbounded field from silently
     * becoming a large model-context turn. Callers should use cursors or the
     * authenticated Console detail endpoint instead.
     */
    private static String boundedJsonText(Object value) throws IOException {
        var text = McpJsonDefaults.getMapper().writeValueAsString(value);
        if (text.length() > MAX_MCP_JSON_CHARS) {
            throw new IOException("MCP response exceeds the bounded context budget; use a cursor or Console detail endpoint");
        }
        return text;
    }

    private static McpSchema.CallToolResult error(Exception exception) {
        var message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        message = SensitiveValueRedactor.redact(message);
        var errorBody = new LinkedHashMap<String, Object>();
        errorBody.put("code", errorCode(exception));
        errorBody.put("message", compact(message, 2048));
        errorBody.put("retryable", isRetryable(exception));
        var hint = errorHint(exception, message);
        if (hint != null && !hint.isBlank()) {
            errorBody.put("hint", compact(hint, 512));
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("kind", "error");
        payload.put("error", errorBody);
        return McpSchema.CallToolResult.builder().isError(true)
                .structuredContent(payload).addTextContent(jsonText(payload)).build();
    }

    private static String errorHint(Exception exception, String message) {
        if (exception instanceof McpHintException hinted && hinted.hint() != null && !hinted.hint().isBlank()) {
            return hinted.hint();
        }
        if (message == null) return null;
        var lower = message.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("machine not found")) {
            return "Call machines(operation='list') to discover valid machine_id values.";
        }
        if (lower.contains("machine is offline")) {
            return "The target machine is offline. Check machines(operation='list') for online machines or retry once the Agent reconnects.";
        }
        if (lower.contains("does not advertise browser capability")) {
            return "This machine does not support browser automation. Check machines(operation='list') allowed_tools for a browser-capable machine.";
        }
        if (lower.contains("does not advertise desktop capability")) {
            return "This machine does not support desktop GUI control. Check machines(operation='list') allowed_tools for a desktop-capable machine.";
        }
        if (lower.contains("task not found")) {
            return "Verify task_id from the original tool response; tasks are scoped to the authenticated credential.";
        }
        return null;
    }

    private static String errorCode(Exception exception) {
        if (exception instanceof McpHintException hinted) return hinted.code();
        if (exception instanceof SecurityException) return "FORBIDDEN";
        if (exception instanceof IllegalArgumentException) return "INVALID_ARGUMENT";
        if (exception instanceof InterruptedException) return "INTERRUPTED";
        return "CENTER_ERROR";
    }

    private static boolean isRetryable(Exception exception) {
        if (exception instanceof McpHintException hinted) return hinted.retryable();
        return exception instanceof InterruptedException
                || exception instanceof java.util.concurrent.TimeoutException
                || exception.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).contains("transient");
    }

    private static final class McpHintException extends RuntimeException {
        private final String code;
        private final String hint;
        private final boolean retryable;

        McpHintException(String code, String message, String hint, boolean retryable) {
            super(message);
            this.code = code;
            this.hint = hint;
            this.retryable = retryable;
        }

        String code() { return code; }
        String hint() { return hint; }
        boolean retryable() { return retryable; }
    }

    private static <T> T args(McpSchema.CallToolRequest request, Class<T> type) {
        return McpJsonDefaults.getMapper().convertValue(request.arguments() == null ? Map.of() : request.arguments(), type);
    }

    record MachinesCoreArgs(Integer offset, Integer limit, String query) {
    }

    record MachineInfoCoreArgs(@JsonProperty("machine_id") String machineId) {
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record CommandCoreArgs(@JsonProperty("machine_id") String machineId,
                           String command,
                           String cwd,
                           Map<String, String> env,
                           @JsonProperty("shell_session") String shellSession,
                           @JsonProperty("close_session") Boolean closeSession,
                           Boolean background,
                           @JsonProperty("startup_wait_ms") Integer startupWaitMs,
                           @JsonProperty("timeout_seconds") Integer timeoutSeconds,
                           @JsonProperty("wait_ms") Integer waitMs,
                           Integer limit,
                           @JsonProperty("source_encoding") String sourceEncoding,
                           @JsonProperty("raw_output") Boolean rawOutput,
                           @JsonProperty("idempotency_key") String idempotencyKey) {
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record DesktopCoreArgs(String operation,
                           @JsonProperty("machine_id") String machineId,
                           String executable,
                           List<String> args,
                           String cwd,
                           String text,
                           Integer x,
                           Integer y,
                           String key,
                           Integer x2,
                           Integer y2,
                           @JsonProperty("duration_ms") Integer durationMs,
                           Integer screen,
                           @JsonProperty("window_title") String windowTitle,
                           @JsonProperty("max_width") Integer maxWidth,
                           String format,
                           Integer quality,
                           String ref,
                           Boolean clear,
                           @JsonProperty("coord_space") String coordSpace,
                           @JsonProperty("timeout_seconds") Integer timeoutSeconds,
                            @JsonProperty("wait_ms") Integer waitMs,
                            Integer limit,
                            @JsonProperty("idempotency_key") String idempotencyKey) {
        DesktopCoreArgs {
            args = args == null ? List.of() : List.copyOf(args);
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record BrowserCoreArgs(@JsonProperty("machine_id") String machineId,
                           String command,
                           String cwd,
                           @JsonProperty("timeout_seconds") Integer timeoutSeconds,
                           @JsonProperty("wait_ms") Integer waitMs,
                           Integer limit,
                           Boolean detail,
                           @JsonProperty("idempotency_key") String idempotencyKey) {
    }

    record TaskCancelCoreArgs(@JsonProperty("task_id") String taskId) {
    }

    record ArtifactFileCore(@JsonProperty("download_url") String downloadUrl,
                        @JsonProperty("file_id") String fileId,
                        @JsonProperty("file_name") String fileName,
                        @JsonProperty("mime_type") String mimeType,
                        Long bytes,
                        String sha256) {
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record ArtifactPutCoreArgs(@JsonProperty("machine_id") String machineId,
                            ArtifactFileCore file,
                           @JsonProperty("destination_path") String destinationPath,
                           @JsonProperty("file_name") String fileName,
                           @JsonProperty("mime_type") String mimeType,
                           @JsonProperty("expected_bytes") Long expectedBytes,
                            @JsonProperty("expected_sha256") String expectedSha256,
                            Boolean overwrite,
                            @JsonProperty("wait_ms") Integer waitMs,
                            String cwd,
                           @JsonProperty("idempotency_key") String idempotencyKey) {
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record ArtifactGetCoreArgs(@JsonProperty("machine_id") String machineId,
                           @JsonProperty("source_path") String sourcePath,
                           @JsonProperty("file_name") String fileName,
                           @JsonProperty("mime_type") String mimeType,
                           @JsonProperty("delivery_mode") String deliveryMode,
                            @JsonProperty("wait_ms") Integer waitMs,
                            Integer limit,
                            String cwd,
                           @JsonProperty("idempotency_key") String idempotencyKey) {
    }

    record ArtifactReadCoreArgs(@JsonProperty("artifact_id") String artifactId,
                             @JsonProperty("transfer_id") String transferId,
                              @JsonProperty("delivery_mode") String deliveryMode,
                              Long cursor, Integer limit) {
    }

    private static String firstNonBlank(String primary, String fallback) {
        return primary != null && !primary.isBlank() ? primary.trim()
                : fallback != null && !fallback.isBlank() ? fallback.trim() : null;
    }
}
