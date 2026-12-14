package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ValkeyRespClientTest {
    @Test
    void supportsAuthCrudBinaryAppendRangeAndPubSubAgainstRespServer() throws Exception {
        try (var server = new EmbeddedRespServer("test-secret-pass")) {
            var config = new ValkeyConfig(true, "127.0.0.1", server.port(), "", "test-secret-pass",
                    1000, 1500, 8, 500L, "rcm:");
            try (var client = new ValkeyRespClient(config)) {
                assertTrue(client.ping());
                assertTrue(client.isHealthy());

                assertTrue(client.setStringEx("rcm:hb:m1", "online-1", 45));
                assertTrue(client.setStringEx("rcm:hb:m2", "online-2", 45));
                assertEquals("online-1", client.getString("rcm:hb:m1"));
                assertEquals(Arrays.asList("online-1", null, "online-2"),
                        client.mgetStrings(List.of("rcm:hb:m1", "rcm:hb:missing", "rcm:hb:m2")));

                // NX lock deduplication
                assertTrue(client.setNxEx("rcm:bkt:m1:100", "1", 300));
                assertFalse(client.setNxEx("rcm:bkt:m1:100", "1", 300));

                // Binary-safe streaming APPEND + GETRANGE
                byte[] chunk1 = "hello ".getBytes(StandardCharsets.UTF_8);
                byte[] chunk2 = "valkey\n".getBytes(StandardCharsets.UTF_8);
                assertEquals(6L, client.appendWithExpire("rcm:out:t1", chunk1, 3600));
                assertEquals(13L, client.appendWithExpire("rcm:out:t1", chunk2, 3600));

                var slice = client.getRangeWithLength("rcm:out:t1", 6, 7);
                assertNotNull(slice);
                assertTrue(slice.exists());
                assertEquals(13L, slice.totalBytes());
                assertArrayEquals(chunk2, slice.slice());

                var missingSlice = client.getRangeWithLength("rcm:out:missing", 0, 16);
                assertNotNull(missingSlice);
                assertFalse(missingSlice.exists());

                assertEquals(1L, client.del("rcm:out:t1"));
                assertNull(client.getBytes("rcm:out:t1"));

                // Pub/Sub live fan-out
                var received = new CountDownLatch(1);
                var messages = new CopyOnWriteArrayList<String>();
                client.subscribe("rcm:pub:agent_wake", msg -> {
                    messages.add(msg);
                    received.countDown();
                });
                // Wait briefly for the virtual-thread subscriber to register on wire
                for (int i = 0; i < 40 && server.subscriberCount("rcm:pub:agent_wake") == 0; i++) {
                    Thread.sleep(25);
                }
                assertTrue(client.publish("rcm:pub:agent_wake", "inst1|machine-01"));
                assertTrue(received.await(3, TimeUnit.SECONDS));
                assertEquals(List.of("inst1|machine-01"), messages);
            }
        }
    }

    @Test
    void opensCircuitBreakerFastWhenUnreachableAndRecoversCleanly() throws Exception {
        int deadPort;
        try (var probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            deadPort = probe.getLocalPort();
        }
        var config = new ValkeyConfig(true, "127.0.0.1", deadPort, "", "",
                200, 200, 4, 400L, "rcm:");
        try (var client = new ValkeyRespClient(config)) {
            assertNull(client.getString("rcm:any"));
            assertFalse(client.isHealthy());
            assertTrue(client.fallbacksTotal() >= 1);

            // Second call while circuit is open returns immediately without socket I/O
            long opsBefore = client.operationsTotal();
            assertNull(client.getString("rcm:any-2"));
            assertEquals(opsBefore, client.operationsTotal());
        }
    }

    @Test
    void agentWakeRegistryTracksValkeyClusterPresenceEmitsReconnectHintAndExposesTrueMetrics() throws Exception {
        try (var server = new EmbeddedRespServer("ws-presence-secret")) {
            var config = new ValkeyConfig(true, "127.0.0.1", server.port(), "", "ws-presence-secret",
                    1000, 1500, 8, 500L, "rcm:");
            try (var valkeyA = new ValkeyRespClient(config);
                 var valkeyB = new ValkeyRespClient(config);
                 var async = new CenterAsyncExecutor()) {
                var beansA = new org.springframework.beans.factory.support.StaticListableBeanFactory();
                beansA.addBean("valkey", valkeyA);
                var beansB = new org.springframework.beans.factory.support.StaticListableBeanFactory();
                beansB.addBean("valkey", valkeyB);
                try (var replicaA = new AgentWakeRegistry(null, beansA.getBeanProvider(ValkeyRespClient.class));
                     var replicaB = new AgentWakeRegistry(null, beansB.getBeanProvider(ValkeyRespClient.class))) {
                    var registry = AgentRegistry.forTest("ws-enroll");
                    var regReq = new com.prodigalgal.remotecontrolmcp.protocol.RegisterRequest(
                            "ws-node", "ws-node", "ws-node", "linux", "arm64", "v0.1.49", "/", List.of("command"));
                    var machine = registry.register(regReq, "ws-enroll");

                    var controllerBeans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
                    controllerBeans.addBean("wakes", replicaB);
                    var controller = new AgentController(registry, new TaskService(registry),
                            org.mockito.Mockito.mock(UpgradeService.class),
                            org.mockito.Mockito.mock(AgentConfigurationService.class),
                            async, null, controllerBeans.getBeanProvider(AgentWakeRegistry.class));

                    // Before any WebSocket connects: polling with X-RCM-WS-Active=1 gets X-RCM-WS-Reconnect=true
                    var pollReq = new com.prodigalgal.remotecontrolmcp.protocol.PollRequest(
                            List.of(), 1, List.of("command"), regReq.metadata());
                    var zombieReply = controller.poll("Bearer " + machine.token(), machine.machineId(),
                            null, null, "1", "1", pollReq, 0).get(3, TimeUnit.SECONDS);
                    assertEquals("true", zombieReply.getHeaders().getFirst(
                            com.prodigalgal.remotecontrolmcp.protocol.TransportNegotiation.HEADER_WS_RECONNECT));

                    // Register live WebSocket on Replica A -> Replica B sees cluster presence via Valkey
                    var session = org.mockito.Mockito.mock(org.springframework.web.socket.WebSocketSession.class);
                    org.mockito.Mockito.when(session.isOpen()).thenReturn(true);
                    assertTrue(replicaA.register(machine.machineId(), session));
                    assertEquals(1, replicaA.activeSessionCount());
                    assertEquals(1, replicaA.activeMachineCount());
                    assertTrue(replicaA.hasClusterSession(machine.machineId()));
                    assertTrue(replicaB.hasClusterSession(machine.machineId()));

                    var healthyReply = controller.poll("Bearer " + machine.token(), machine.machineId(),
                            null, null, "1", "1", pollReq, 0).get(3, TimeUnit.SECONDS);
                    assertNull(healthyReply.getHeaders().getFirst(
                            com.prodigalgal.remotecontrolmcp.protocol.TransportNegotiation.HEADER_WS_RECONNECT));

                    // True Center-side Prometheus metrics reflect Replica A's real live session count
                    var tokens = org.mockito.Mockito.mock(CenterTokenConfig.class);
                    org.mockito.Mockito.when(tokens.acceptsAdmin("metrics-admin-token-123456")).thenReturn(true);
                    var metrics = new MetricsController(tokens, registry, new TaskService(registry),
                            org.mockito.Mockito.mock(UpgradeService.class), null, async,
                            null, valkeyA, null, null, replicaA);
                    var body = metrics.metrics("Bearer metrics-admin-token-123456").get(3, TimeUnit.SECONDS).getBody();
                    assertNotNull(body);
                    assertTrue(body.contains("remote_control_mcp_center_websocket_sessions 1"));
                    assertTrue(body.contains("remote_control_mcp_center_websocket_machines 1"));

                    // Unregister on Replica A -> cluster presence cleared asynchronously -> Replica B detects missing session
                    replicaA.unregister(machine.machineId(), session);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (replicaB.hasClusterSession(machine.machineId()) && System.nanoTime() < deadline) {
                        Thread.sleep(20);
                    }
                    assertFalse(replicaB.hasClusterSession(machine.machineId()));
                }
            }
        }
    }

    /** Minimal in-process RESP2 test server supporting AUTH, KV, APPEND/GETRANGE, and PUB/SUB. */
    static final class EmbeddedRespServer implements AutoCloseable {
        private final String requiredPassword;
        private final ServerSocket server;
        private final Map<String, byte[]> store = new ConcurrentHashMap<>();
        private final Map<String, Set<OutputStream>> channels = new ConcurrentHashMap<>();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile boolean closed;

        EmbeddedRespServer(String requiredPassword) throws IOException {
            this.requiredPassword = requiredPassword == null ? "" : requiredPassword;
            this.server = new ServerSocket(0, 32, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(this::acceptLoop);
        }

        int port() {
            return server.getLocalPort();
        }

        int subscriberCount(String channel) {
            var subs = channels.get(channel);
            return subs == null ? 0 : subs.size();
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    var socket = server.accept();
                    sockets.add(socket);
                    Thread.ofVirtual().start(() -> handleClient(socket));
                } catch (IOException ignored) {
                    if (closed) break;
                }
            }
        }

        @SuppressWarnings("unchecked")
        private void handleClient(Socket socket) {
            boolean authed = requiredPassword.isEmpty();
            try (var in = new BufferedInputStream(socket.getInputStream());
                 var out = new BufferedOutputStream(socket.getOutputStream())) {
                while (!closed && !socket.isClosed()) {
                    Object raw = ValkeyRespClient.readReply(in);
                    if (!(raw instanceof List<?> list) || list.isEmpty()) break;
                    var args = (List<byte[]>) list;
                    var cmd = new String(args.get(0), StandardCharsets.UTF_8).toUpperCase();
                    if ("AUTH".equals(cmd)) {
                        var pass = new String(args.get(args.size() - 1), StandardCharsets.UTF_8);
                        if (requiredPassword.equals(pass)) {
                            authed = true;
                            writeSimple(out, "OK");
                        } else {
                            writeError(out, "ERR invalid password");
                        }
                        out.flush();
                        continue;
                    }
                    if (!authed) {
                        writeError(out, "NOAUTH Authentication required.");
                        out.flush();
                        continue;
                    }
                    switch (cmd) {
                        case "PING" -> writeSimple(out, "PONG");
                        case "GET" -> writeBulk(out, store.get(str(args.get(1))));
                        case "MGET" -> {
                            out.write(("*" + (args.size() - 1) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                            for (int i = 1; i < args.size(); i++) {
                                writeBulk(out, store.get(str(args.get(i))));
                            }
                        }
                        case "SET" -> {
                            var key = str(args.get(1));
                            var val = args.get(2);
                            boolean nx = false;
                            for (int i = 3; i < args.size(); i++) {
                                if ("NX".equalsIgnoreCase(str(args.get(i)))) nx = true;
                            }
                            if (nx) {
                                var prev = store.putIfAbsent(key, val);
                                if (prev == null) writeSimple(out, "OK");
                                else writeBulk(out, null);
                            } else {
                                store.put(key, val);
                                writeSimple(out, "OK");
                            }
                        }
                        case "DEL" -> {
                            long removed = 0;
                            for (int i = 1; i < args.size(); i++) {
                                if (store.remove(str(args.get(i))) != null) removed++;
                            }
                            writeInt(out, removed);
                        }
                        case "EXISTS" -> writeInt(out, store.containsKey(str(args.get(1))) ? 1L : 0L);
                        case "EXPIRE" -> writeInt(out, store.containsKey(str(args.get(1))) ? 1L : 0L);
                        case "INCR" -> {
                            var key = str(args.get(1));
                            var updated = store.compute(key, (k, existing) -> {
                                long cur = existing == null ? 0L : Long.parseLong(new String(existing, StandardCharsets.UTF_8).trim());
                                return Long.toString(cur + 1L).getBytes(StandardCharsets.UTF_8);
                            });
                            writeInt(out, Long.parseLong(new String(updated, StandardCharsets.UTF_8)));
                        }
                        case "STRLEN" -> {
                            var cur = store.get(str(args.get(1)));
                            writeInt(out, cur == null ? 0L : cur.length);
                        }
                        case "APPEND" -> {
                            var key = str(args.get(1));
                            var chunk = args.get(2);
                            var updated = store.compute(key, (k, existing) -> {
                                if (existing == null || existing.length == 0) return chunk;
                                var buf = new ByteArrayOutputStream(existing.length + chunk.length);
                                buf.writeBytes(existing);
                                buf.writeBytes(chunk);
                                return buf.toByteArray();
                            });
                            writeInt(out, updated.length);
                        }
                        case "GETRANGE" -> {
                            var cur = store.get(str(args.get(1)));
                            if (cur == null || cur.length == 0) {
                                writeBulk(out, new byte[0]);
                            } else {
                                int start = Integer.parseInt(str(args.get(2)));
                                int end = Integer.parseInt(str(args.get(3)));
                                if (end < 0) end = cur.length + end;
                                if (start >= cur.length || start > end) {
                                    writeBulk(out, new byte[0]);
                                } else {
                                    int clampedEnd = Math.min(cur.length - 1, end);
                                    writeBulk(out, Arrays.copyOfRange(cur, Math.max(0, start), clampedEnd + 1));
                                }
                            }
                        }
                        case "SUBSCRIBE" -> {
                            for (int i = 1; i < args.size(); i++) {
                                var ch = str(args.get(i));
                                channels.computeIfAbsent(ch, ignored -> ConcurrentHashMap.newKeySet()).add(out);
                                synchronized (out) {
                                    out.write("*3\r\n".getBytes(StandardCharsets.US_ASCII));
                                    writeBulk(out, "subscribe".getBytes(StandardCharsets.UTF_8));
                                    writeBulk(out, ch.getBytes(StandardCharsets.UTF_8));
                                    writeInt(out, i);
                                }
                            }
                        }
                        case "PUBLISH" -> {
                            var ch = str(args.get(1));
                            var msg = args.get(2);
                            var subs = channels.getOrDefault(ch, Set.of());
                            long delivered = 0;
                            for (var subOut : new ArrayList<>(subs)) {
                                try {
                                    synchronized (subOut) {
                                        subOut.write("*3\r\n".getBytes(StandardCharsets.US_ASCII));
                                        writeBulk(subOut, "message".getBytes(StandardCharsets.UTF_8));
                                        writeBulk(subOut, ch.getBytes(StandardCharsets.UTF_8));
                                        writeBulk(subOut, msg);
                                        subOut.flush();
                                    }
                                    delivered++;
                                } catch (IOException dead) {
                                    subs.remove(subOut);
                                }
                            }
                            writeInt(out, delivered);
                        }
                        default -> writeError(out, "ERR unsupported command " + cmd);
                    }
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }

        private static String str(byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }

        private static void writeSimple(OutputStream out, String text) throws IOException {
            out.write('+');
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{'\r', '\n'});
        }

        private static void writeError(OutputStream out, String text) throws IOException {
            out.write('-');
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.write(new byte[]{'\r', '\n'});
        }

        private static void writeInt(OutputStream out, long val) throws IOException {
            out.write(':');
            out.write(Long.toString(val).getBytes(StandardCharsets.US_ASCII));
            out.write(new byte[]{'\r', '\n'});
        }

        private static void writeBulk(OutputStream out, byte[] data) throws IOException {
            if (data == null) {
                out.write("$-1\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            out.write('$');
            out.write(Integer.toString(data.length).getBytes(StandardCharsets.US_ASCII));
            out.write(new byte[]{'\r', '\n'});
            out.write(data);
            out.write(new byte[]{'\r', '\n'});
        }

        @Override
        public void close() throws IOException {
            closed = true;
            server.close();
            for (var s : sockets) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }
}
