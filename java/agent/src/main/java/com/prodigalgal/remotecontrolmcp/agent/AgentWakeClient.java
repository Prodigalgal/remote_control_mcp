package com.prodigalgal.remotecontrolmcp.agent;

import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import com.prodigalgal.remotecontrolmcp.protocol.RuntimeEnvironment;
import com.prodigalgal.remotecontrolmcp.protocol.TransportNegotiation;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * WebSocket instant wake-up channel enabled by default. It carries only a
 * bounded "wake" hint; task data, authentication refresh and ordering remain
 * on the HTTPS poll endpoint. When WebSocket is unavailable or interrupted,
 * the Agent transparently falls back to HTTPS long-polling with zero task loss.
 */
final class AgentWakeClient implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(AgentWakeClient.class.getName());
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MAX_RECONNECT_DELAY = Duration.ofMinutes(2);
    private static final Duration DEFAULT_PING_INTERVAL = Duration.ofSeconds(25);
    private static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(55);
    private static final Duration DEFAULT_SEND_TIMEOUT = Duration.ofSeconds(10);
    private static final long FORCE_RECONNECT_COOLDOWN_NANOS = Duration.ofSeconds(15).toNanos();

    private final AgentConfig config;
    private final AtomicReference<AgentIdentity> identity;
    private final Runnable wake;
    private final HttpClient http;
    private final Duration pingInterval;
    private final Duration idleTimeout;
    private final Duration sendTimeout;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicLong lastWakeSequence = new AtomicLong();
    private final AtomicLong lastActivityNanos = new AtomicLong();
    private final AtomicLong lastForceReconnectNanos = new AtomicLong();
    private final AtomicReference<WebSocket> socket = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> activeLatch = new AtomicReference<>();
    private volatile Thread loop;

    private AgentWakeClient(AgentConfig config, AgentIdentity identity, Runnable wake, HttpClient http,
                            Duration pingInterval, Duration idleTimeout, Duration sendTimeout) {
        this.config = config;
        this.identity = new AtomicReference<>(identity);
        this.wake = wake;
        this.http = http;
        this.pingInterval = pingInterval == null || pingInterval.isZero() || pingInterval.isNegative()
                ? DEFAULT_PING_INTERVAL : pingInterval;
        this.idleTimeout = idleTimeout == null || idleTimeout.isZero() || idleTimeout.isNegative()
                ? DEFAULT_IDLE_TIMEOUT : idleTimeout;
        this.sendTimeout = sendTimeout == null || sendTimeout.isZero() || sendTimeout.isNegative()
                ? DEFAULT_SEND_TIMEOUT : sendTimeout;
    }

    static AgentWakeClient startIfEnabled(AgentConfig config, AgentIdentity identity, Runnable wake) {
        return startIfEnabled(config, identity, wake, null);
    }

    static AgentWakeClient startIfEnabled(AgentConfig config, AgentIdentity identity, Runnable wake,
                                          HttpClient sharedHttp) {
        var mode = RuntimeEnvironment.getOrDefault("REMOTE_CONTROL_MCP_AGENT_WAKE_TRANSPORT", "websocket")
                .trim().toLowerCase(Locale.ROOT);
        if (!"websocket".equals(mode) && !"ws".equals(mode)) {
            return null;
        }
        var http = sharedHttp != null ? sharedHttp
                : HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        var client = new AgentWakeClient(config, identity, wake, http,
                DEFAULT_PING_INTERVAL, DEFAULT_IDLE_TIMEOUT, DEFAULT_SEND_TIMEOUT);
        client.start();
        return client;
    }

    static AgentWakeClient forTest(AgentConfig config, AgentIdentity identity, Runnable wake, HttpClient http) {
        return new AgentWakeClient(config, identity, wake, http,
                DEFAULT_PING_INTERVAL, DEFAULT_IDLE_TIMEOUT, DEFAULT_SEND_TIMEOUT);
    }

    static AgentWakeClient forTest(AgentConfig config, AgentIdentity identity, Runnable wake, HttpClient http,
                                   Duration pingInterval, Duration idleTimeout) {
        return new AgentWakeClient(config, identity, wake, http, pingInterval, idleTimeout, Duration.ofSeconds(5));
    }

    boolean isConnected() {
        return !closed.get() && ready.get() && socket.get() != null;
    }

    void start() {
        if (loop != null) return;
        loop = Thread.ofVirtual().name("rcm-agent-wake").start(this::runLoop);
    }

    void updateIdentity(AgentIdentity value) {
        if (value == null) return;
        identity.set(value);
        closeSocket();
    }

    /**
     * Immediately abort a stale or half-open WebSocket when Center reports no
     * active cluster session for this machine. Bounded by a cooldown so transient
     * control-plane hiccups cannot cause a reconnect storm.
     */
    void forceReconnect() {
        if (closed.get()) return;
        var now = System.nanoTime();
        var previous = lastForceReconnectNanos.get();
        if (previous != 0L && (now - previous) < FORCE_RECONNECT_COOLDOWN_NANOS) {
            return;
        }
        if (!lastForceReconnectNanos.compareAndSet(previous, now)) {
            return;
        }
        LOG.warning("Center reported no active WebSocket session for this Agent; aborting stale socket and reconnecting");
        ready.set(false);
        var current = socket.getAndSet(null);
        if (current != null) {
            try { current.abort(); } catch (RuntimeException ignored) { }
        }
        var latch = activeLatch.get();
        if (latch != null) latch.countDown();
        try { wake.run(); } catch (RuntimeException ignored) { }
    }

    private void runLoop() {
        var delay = config.pollInterval();
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            var latch = new CountDownLatch(1);
            try {
                var current = identity.get();
                var future = http.newWebSocketBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .header("Authorization", "Bearer " + current.token())
                        .header("X-Machine-ID", current.machineId())
                        .header(TransportNegotiation.HEADER_CAPABILITIES, TransportNegotiation.AGENT_CAPABILITIES)
                        .header(TransportNegotiation.HEADER_PREFERRED, TransportNegotiation.WEBSOCKET)
                        .buildAsync(websocketUri(config.centerUrl()), new Listener(latch));
                var connected = future.get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                lastActivityNanos.set(System.nanoTime());
                socket.set(connected);
                activeLatch.set(latch);
                delay = config.pollInterval();
                while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                    if (latch.await(pingInterval.toMillis(), TimeUnit.MILLISECONDS)) {
                        break;
                    }
                    var silentNanos = System.nanoTime() - lastActivityNanos.get();
                    if (silentNanos >= idleTimeout.toNanos()) {
                        LOG.warning(() -> "Agent WebSocket wake channel stalled without server activity for "
                                + Duration.ofNanos(silentNanos).toSeconds() + "s; aborting zombie socket and reconnecting");
                        ready.set(false);
                        try { wake.run(); } catch (RuntimeException ignored) { }
                        try { connected.abort(); } catch (RuntimeException ignored) { }
                        break;
                    }
                    try {
                        connected.sendText("{\"type\":\"ping\"}", true)
                                .get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        try { connected.abort(); } catch (RuntimeException ignored) { }
                        throw exception;
                    } catch (Exception pingFailure) {
                        if (!closed.get()) {
                            LOG.log(Level.WARNING, "Agent WebSocket keepalive ping failed; aborting stale socket", pingFailure);
                        }
                        ready.set(false);
                        try { wake.run(); } catch (RuntimeException ignored) { }
                        try { connected.abort(); } catch (RuntimeException ignored) { }
                        break;
                    }
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception exception) {
                if (!closed.get()) {
                    LOG.log(Level.FINE, "Agent WebSocket wake channel unavailable; HTTPS long-poll remains active", exception);
                }
                delay = nextDelay(delay);
            } finally {
                activeLatch.compareAndSet(latch, null);
                var wasReady = ready.getAndSet(false);
                socket.set(null);
                if (wasReady && !closed.get()) {
                    try { wake.run(); } catch (RuntimeException ignored) { }
                }
            }
            if (!closed.get()) {
                try {
                    Thread.sleep(delay.toMillis());
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private static Duration nextDelay(Duration current) {
        var millis = Math.min(MAX_RECONNECT_DELAY.toMillis(),
                Math.max(250L, Math.max(1L, current.toMillis()) * 2L));
        return Duration.ofMillis(millis);
    }

    private void closeSocket() {
        ready.set(false);
        var current = socket.getAndSet(null);
        if (current != null) {
            try {
                current.sendClose(WebSocket.NORMAL_CLOSURE, "reconnect");
            } catch (RuntimeException ignored) {
                current.abort();
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        closeSocket();
        var current = loop;
        if (current != null) current.interrupt();
    }

    static URI websocketUri(URI centerUrl) {
        if (centerUrl == null || centerUrl.getHost() == null) {
            throw new IllegalArgumentException("centerUrl is required");
        }
        var scheme = "https".equalsIgnoreCase(centerUrl.getScheme()) ? "wss" : "ws";
        try {
            return new URI(scheme, centerUrl.getUserInfo(), centerUrl.getHost(), centerUrl.getPort(),
                    "/agent/v1/ws", null, null);
        } catch (java.net.URISyntaxException exception) {
            throw new IllegalArgumentException("centerUrl cannot be converted to WebSocket URI", exception);
        }
    }

    private final class Listener implements WebSocket.Listener {
        private final CountDownLatch disconnected;

        private Listener(CountDownLatch disconnected) {
            this.disconnected = disconnected;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            lastWakeSequence.set(0L);
            lastActivityNanos.set(System.nanoTime());
            webSocket.request(1);
        }

        @Override
        public CompletableFuture<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            lastActivityNanos.set(System.nanoTime());
            webSocket.request(1);
            if (last) handleWakeMessage(data);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            lastActivityNanos.set(System.nanoTime());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            lastActivityNanos.set(System.nanoTime());
            webSocket.request(1);
            return null;
        }

        private void handleWakeMessage(CharSequence data) {
            if (data == null || data.length() == 0 || data.length() > 4096) return;
            try {
                @SuppressWarnings("unchecked")
                var value = JsonCodec.read(data.toString().getBytes(StandardCharsets.UTF_8), Map.class);
                var type = String.valueOf(value.get("type"));
                if ("ready".equals(type)) {
                    ready.set(true);
                    wake.run();
                    return;
                }
                if (!"wake".equals(type)) return;
                var rawSequence = value.get("sequence");
                if (rawSequence instanceof Number number && !acceptWakeSequence(number.longValue())) return;
                wake.run();
            } catch (RuntimeException exception) {
                LOG.log(Level.FINE, "Agent wake message/callback failed", exception);
            }
        }

        private boolean acceptWakeSequence(long sequence) {
            return AgentWakeClient.acceptWakeSequence(lastWakeSequence, sequence);
        }

        @Override
        public CompletableFuture<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            var wasReady = ready.getAndSet(false);
            disconnected.countDown();
            if (wasReady && !closed.get()) {
                try { wake.run(); } catch (RuntimeException ignored) { }
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            var wasReady = ready.getAndSet(false);
            disconnected.countDown();
            if (wasReady && !closed.get()) {
                try { wake.run(); } catch (RuntimeException ignored) { }
            }
            if (!closed.get()) LOG.log(Level.FINE, "Agent WebSocket wake channel closed", error);
        }
    }

    /** Accept only a strictly newer positive server sequence. */
    static boolean acceptWakeSequence(AtomicLong lastSequence, long sequence) {
        if (lastSequence == null || sequence <= 0) return false;
        while (true) {
            var previous = lastSequence.get();
            if (sequence <= previous) return false;
            if (lastSequence.compareAndSet(previous, sequence)) return true;
        }
    }
}
