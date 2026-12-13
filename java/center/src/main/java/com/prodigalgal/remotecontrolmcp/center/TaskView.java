package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.prodigalgal.remotecontrolmcp.protocol.FileTransferAction;
import com.prodigalgal.remotecontrolmcp.protocol.LaneMode;
import com.prodigalgal.remotecontrolmcp.protocol.SensitiveValueRedactor;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Non-secret task detail for Center services and the console; MCP returns a smaller projection. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TaskView(
        String id,
        String machineId,
        String kind,
        String requiredCapability,
        String command,
        String cwd,
        int timeoutSeconds,
        String status,
        int attempt,
        Integer exitCode,
        String error,
        long outputBytes,
        boolean outputTruncated,
        Instant createdAt,
        Instant dispatchedAt,
        Instant startedAt,
        Instant finishedAt,
        Instant leaseUntil,
        long artifactBytes,
        String artifactMime,
        String artifactSha256,
        LaneMode laneMode,
        String risk,
        Instant contractExpiresAt,
        String executionSessionId,
        String resultChannel,
        long changeSequence,
        String progressPhase,
        Integer progressPercent,
        String progressMessage,
        Long progressCurrent,
        Long progressTotal,
        String progressUnit,
        Instant progressUpdatedAt,
        Instant metadataExpiresAt,
        Instant outputExpiresAt,
        boolean pinned,
        Instant archivedAt,
        Map<String, String> env,
        TaskCommand.DesktopAction desktop,
        FileTransferAction fileTransfer) {

    private static final Pattern SENSITIVE_ENV_KEY = Pattern.compile(
            "(?i)(token|secret|password|passwd|api[_-]?key|private[_-]?key|authorization|cookie|credential)");

    public TaskView(TaskState task) {
        this(task.id(), task.machineId(), task.command().kind().wireValue(), task.command().requiredCapability(),
                task.command().command(), task.command().cwd(), task.command().timeoutSeconds(), task.status(),
                task.attempt(), task.exitCode(), task.error(), task.outputBytes(), task.outputTruncated(), task.createdAt(),
                task.dispatchedAt(), task.startedAt(), task.finishedAt(), task.leaseUntil(), task.artifactBytes(),
                task.artifactMime(), task.artifactSha256(),
                task.command().contract() == null ? null : task.command().contract().laneMode(),
                task.command().contract() == null ? null : task.command().contract().risk(),
                task.command().contract() == null ? null : task.command().contract().expiresAt(),
                task.executionSessionId(), task.resultChannel(), task.changeSequence(), task.progressPhase(),
                task.progressPercent(), task.progressMessage(), task.progressCurrent(), task.progressTotal(),
                task.progressUnit(), task.progressUpdatedAt(), task.metadataExpiresAt(), task.outputExpiresAt(),
                task.pinned(), task.archivedAt(),
                sanitizeEnv(task.command().env()),
                task.command().desktop(),
                task.command().fileTransfer());
    }

    private static Map<String, String> sanitizeEnv(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return null;
        var out = new LinkedHashMap<String, String>();
        raw.forEach((key, value) -> {
            if (key == null || key.isBlank()) return;
            if (SENSITIVE_ENV_KEY.matcher(key.toLowerCase(Locale.ROOT)).find()) {
                out.put(key, "[redacted]");
            } else {
                out.put(key, value == null ? "" : SensitiveValueRedactor.redact(value));
            }
        });
        return out.isEmpty() ? null : Map.copyOf(out);
    }
}
