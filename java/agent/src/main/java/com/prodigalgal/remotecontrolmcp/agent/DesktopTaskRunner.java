package com.prodigalgal.remotecontrolmcp.agent;

import com.prodigalgal.remotecontrolmcp.protocol.DesktopCompanionProtocol;
import com.prodigalgal.remotecontrolmcp.protocol.SensitiveValueRedactor;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import com.prodigalgal.remotecontrolmcp.protocol.TaskProgressUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.TaskUpdateRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/** User-session desktop capability with bounded GUI, clipboard and screen actions. */
final class DesktopTaskRunner implements Runnable {
    private static final Logger LOG = Logger.getLogger(DesktopTaskRunner.class.getName());
    private static final int MAX_EXECUTABLE_CHARS = 4096;
    private static final int MAX_ARGS = 128;
    private static final int MAX_ARG_CHARS = 4096;
    private static final int MAX_SCREENSHOT_BYTES = 8 * 1024 * 1024;
    private static final Set<String> VALID_OPS = Set.of(
            "launch", "screenshot", "screenshot_region", "screens", "windows", "ui_tree",
            "click", "double_click", "right_click", "move", "drag", "key",
            "type", "clipboard_read", "clipboard_write", "focus");

    private final AgentConfig config;
    private final AgentIdentity identity;
    private final TaskCommand task;
    private final AgentTransport transport;

    DesktopTaskRunner(AgentConfig config, AgentIdentity identity, TaskCommand task, AgentTransport transport) {
        this.config = config;
        this.identity = identity;
        this.task = task;
        this.transport = transport;
    }

    @Override
    public void run() {
        try {
            if (!config.desktopEnabled() || !config.capabilities().contains("desktop")) {
                throw new IOException("desktop capability is not enabled for this Agent");
            }
            var action = task.desktop();
            validate(action);
            sendState(new TaskUpdateRequest("running", null, null, Instant.now(), null, false));
            TaskProgressReporter.send(LOG, transport, identity, task,
                    new TaskProgressUpdate("desktop", 0, "desktop action started", null, null, null));
            var resolvedCwd = resolveCwd(action.cwd());
            var preparedAction = withCwd(action, resolvedCwd.toString());
            var companion = DesktopCompanionClient.discover(config.stateDir());
            if (companion == null) throw new IOException("desktop user-session companion is not available");
            completeCompanion(companion.call(preparedAction, task.contract(),
                    Duration.ofSeconds(Math.min(TaskLimits.timeoutSeconds(task, 30), 300))));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            try {
                sendState(new TaskUpdateRequest("canceled", null, "desktop task canceled", null, Instant.now(), false));
            } catch (Exception sendFailure) {
                LOG.log(Level.WARNING, "could not report canceled desktop task " + task.id(), sendFailure);
            }
        } catch (Exception exception) {
            try {
                sendState(new TaskUpdateRequest("failed", null, compactError(exception.getMessage()), null, Instant.now(), false));
            } catch (Exception sendFailure) {
                LOG.log(Level.WARNING, "could not report failed desktop task " + task.id(), sendFailure);
            }
        }
    }

    private void completeCompanion(DesktopCompanionProtocol.Response response) throws IOException, InterruptedException {
        if (response == null || !response.ok()) {
            throw new IOException(compactError(response == null ? "desktop companion returned no response" : response.error()));
        }
        var data = response.data() == null ? new byte[0] : response.data();
        var maxArtifactBytes = TaskLimits.artifactBytes(task, MAX_SCREENSHOT_BYTES);
        if (data.length > maxArtifactBytes) {
            throw new IOException("desktop companion artifact exceeds " + maxArtifactBytes + " bytes");
        }
        if (data.length > 0) {
            var mime = response.mimeType() == null ? "" : response.mimeType().trim().toLowerCase(Locale.ROOT);
            boolean validPng = "image/png".equals(mime) && data.length >= 8
                    && data[0] == (byte) 0x89 && data[1] == 0x50 && data[2] == 0x4e && data[3] == 0x47;
            boolean validJpeg = "image/jpeg".equals(mime) && data.length >= 4
                    && data[0] == (byte) 0xFF && data[1] == (byte) 0xD8 && data[2] == (byte) 0xFF;
            if (!validPng && !validJpeg) {
                throw new IOException("desktop companion returned an invalid image artifact (" + mime + ")");
            }
            var digest = sha256(data);
            AgentRetry.call(LOG, "desktop companion artifact upload " + task.id(), () -> {
                transport.appendArtifact(identity.machineId(), identity.token(), task.id(), task.attempt(), mime, digest, data);
                return null;
            });
        }
        if (response.output() != null && !response.output().isBlank()) {
            sendOutput(response.output() + System.lineSeparator());
        }
        sendState(new TaskUpdateRequest("completed", 0, null, null, Instant.now(), false));
    }

    private Path resolveCwd(String requested) throws IOException {
        return AgentPaths.resolveCwd(config, identity.machineId(), task, requested);
    }

    private static TaskCommand.DesktopAction withCwd(TaskCommand.DesktopAction action, String cwd) {
        return new TaskCommand.DesktopAction(action.operation(), action.executable(), action.args(), cwd,
                action.text(), action.x(), action.y(), action.key(), action.x2(), action.y2(),
                action.durationMs(), action.screen(), action.windowTitle(),
                action.maxWidth(), action.format(), action.quality(),
                action.ref(), action.clear(), action.coordSpace());
    }

    private void sendOutput(String text) throws IOException, InterruptedException {
        var data = text.getBytes(StandardCharsets.UTF_8);
        AgentRetry.call(LOG, "desktop output upload " + task.id(), () -> {
            transport.appendOutput(identity.machineId(), identity.token(), task.id(), task.attempt(), 0, data);
            return null;
        });
    }

    private void sendState(TaskUpdateRequest state) throws IOException, InterruptedException {
        AgentRetry.call(LOG, "desktop state upload " + task.id(), () -> {
            transport.updateState(identity.machineId(), identity.token(), task.id(), task.attempt(), state);
            return null;
        });
    }

    private static void validate(TaskCommand.DesktopAction action) {
        if (action == null || action.operation() == null || action.operation().isBlank()) {
            throw new IllegalArgumentException("desktop action is required");
        }
        var operation = action.operation().trim().toLowerCase(Locale.ROOT);
        if (!VALID_OPS.contains(operation)) {
            throw new IllegalArgumentException("unsupported desktop operation: " + operation);
        }
        if (action.executable() != null && action.executable().length() > MAX_EXECUTABLE_CHARS) {
            throw new IllegalArgumentException("desktop executable is too long");
        }
        if (action.args().size() > MAX_ARGS) {
            throw new IllegalArgumentException("desktop args exceed " + MAX_ARGS);
        }
        action.args().forEach(value -> {
            if (value == null || value.indexOf('\u0000') >= 0 || value.length() > MAX_ARG_CHARS) {
                throw new IllegalArgumentException("desktop argument is invalid");
            }
        });
        if (operation.equals("launch") && (action.executable() == null || action.executable().isBlank())) {
            throw new IllegalArgumentException("launch executable is required");
        }
        if (!operation.equals("launch") && (action.executable() != null || !action.args().isEmpty())) {
            throw new IllegalArgumentException("executable and args are allowed only for launch");
        }
        boolean hasRef = action.ref() != null && !action.ref().isBlank();
        if ((operation.equals("click") || operation.equals("double_click")
                || operation.equals("right_click") || operation.equals("move"))
                && !hasRef && (action.x() == null || action.y() == null)) {
            throw new IllegalArgumentException(operation + " requires x/y or ref");
        }
        if (operation.equals("drag") && (action.x() == null || action.y() == null
                || action.x2() == null || action.y2() == null)) {
            throw new IllegalArgumentException("drag requires x/y/x2/y2");
        }
        if (operation.equals("screenshot_region") && (action.x() == null || action.y() == null
                || action.x2() == null || action.y2() == null
                || action.x2() <= action.x() || action.y2() <= action.y())) {
            throw new IllegalArgumentException("screenshot_region requires ordered x/y/x2/y2");
        }
        if (operation.equals("key") && (action.key() == null || action.key().isBlank())) {
            throw new IllegalArgumentException("key action requires key");
        }
        if (operation.equals("type") && (action.text() == null || action.text().isEmpty() || action.text().length() > 16384)) {
            throw new IllegalArgumentException("type action requires text up to 16384 characters");
        }
        if (operation.equals("clipboard_write") && (action.text() == null || action.text().length() > 65536)) {
            throw new IllegalArgumentException("clipboard_write requires text up to 65536 characters");
        }
        if (operation.equals("focus") && (action.windowTitle() == null || action.windowTitle().isBlank())) {
            throw new IllegalArgumentException("focus requires window_title");
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String compactError(String error) {
        var value = error == null || error.isBlank() ? "desktop execution failed"
                : SensitiveValueRedactor.redact(error.trim());
        return value.length() <= 4096 ? value : value.substring(0, 4096);
    }
}
