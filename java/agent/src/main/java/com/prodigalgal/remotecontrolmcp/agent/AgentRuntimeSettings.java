package com.prodigalgal.remotecontrolmcp.agent;

import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Mutable, non-secret settings applied between heartbeats.  The file is
 * replaced atomically so a service restart never observes a partially-written
 * update. Output limits remain boot-time settings so the mutable hot-update
 * path stays deliberately small and predictable.
 */
final class AgentRuntimeSettings {
    private static final Logger LOG = Logger.getLogger(AgentRuntimeSettings.class.getName());
    private static final String FILE_NAME = "runtime-config.json";
    private static final String ENV_TELEMETRY_ENABLED = "REMOTE_CONTROL_MCP_AGENT_TELEMETRY_ENABLED";

    private final Path stateDir;
    private final AtomicLong generation;
    private final AtomicReference<Duration> pollInterval;
    private final AtomicInteger maxConcurrency;
    private final AtomicBoolean telemetryEnabled;
    private final AtomicInteger telemetryIntervalSeconds;

    AgentRuntimeSettings(AgentConfig base) {
        this.stateDir = base.stateDir().toAbsolutePath().normalize();
        this.generation = new AtomicLong(0L);
        this.pollInterval = new AtomicReference<>(base.pollInterval());
        this.maxConcurrency = new AtomicInteger(base.maxConcurrency());
        this.telemetryEnabled = new AtomicBoolean(defaultTelemetryEnabled());
        this.telemetryIntervalSeconds = new AtomicInteger(AgentConfigUpdate.DEFAULT_TELEMETRY_INTERVAL_SECONDS);
        load(base);
    }

    long generation() {
        return generation.get();
    }

    Duration pollInterval() {
        return pollInterval.get();
    }

    int maxConcurrency() {
        return maxConcurrency.get();
    }

    boolean telemetryEnabled() {
        return telemetryEnabled.get();
    }

    int telemetryIntervalSeconds() {
        return telemetryIntervalSeconds.get();
    }

    boolean apply(AgentConfigUpdate update) throws IOException {
        if (update == null || update.generation() <= generation.get()) {
            return false;
        }
        // Constructing AgentConfigUpdate already validates the allowed range.
        var payload = JsonCodec.write(update);
        Files.createDirectories(stateDir);
        var temporary = Files.createTempFile(stateDir, FILE_NAME, ".tmp");
        try {
            Files.write(temporary, payload);
            try {
                Files.move(temporary, stateDir.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, stateDir.resolve(FILE_NAME), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        pollInterval.set(Duration.ofMillis(update.pollIntervalMs()));
        maxConcurrency.set(update.maxConcurrency());
        if (update.telemetryEnabled() != null) {
            telemetryEnabled.set(update.telemetryEnabled());
        } else {
            telemetryEnabled.set(defaultTelemetryEnabled());
        }
        telemetryIntervalSeconds.set(update.effectiveTelemetryIntervalSeconds());
        generation.set(update.generation());
        return true;
    }

    private void load(AgentConfig base) {
        var file = stateDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            var bytes = Files.readAllBytes(file);
            if (bytes.length > 16 * 1024) throw new IOException("runtime config is too large");
            var update = JsonCodec.read(bytes, AgentConfigUpdate.class);
            if (update.generation() <= 0) return;
            pollInterval.set(Duration.ofMillis(update.pollIntervalMs()));
            maxConcurrency.set(update.maxConcurrency());
            if (update.telemetryEnabled() != null) {
                telemetryEnabled.set(update.telemetryEnabled());
            }
            telemetryIntervalSeconds.set(update.effectiveTelemetryIntervalSeconds());
            generation.set(update.generation());
        } catch (Exception exception) {
            LOG.log(Level.WARNING, "ignoring invalid persisted Agent runtime config", exception);
            pollInterval.set(base.pollInterval());
            maxConcurrency.set(base.maxConcurrency());
            telemetryEnabled.set(defaultTelemetryEnabled());
            telemetryIntervalSeconds.set(AgentConfigUpdate.DEFAULT_TELEMETRY_INTERVAL_SECONDS);
            generation.set(0L);
        }
    }

    private static boolean defaultTelemetryEnabled() {
        var raw = System.getenv(ENV_TELEMETRY_ENABLED);
        return raw == null || raw.isBlank() || !"false".equalsIgnoreCase(raw.trim());
    }
}
