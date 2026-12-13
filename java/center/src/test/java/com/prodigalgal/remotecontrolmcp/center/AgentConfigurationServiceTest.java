package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.prodigalgal.remotecontrolmcp.protocol.AgentConfigUpdate;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import com.prodigalgal.remotecontrolmcp.protocol.TaskKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentConfigurationServiceTest {
    @Test
    void versionsMemoryUpdatesAndKeepsUnchangedFields() {
        var service = new AgentConfigurationService((org.springframework.jdbc.core.JdbcTemplate) null,
                (org.springframework.transaction.support.TransactionTemplate) null);

        var first = service.update("machine-a", new AgentConfigUpdateRequest(1000L, 2));
        assertEquals(new AgentConfigUpdate(1, 1000, 2), first);
        assertEquals(first, service.current("machine-a"));

        var second = service.update("machine-a", new AgentConfigUpdateRequest(null, 4));
        assertEquals(new AgentConfigUpdate(2, 1000, 4), second);
    }

    @Test
    void rejectsUnsafeValuesBeforeTheyCanReachAnAgent() {
        var service = new AgentConfigurationService((org.springframework.jdbc.core.JdbcTemplate) null,
                (org.springframework.transaction.support.TransactionTemplate) null);

        assertThrows(IllegalArgumentException.class,
                () -> service.update("machine-a", new AgentConfigUpdateRequest(10L, 0)));
        assertThrows(IllegalArgumentException.class,
                () -> service.update("machine-a", new AgentConfigUpdateRequest(100L, 33)));
        assertThrows(IllegalArgumentException.class,
                () -> service.update("machine-a", new AgentConfigUpdateRequest(100L, null)));
    }

    @Test
    void rollbackPublishesANewGenerationWithoutRewindingTheAgentCounter() {
        var service = new AgentConfigurationService((org.springframework.jdbc.core.JdbcTemplate) null,
                (org.springframework.transaction.support.TransactionTemplate) null);

        var first = service.update("machine-a", new AgentConfigUpdateRequest(1000L, 2));
        var second = service.update("machine-a", new AgentConfigUpdateRequest(2000L, 4));
        var rolledBack = service.rollback("machine-a");

        assertEquals(1, first.generation());
        assertEquals(3, rolledBack.generation());
        assertEquals(1000L, rolledBack.pollIntervalMs());
        assertEquals(2, rolledBack.maxConcurrency());
        assertEquals(rolledBack, service.current("machine-a"));
    }

    @Test
    void expectedGenerationPreventsLostUpdatesAndAllowsUnconditionalUpdates() {
        var service = new AgentConfigurationService((org.springframework.jdbc.core.JdbcTemplate) null,
                (org.springframework.transaction.support.TransactionTemplate) null);

        var first = service.update("machine-a", new AgentConfigUpdateRequest(1000L, 2));
        var second = service.update("machine-a", new AgentConfigUpdateRequest(2000L, 3, first.generation()));
        assertEquals(2, second.generation());
        assertThrows(IllegalArgumentException.class,
                () -> service.update("machine-a", new AgentConfigUpdateRequest(3000L, 4, first.generation())));
        // An omitted generation is the explicit unconditional update form.
        assertEquals(3, service.update("machine-a", new AgentConfigUpdateRequest(null, 5)).generation());
    }

    @Test
    void remoteTelemetryToggleAndIntervalSupportPerMachineAndGlobalOverride() {
        var service = new AgentConfigurationService((org.springframework.jdbc.core.JdbcTemplate) null,
                (org.springframework.transaction.support.TransactionTemplate) null);

        assertTrue(service.globalTelemetryEnabled());
        assertTrue(service.effectiveTelemetryEnabled("machine-a"));

        var disabled = service.update("machine-a", new AgentConfigUpdateRequest(1000L, 2, null, false, 60));
        assertEquals(false, disabled.telemetryEnabled());
        assertEquals(60, disabled.telemetryIntervalSeconds());
        assertFalse(service.effectiveTelemetryEnabled("machine-a"));
        assertTrue(service.effectiveTelemetryEnabled("machine-b"));

        var reenabled = service.update("machine-a", new AgentConfigUpdateRequest(1000L, 2, disabled.generation(), true, 45));
        assertTrue(service.effectiveTelemetryEnabled("machine-a"));
        assertEquals(45, reenabled.telemetryIntervalSeconds());

        var rolled = service.rollback("machine-a");
        assertEquals(false, rolled.telemetryEnabled());
        assertEquals(60, rolled.telemetryIntervalSeconds());

        // Global kill-switch overrides every machine immediately.
        service.setGlobalTelemetryEnabled(false);
        assertFalse(service.globalTelemetryEnabled());
        assertFalse(service.effectiveTelemetryEnabled("machine-b"));
        service.setGlobalTelemetryEnabled(true);
        assertTrue(service.effectiveTelemetryEnabled("machine-b"));
    }

    @Test
    void taskViewExposesSanitizedEnvAndStructuredDesktopInputs() {
        var desktop = new TaskCommand.DesktopAction("click", null, List.of(), "/srv", null, 320, 180,
                null, null, null, null, null, null, null, null, null, "e3", null, "image");
        var cmd = new TaskCommand("task-1", TaskKind.DESKTOP, "desktop", null, "/srv",
                Map.of("APP_ENV", "prod", "API_TOKEN", "secret-value-123", "__RCM_SHELL_SESSION", "p1:dev"),
                30, desktop, Instant.now());
        var state = new TaskState("task-1", "machine-1", cmd, "idem-1", Instant.now());
        var view = new TaskView(state);
        assertNotNull(view.env());
        assertEquals("prod", view.env().get("APP_ENV"));
        assertEquals("[redacted]", view.env().get("API_TOKEN"));
        assertEquals("p1:dev", view.env().get("__RCM_SHELL_SESSION"));
        assertNotNull(view.desktop());
        assertEquals("e3", view.desktop().ref());
        assertEquals("image", view.desktop().coordSpace());
    }
}
