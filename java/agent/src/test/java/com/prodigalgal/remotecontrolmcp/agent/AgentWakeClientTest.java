package com.prodigalgal.remotecontrolmcp.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class AgentWakeClientTest {
    @Test
    void convertsCenterHttpSchemeToWebSocketEndpoint() {
        assertEquals("wss://center.example.test/agent/v1/ws",
                AgentWakeClient.websocketUri(URI.create("https://center.example.test/base")).toString());
        assertEquals("ws://127.0.0.1:8080/agent/v1/ws",
                AgentWakeClient.websocketUri(URI.create("http://127.0.0.1:8080")).toString());
    }

    @Test
    void websocketFeatureIsOptInWithoutChangingDefaultPolling() {
        var config = new AgentConfig(URI.create("http://127.0.0.1:8080"), "", "wake-agent", "wake-host",
                Path.of(".").toAbsolutePath().toString(), List.of("command"),
                false, Path.of("."), Duration.ofMillis(250), 1);
        // No socket is opened by constructing the client; this guards the
        // low-resource, explicit-opt-in behavior used by the runtime.
        var client = AgentWakeClient.forTest(config, new AgentIdentity("machine", "token"), () -> { },
                HttpClient.newHttpClient());
        client.close();
    }

    @Test
    void transportClientExposesSharedHttpClientForWebSocketReuse() {
        var transport = new AgentTransportClient(URI.create("https://center.example.test"), 25);
        org.junit.jupiter.api.Assertions.assertNotNull(transport.sharedHttpClient());
    }

    @Test
    void wakeSequencesAreStrictlyMonotonic() {
        var last = new AtomicLong();
        assertTrue(AgentWakeClient.acceptWakeSequence(last, 4));
        assertFalse(AgentWakeClient.acceptWakeSequence(last, 4));
        assertFalse(AgentWakeClient.acceptWakeSequence(last, 3));
        assertTrue(AgentWakeClient.acceptWakeSequence(last, 5));
        assertFalse(AgentWakeClient.acceptWakeSequence(last, 0));
    }

    @Test
    void activePingKeepsHealthySocketAliveAndDeadmanWatchdogAbortsSilentZombieSocket() throws Exception {
        // First connection simulates a half-open zombie blackhole (sends ready, ignores all pings).
        // Second connection replies pong to pings and stays healthy past idleTimeout.
        var connections = new AtomicInteger();
        var secondConnected = new CountDownLatch(1);
        var pongsSentOnSecond = new CountDownLatch(2);
        var wakeCount = new AtomicInteger();
        try (var wsServer = new EmbeddedWsTestServer((connNo, in, out) -> {
            connections.incrementAndGet();
            writeTextFrame(out, "{\"type\":\"ready\"}");
            if (connNo == 1) {
                // Simulate NAT blackhole: consume bytes silently without ever replying pong.
                byte[] sink = new byte[512];
                while (in.read(sink) >= 0) {
                    // swallow silently until client deadman watchdog aborts socket
                }
            } else {
                secondConnected.countDown();
                while (true) {
                    var msg = readClientTextFrame(in);
                    if (msg == null) break;
                    if (msg.contains("\"ping\"")) {
                        writeTextFrame(out, "{\"type\":\"pong\"}");
                        pongsSentOnSecond.countDown();
                    }
                }
            }
        })) {
            var config = new AgentConfig(URI.create("http://127.0.0.1:" + wsServer.port()), "", "wake-agent", "wake-host",
                    Path.of(".").toAbsolutePath().toString(), List.of("command"),
                    false, Path.of("."), Duration.ofMillis(60), 1);
            try (var client = AgentWakeClient.forTest(config, new AgentIdentity("m-zombie", "tok"),
                    wakeCount::incrementAndGet, HttpClient.newHttpClient(),
                    Duration.ofMillis(80), Duration.ofMillis(220))) {
                client.start();
                assertTrue(secondConnected.await(5, TimeUnit.SECONDS),
                        "deadman watchdog must abort silent zombie socket #1 and reconnect as socket #2");
                assertTrue(pongsSentOnSecond.await(5, TimeUnit.SECONDS),
                        "healthy socket #2 must stay alive via active ping/pong past idleTimeout");
                assertTrue(client.isConnected(), "healthy socket #2 must remain connected");
                assertEquals(2, connections.get(), "healthy socket #2 must not spuriously reconnect");
                assertTrue(wakeCount.get() >= 2, "disconnect + reconnect must signal AgentRuntime wake");
            }
        }
    }

    @Test
    void forceReconnectImmediatelyRecyclesStaleSocket() throws Exception {
        var firstReady = new CountDownLatch(1);
        var reconnected = new CountDownLatch(1);
        try (var wsServer = new EmbeddedWsTestServer((connNo, in, out) -> {
            writeTextFrame(out, "{\"type\":\"ready\"}");
            if (connNo == 1) firstReady.countDown();
            else reconnected.countDown();
            byte[] sink = new byte[512];
            while (in.read(sink) >= 0) { }
        })) {
            var config = new AgentConfig(URI.create("http://127.0.0.1:" + wsServer.port()), "", "wake-agent", "wake-host",
                    Path.of(".").toAbsolutePath().toString(), List.of("command"),
                    false, Path.of("."), Duration.ofMillis(60), 1);
            try (var client = AgentWakeClient.forTest(config, new AgentIdentity("m-force", "tok"),
                    () -> { }, HttpClient.newHttpClient(),
                    Duration.ofSeconds(30), Duration.ofSeconds(60))) {
                client.start();
                assertTrue(firstReady.await(5, TimeUnit.SECONDS));
                // Wait briefly until client processes ready frame.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!client.isConnected() && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertTrue(client.isConnected());
                client.forceReconnect();
                assertFalse(client.isConnected());
                assertTrue(reconnected.await(5, TimeUnit.SECONDS), "forceReconnect must open a fresh WebSocket immediately");
            }
        }
    }

    @FunctionalInterface
    private interface WsHandler {
        void handle(int connectionNumber, InputStream in, OutputStream out) throws Exception;
    }

    private static final class EmbeddedWsTestServer implements AutoCloseable {
        private final ServerSocket server;
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final AtomicInteger counter = new AtomicInteger();
        private volatile boolean closed;

        EmbeddedWsTestServer(WsHandler handler) throws IOException {
            this.server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().name("test-ws-accept").start(() -> {
                while (!closed) {
                    try {
                        var socket = server.accept();
                        sockets.add(socket);
                        int connNo = counter.incrementAndGet();
                        Thread.ofVirtual().name("test-ws-conn-" + connNo).start(() -> serve(socket, connNo, handler));
                    } catch (IOException ignored) {
                        if (closed) break;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve(Socket socket, int connNo, WsHandler handler) {
            try (socket) {
                var in = socket.getInputStream();
                var out = socket.getOutputStream();
                var headers = readHttpHeaders(in);
                String key = null;
                for (var line : headers.split("\r\n")) {
                    if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, "Sec-WebSocket-Key:".length())) {
                        key = line.substring("Sec-WebSocket-Key:".length()).trim();
                    }
                }
                if (key == null) return;
                var accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
                var response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                handler.handle(connNo, in, out);
            } catch (Exception ignored) {
            }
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

    private static String readHttpHeaders(InputStream in) throws IOException {
        var buf = new java.io.ByteArrayOutputStream(256);
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') matched++;
            else matched = (b == '\r') ? 1 : 0;
            if (matched == 4) break;
        }
        return buf.toString(StandardCharsets.US_ASCII);
    }

    private static void writeTextFrame(OutputStream out, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        out.write(0x81);
        out.write(payload.length);
        out.write(payload);
        out.flush();
    }

    private static String readClientTextFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;
        boolean masked = (b1 & 0x80) != 0;
        int len = b1 & 0x7F;
        byte[] mask = new byte[4];
        if (masked && in.readNBytes(mask, 0, 4) < 4) return null;
        byte[] payload = in.readNBytes(len);
        if (payload.length < len) return null;
        if (masked) {
            for (int i = 0; i < len; i++) {
                payload[i] = (byte) (payload[i] ^ mask[i % 4]);
            }
        }
        return new String(payload, StandardCharsets.UTF_8);
    }
}
