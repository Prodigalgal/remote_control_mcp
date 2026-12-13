package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.prodigalgal.remotecontrolmcp.protocol.AgentTelemetry;
import com.prodigalgal.remotecontrolmcp.protocol.PollRequest;
import com.prodigalgal.remotecontrolmcp.protocol.RegisterRequest;
import com.prodigalgal.remotecontrolmcp.protocol.TaskCommand;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MetricsControllerTest {
    @Test
    void exposesOnlyLowCardinalityCountersAndRequiresAdminToken() {
        var registry = AgentRegistry.forTest("enroll");
        var registerReq = new RegisterRequest("metrics-agent", "host-metrics", "host-metrics",
                "linux", "amd64", "test", "/tmp", List.of("command"));
        var registration = registry.register(registerReq, "enroll");
        var telemetry = new AgentTelemetry(
                18.5, 2_000_000_000L, 8_000_000_000L, 50_000_000_000L, 100_000_000_000L, Instant.now(),
                42_000_000L, 6_000_000L, 64_000_000L, 0.4, 3600L, 8,
                0.75, 4, 86400L, 0, 0, "websocket", 92, 12L, 35L);
        registry.poll(registration.machineId(), registration.token(),
                new PollRequest(List.of(), 1, List.of("command"), registerReq.metadata(), 0L, telemetry));
        var tasks = new TaskService(registry);
        var task = tasks.create(new CreateTaskRequest(registration.machineId(),
                new TaskCommand("", null, null, "secret-command", "/private/path", Map.of("SECRET", "hidden"),
                        30, null, null), "metrics"));
        var leased = tasks.poll(registration.machineId(), new PollRequest(List.of(), 1, List.of("command"))).task();
        tasks.appendOutput(registration.machineId(), task.id(), 0,
                "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8), leased.attempt());
        var upgrades = new UpgradeService(registry, tasks, new UpgradeConfig(true, ""));
        var async = new CenterAsyncExecutor();
        try (var audit = new AuditService(null)) {
            var transfers = new ArtifactTransferService(null, null, null, tasks, new AdminTokens());
            var controller = new MetricsController(new AdminTokens(), registry, tasks, upgrades, audit, async, transfers);
            var unauthorized = controller.metrics("Bearer wrong").join();
            assertEquals(401, unauthorized.getStatusCode().value());
            var authorized = controller.metrics("Bearer admin").join();
            assertEquals(200, authorized.getStatusCode().value());
            var body = authorized.getBody();
            assertTrue(body.contains("remote_control_mcp_machines_total 1"));
            assertTrue(body.contains("remote_control_mcp_agent_rss_bytes{machine=\"metrics-agent\",os=\"linux\",arch=\"amd64\"} 42000000"));
            assertTrue(body.contains("remote_control_mcp_agent_poll_rtt_ms{machine=\"metrics-agent\",os=\"linux\",arch=\"amd64\"} 92"));
            assertTrue(body.contains("remote_control_mcp_agent_wake_websocket{machine=\"metrics-agent\",os=\"linux\",arch=\"amd64\"} 1"));
            assertTrue(body.contains("remote_control_mcp_agent_gc_time_ms{machine=\"metrics-agent\",os=\"linux\",arch=\"amd64\"} 35"));
            assertTrue(body.contains("remote_control_mcp_host_load_1m{machine=\"metrics-agent\",os=\"linux\",arch=\"amd64\"} 0.75"));
            assertTrue(body.contains("remote_control_mcp_tasks_total{status=\"dispatching\"} 1"));
            assertTrue(body.contains("remote_control_mcp_task_output_bytes_total 5"));
            assertTrue(!body.contains("secret-command"));
            assertTrue(!body.contains("/private/path"));
            assertTrue(!body.contains("hidden"));
            assertTrue(body.contains("remote_control_mcp_tasks_success_ratio 0.0"));
            assertTrue(body.contains("remote_control_mcp_tasks_queue_depth 0"));
            assertTrue(body.contains("remote_control_mcp_file_transfers_active 0"));
            assertTrue(body.contains("remote_control_mcp_audit_queue_depth"));
        } finally {
            async.close();
        }
    }

    private static final class AdminTokens extends CenterTokenConfig {
        @Override
        public boolean acceptsAdmin(String candidate) {
            return "admin".equals(candidate);
        }
    }
}
