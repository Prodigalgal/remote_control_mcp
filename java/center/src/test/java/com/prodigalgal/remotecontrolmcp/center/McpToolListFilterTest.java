package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.*;

import com.prodigalgal.remotecontrolmcp.protocol.RegisterRequest;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.TypeRef;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "rcm.persistence.mode=memory",
                "rcm.version=filter-test"
        })
class McpToolListFilterTest {
    private static final TypeRef<Map<String, Object>> MAP_TYPE = new TypeRef<>() {};
    private static final Set<String> FORBIDDEN_SCHEMA_KEYWORDS = Set.of("if", "then", "allOf", "oneOf", "not");

    @LocalServerPort
    private int port;

    @Autowired
    private McpPrincipalService principals;

    @Autowired
    private AgentRegistry agents;

    @Autowired
    private EnrollmentTokenService enrollments;

    @Test
    void filtersJsonAndSsePayloadsCleanly() throws Exception {
        var json = """
                {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"machines"},{"name":"command"},{"name":"browser"}]}}
                """.trim();
        var filteredJson = new String(
                McpToolListFilter.filterToolsListBody(json.getBytes(StandardCharsets.UTF_8), "application/json", Set.of("machines", "command")),
                StandardCharsets.UTF_8);
        var parsed = McpJsonDefaults.getMapper().readValue(filteredJson, MAP_TYPE);
        @SuppressWarnings("unchecked")
        var tools = (List<Map<String, Object>>) ((Map<?, ?>) parsed.get("result")).get("tools");
        assertEquals(List.of("machines", "command"), tools.stream().map(t -> String.valueOf(t.get("name"))).toList());

        var sse = "id: 1\nevent: message\ndata: " + json + "\n\n";
        var filteredSse = new String(
                McpToolListFilter.filterToolsListBody(sse.getBytes(StandardCharsets.UTF_8), "text/event-stream;charset=UTF-8", Set.of("machines")),
                StandardCharsets.UTF_8);
        assertTrue(filteredSse.startsWith("id: 1\nevent: message\ndata: "));
        assertTrue(filteredSse.contains("\"name\":\"machines\""));
        assertFalse(filteredSse.contains("\"name\":\"command\""));
        assertFalse(filteredSse.contains("\"name\":\"browser\""));

        assertTrue(McpToolListFilter.isToolsListRequest("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(McpToolListFilter.isToolsListRequest("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"machines\"}}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void liveHttpToolsListDynamicallyFiltersByCredentialGrantsAndScopes() throws Exception {
        var enrollment = enrollments.issue("filter-agent", Duration.ofHours(1));
        var machine = agents.register(new RegisterRequest("filter-agent", "host-filter", "host-filter", "linux", "amd64",
                "v2", "/srv", List.of("command", "files", "desktop", "browser", "file_transfer")), enrollment.token());
        agents.updateMachineMetadata(machine.machineId(), List.of("主力开发机", "linux"), "测试用开发节点");

        var commandOnly = principals.issue(new McpPrincipalService.IssueRequest("filter-user", "cmd-only", 3600L,
                Set.of("mcp:read", "mcp:execute"), Map.of(machine.machineId(), Set.of("command"))));
        var readOnly = principals.issue(new McpPrincipalService.IssueRequest("filter-user", "read-only", 3600L,
                Set.of("mcp:read"), Map.of(machine.machineId(), Set.of("files", "desktop", "task_read"))));
        var fullAccess = principals.issue(new McpPrincipalService.IssueRequest("filter-user", "full", 3600L,
                Set.of("mcp:read", "mcp:execute"),
                Map.of(machine.machineId(), Set.of("command", "files", "desktop", "browser", "artifact", "task_read", "task_cancel"))));

        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        var cmdTools = fetchToolsList(client, commandOnly.token());
        assertEquals(List.of("machines", "command"), toolNames(cmdTools));

        var readTools = fetchToolsList(client, readOnly.token());
        assertEquals(List.of("machines", "files_read", "desktop_observe", "task_read"), toolNames(readTools));

        var allTools = fetchToolsList(client, fullAccess.token());
        assertEquals(
                List.of("machines", "files_read", "files_write", "command", "desktop_observe", "desktop_act",
                        "browser", "artifact", "file_card", "task_read", "task_cancel"),
                toolNames(allTools));

        var readOnlySet = Set.of("machines", "files_read", "desktop_observe", "file_card", "task_read");
        for (var tool : allTools) {
            var name = String.valueOf(tool.get("name"));
            @SuppressWarnings("unchecked")
            var annotations = (Map<String, Object>) tool.get("annotations");
            assertNotNull(annotations, "annotations missing for " + name);
            assertEquals(readOnlySet.contains(name), Boolean.TRUE.equals(annotations.get("readOnlyHint")),
                    "readOnlyHint mismatch for " + name);
            assertEquals(!readOnlySet.contains(name), Boolean.TRUE.equals(annotations.get("destructiveHint")),
                    "destructiveHint mismatch for " + name);
            assertNoComplexSchemaKeywords(tool.get("inputSchema"), name);
        }

        // Verify tools/list payload stays lean under the context-budget byte ceiling.
        var serializedToolsBytes = McpJsonDefaults.getMapper().writeValueAsString(allTools)
                .getBytes(StandardCharsets.UTF_8).length;
        assertTrue(serializedToolsBytes < 33_000,
                "Full 11-tool tools/list JSON exceeded context budget ceiling: " + serializedToolsBytes + " bytes");

        // Verify capability-aware filtering hides desktop/browser/artifact schemas for headless Linux-only credentials.
        var headlessEnroll = enrollments.issue("headless-linux-agent", Duration.ofHours(1));
        var headlessMachine = agents.register(new RegisterRequest("headless-linux-agent", "host-headless", "host-headless",
                "linux", "amd64", "v2", "/srv", List.of("command", "files")), headlessEnroll.token());
        var headlessWildcard = principals.issue(new McpPrincipalService.IssueRequest("filter-user", "headless-full", 3600L,
                Set.of("mcp:read", "mcp:execute"),
                Map.of(headlessMachine.machineId(), Set.of("command", "files", "desktop", "browser", "artifact", "task_read", "task_cancel"))));
        var headlessTools = fetchToolsList(client, headlessWildcard.token());
        assertEquals(List.of("machines", "files_read", "files_write", "command", "task_read", "task_cancel"),
                toolNames(headlessTools));
        var headlessToolsBytes = McpJsonDefaults.getMapper().writeValueAsString(headlessTools)
                .getBytes(StandardCharsets.UTF_8).length;
        assertTrue(headlessToolsBytes < 20_000 && headlessToolsBytes < serializedToolsBytes,
                "Capability-filtered headless tools/list JSON was not meaningfully smaller: " + headlessToolsBytes + " bytes");

        // Verify tools/call passes through unfiltered and returns enriched machine tags & allowed_tools.
        var session = initializeSession(client, commandOnly.token());
        var callJson = postMcp(client, commandOnly.token(), session,
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"machines\",\"arguments\":{\"operation\":\"list\",\"query\":\"主力开发机\"}}}");
        assertTrue(callJson.contains(machine.machineId()), callJson);
        assertTrue(callJson.contains("主力开发机"), callJson);
        assertTrue(callJson.contains("\"allowed_tools\":[\"command\"]"), callJson);

        // Verify stateless multi-replica readiness: arbitrary/stale Mcp-Session-Id never returns 404.
        var statelessCall = postMcp(client, commandOnly.token(), "stale-pod-session-999",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"machines\",\"arguments\":{\"operation\":\"list\"}}}");
        assertTrue(statelessCall.contains(machine.machineId()), statelessCall);

        // Verify native MCP Resources, Resource Templates, and Prompts with credential authorization.
        var resourcesBody = postMcp(client, commandOnly.token(), "",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"resources/list\",\"params\":{}}");
        assertTrue(resourcesBody.contains("rcm://machines"), resourcesBody);

        var templatesBody = postMcp(client, commandOnly.token(), "",
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"resources/templates/list\",\"params\":{}}");
        assertTrue(templatesBody.contains("rcm://machines/{machineId}"), templatesBody);
        assertTrue(templatesBody.contains("rcm://tasks/{taskId}/output"), templatesBody);

        var readMachinesRes = postMcp(client, commandOnly.token(), "",
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"resources/read\",\"params\":{\"uri\":\"rcm://machines\"}}");
        assertTrue(readMachinesRes.contains(machine.machineId()), readMachinesRes);
        assertFalse(readMachinesRes.contains(headlessMachine.machineId()),
                "rcm://machines must filter out unauthorized machines: " + readMachinesRes);

        var readDetailRes = postMcp(client, commandOnly.token(), "",
                "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"resources/read\",\"params\":{\"uri\":\"rcm://machines/" + machine.machineId() + "\"}}");
        assertTrue(readDetailRes.contains("主力开发机"), readDetailRes);

        var promptsList = postMcp(client, commandOnly.token(), "",
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"prompts/list\",\"params\":{}}");
        assertTrue(promptsList.contains("machine-health"), promptsList);
        assertTrue(promptsList.contains("collect-error-logs"), promptsList);
        assertTrue(promptsList.contains("manage-background-service"), promptsList);

        var getPrompt = postMcp(client, commandOnly.token(), "",
                "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"prompts/get\",\"params\":{\"name\":\"collect-error-logs\",\"arguments\":{\"machine_id\":\""
                        + machine.machineId() + "\",\"target_path\":\"/var/log/app.log\"}}}");
        assertTrue(getPrompt.contains("operation='grep'"), getPrompt);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> fetchToolsList(HttpClient client, String token) throws Exception {
        var session = initializeSession(client, token);
        var body = postMcp(client, token, session,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");
        var root = McpJsonDefaults.getMapper().readValue(extractJsonRpc(body), MAP_TYPE);
        var result = (Map<String, Object>) root.get("result");
        return (List<Map<String, Object>>) result.get("tools");
    }

    private String initializeSession(HttpClient client, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"filter-test\",\"version\":\"1\"}}}"))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        return response.headers().firstValue("Mcp-Session-Id").orElse("");
    }

    private String postMcp(HttpClient client, String token, String session, String payload) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json, text/event-stream")
                .header("Content-Type", "application/json");
        if (session != null && !session.isBlank()) builder.header("Mcp-Session-Id", session);
        var response = client.send(builder.POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private static String extractJsonRpc(String raw) {
        var trimmed = raw.trim();
        if (trimmed.startsWith("{")) return trimmed;
        for (var line : trimmed.split("\n")) {
            var clean = line.trim();
            if (clean.startsWith("data:")) {
                var payload = clean.substring(5).trim();
                if (payload.startsWith("{")) return payload;
            }
        }
        fail("No JSON-RPC payload found in response: " + raw);
        return "";
    }

    private static List<String> toolNames(List<Map<String, Object>> tools) {
        return tools.stream().map(tool -> String.valueOf(tool.get("name"))).toList();
    }

    private static void assertNoComplexSchemaKeywords(Object node, String path) {
        if (node instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                var key = String.valueOf(entry.getKey());
                assertFalse(FORBIDDEN_SCHEMA_KEYWORDS.contains(key),
                        "Input schema contains Gemini-incompatible keyword '" + key + "' at " + path);
                assertNoComplexSchemaKeywords(entry.getValue(), path + "." + key);
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                assertNoComplexSchemaKeywords(list.get(i), path + "[" + i + "]");
            }
        }
    }
}
