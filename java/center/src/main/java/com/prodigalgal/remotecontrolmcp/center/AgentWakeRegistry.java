package com.prodigalgal.remotecontrolmcp.center;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.CloseStatus;

/**
 * Low-cost wake-up fan-out for the connected Agent sessions. The local map
 * avoids a database round trip for the common single-replica case; when
 * PostgreSQL is enabled, LISTEN/NOTIFY also bridges sessions connected to a
 * different Center replica. It is only an acceleration hint: PostgreSQL task
 * rows remain the source of truth and the HTTPS long-poll deadline repairs a
 * missed notification.
 */
@Component
public final class AgentWakeRegistry implements AutoCloseable {
    private static final String CHANNEL = "rcm_agent_wake";
    private static final Logger LOG = Logger.getLogger(AgentWakeRegistry.class.getName());
    private static final int MAX_TOTAL_SESSIONS = 1024;
    private static final int MAX_SESSIONS_PER_MACHINE = 8;
    // pgjdbc's zero-timeout notification overload is a non-blocking probe,
    // not an infinite wait. A bounded socket wait avoids an idle hot loop
    // while still letting the reconnect path notice a broken connection.
    private static final int NOTIFICATION_WAIT_MILLIS = 30_000;
    private static final long KEEPALIVE_INTERVAL_MILLIS = 25_000L;
    private static final int WS_PRESENCE_TTL_SECONDS = 90;
    private final Map<String, Set<WebSocketSession>> sessions = new ConcurrentHashMap<>();
    private final Map<String, WaitState> waitStates = new ConcurrentHashMap<>();
    private final ExecutorService sender = Executors.newVirtualThreadPerTaskExecutor();
    private final ExecutorService database = Executors.newVirtualThreadPerTaskExecutor();
    private final DataSource dataSource;
    private final ValkeyRespClient valkey;
    private final String instanceId = UUID.randomUUID().toString();
    private final Set<String> pendingDatabaseSignals = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sessionCount = new AtomicInteger();
    private final AtomicReference<Connection> listenerConnection = new AtomicReference<>();
    private final AtomicBoolean keepaliveStarted = new AtomicBoolean();
    private volatile Thread keepaliveThread;
    private final AtomicBoolean closed = new AtomicBoolean();

    @org.springframework.beans.factory.annotation.Autowired
    public AgentWakeRegistry(ObjectProvider<DataSource> dataSourceProvider,
                             ObjectProvider<ValkeyRespClient> valkeyProvider) {
        this.dataSource = dataSourceProvider == null ? null : dataSourceProvider.getIfAvailable();
        this.valkey = valkeyProvider == null ? null : valkeyProvider.getIfAvailable();
        if (this.valkey != null && this.valkey.isEnabled()) {
            this.valkey.subscribe(this.valkey.config().key("pub:agent_wake"), this::dispatchNotification);
        } else if (this.dataSource != null) {
            database.execute(this::listenLoop);
        }
    }

    public AgentWakeRegistry(ObjectProvider<DataSource> dataSourceProvider) {
        this(dataSourceProvider, null);
    }

    public boolean register(String machineId, WebSocketSession session) {
        if (closed.get() || machineId == null || machineId.isBlank() || session == null) return false;
        var normalized = machineId.trim();
        var connected = sessions.computeIfAbsent(normalized, ignored -> ConcurrentHashMap.newKeySet());
        synchronized (connected) {
            if (connected.contains(session)) return true;
            if (connected.size() >= MAX_SESSIONS_PER_MACHINE || !reserveSession()) {
                if (connected.isEmpty()) sessions.remove(normalized, connected);
                rejectSession(session);
                return false;
            }
            if (!connected.add(session)) {
                releaseSession();
                return false;
            }
            ensureKeepaliveStarted();
        }
        markValkeyPresence(normalized);
        return true;
    }

    public void unregister(String machineId, WebSocketSession session) {
        if (machineId == null || session == null) return;
        var normalized = machineId.trim();
        var connected = sessions.get(normalized);
        if (connected == null) return;
        if (connected.remove(session)) sessionCount.updateAndGet(value -> Math.max(0, value - 1));
        if (connected.isEmpty()) {
            sessions.remove(normalized, connected);
            waitStates.computeIfPresent(normalized, (ignored, state) ->
                    state.references.get() <= 0 ? null : state);
            clearValkeyPresenceAsync(normalized);
        }
    }

    /** Ground-truth count of open WebSocket sessions held by this Center replica. */
    public int activeSessionCount() {
        return sessionCount.get();
    }

    /** Ground-truth count of distinct machines connected via WebSocket to this Center replica. */
    public int activeMachineCount() {
        return sessions.size();
    }

    /** True when this Center replica holds at least one open WebSocket session for the machine. */
    public boolean hasLocalSession(String machineId) {
        if (machineId == null || machineId.isBlank()) return false;
        return hasSessions(machineId.trim());
    }

    /**
     * Refresh the cluster-wide Valkey WebSocket lease for a machine (called when
     * an application-level ping frame arrives from the Agent).
     */
    public void touchPresence(String machineId) {
        if (closed.get() || machineId == null || machineId.isBlank()) return;
        if (valkey == null || !valkey.isEnabled()) return;
        var normalized = machineId.trim();
        database.execute(() -> markValkeyPresence(normalized));
    }

    /**
     * Authoritative cluster-wide check used by {@code /agent/v1/poll} to detect
     * half-open zombie Agent sockets. Returns {@code true} conservatively when
     * cluster-wide state cannot be queried (e.g. Valkey circuit open or
     * multi-replica mode without Valkey) so transient outages never cause
     * reconnect storms.
     */
    public boolean hasClusterSession(String machineId) {
        if (machineId == null || machineId.isBlank()) return false;
        var normalized = machineId.trim();
        if (hasSessions(normalized)) return true;
        if (valkey != null && valkey.isEnabled()) {
            if (!valkey.isAvailable()) return true;
            var owner = valkey.getString(wsPresenceKey(normalized));
            return owner != null && !owner.isBlank();
        }
        // Without Valkey: in single-replica memory mode local state is complete;
        // in PostgreSQL multi-replica mode another pod may hold the socket.
        return dataSource != null;
    }

    /** Capture the per-machine wake sequence before a long-poll row read. */
    public long version(String machineId) {
        if (machineId == null || machineId.isBlank()) return 0L;
        var normalized = machineId.trim();
        var state = waitStates.compute(normalized, (ignored, existing) -> {
            var current = existing == null ? new WaitState() : existing;
            current.references.incrementAndGet();
            return current;
        });
        return state.sequence.get();
    }

    /** Release the short-lived reference acquired by {@link #version(String)}. */
    public void release(String machineId) {
        if (machineId == null || machineId.isBlank()) return;
        var normalized = machineId.trim();
        waitStates.computeIfPresent(normalized, (ignored, state) -> {
            if (state.references.decrementAndGet() <= 0 && !hasSessions(normalized)) {
                return null;
            }
            return state;
        });
    }

    /** Suspend an HTTP long-poll waiter until this machine receives a hint. */
    public void awaitChange(String machineId, long observed, long timeoutNanos) throws InterruptedException {
        if (machineId == null || machineId.isBlank() || timeoutNanos <= 0 || closed.get()) return;
        var state = waitStates.computeIfAbsent(machineId.trim(), ignored -> new WaitState());
        var deadline = System.nanoTime() + timeoutNanos;
        state.lock.lockInterruptibly();
        try {
            while (!closed.get() && state.sequence.get() == observed) {
                var remaining = deadline - System.nanoTime();
                if (remaining <= 0) return;
                state.changed.awaitNanos(remaining);
            }
        } finally {
            state.lock.unlock();
        }
    }

    public void signal(String machineId) {
        if (machineId == null || machineId.isBlank()) return;
        var normalized = machineId.trim();
        signalLocal(normalized);
        var hasValkey = valkey != null && valkey.isEnabled();
        if ((!hasValkey && dataSource == null) || closed.get() || !pendingDatabaseSignals.add(normalized)) return;
        database.execute(() -> {
            try {
                publish(normalized);
            } finally {
                pendingDatabaseSignals.remove(normalized);
            }
        });
    }

    /** Wake every connected Agent session across this replica and peer replicas. */
    public void signalAll() {
        signalAllLocal();
        var hasValkey = valkey != null && valkey.isEnabled();
        if ((!hasValkey && dataSource == null) || closed.get() || !pendingDatabaseSignals.add("*")) return;
        database.execute(() -> {
            try {
                publish("*");
            } finally {
                pendingDatabaseSignals.remove("*");
            }
        });
    }

    private void signalAllLocal() {
        var targets = new java.util.LinkedHashSet<String>();
        targets.addAll(sessions.keySet());
        targets.addAll(waitStates.keySet());
        for (var machineId : targets) {
            signalLocal(machineId);
        }
    }

    private void signalLocal(String machineId) {
        var normalized = machineId == null ? "" : machineId.trim();
        if (normalized.isBlank()) return;
        var state = waitStates.computeIfAbsent(normalized, ignored -> new WaitState());
        long sequence;
        state.lock.lock();
        try {
            sequence = state.sequence.incrementAndGet();
            state.changed.signalAll();
        } finally {
            state.lock.unlock();
        }
        var connected = sessions.get(normalized);
        if (connected != null && !connected.isEmpty()) {
            for (var session : Set.copyOf(connected)) {
                var hintSequence = sequence;
                sender.execute(() -> send(normalized, session, hintSequence));
            }
        }
        // A control event may arrive for a machine with no active HTTP or
        // WebSocket waiter. Do not retain a condition forever just because a
        // historical machine once emitted a wake hint.
        waitStates.computeIfPresent(normalized, (ignored, current) ->
                current.references.get() <= 0 && !hasSessions(normalized) ? null : current);
    }

    private boolean hasSessions(String machineId) {
        var connected = sessions.get(machineId);
        return connected != null && !connected.isEmpty();
    }

    private void send(String machineId, WebSocketSession session, long sequence) {
        if (!session.isOpen()) {
            unregister(machineId, session);
            return;
        }
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage("{\"type\":\"wake\",\"sequence\":" + sequence + "}"));
                }
            }
        } catch (IOException | RuntimeException exception) {
            LOG.log(Level.FINE, "could not send Agent wake hint", exception);
            unregister(machineId, session);
        }
    }

    private void ensureKeepaliveStarted() {
        if (!keepaliveStarted.compareAndSet(false, true)) return;
        keepaliveThread = Thread.ofVirtual().name("rcm-agent-ws-keepalive").start(this::keepaliveLoop);
    }

    private void keepaliveLoop() {
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(KEEPALIVE_INTERVAL_MILLIS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
            if (closed.get() || sessions.isEmpty()) continue;
            var activeMachines = new java.util.ArrayList<String>();
            for (var entry : sessions.entrySet()) {
                var machineId = entry.getKey();
                var openSet = Set.copyOf(entry.getValue());
                if (!openSet.isEmpty()) {
                    activeMachines.add(machineId);
                    for (var session : openSet) {
                        sender.execute(() -> sendPing(machineId, session));
                    }
                }
            }
            renewValkeyPresenceBatch(activeMachines);
        }
    }

    private String wsPresenceKey(String machineId) {
        return valkey.config().key("ws:" + machineId);
    }

    private void markValkeyPresence(String machineId) {
        if (valkey == null || !valkey.isEnabled() || !valkey.isAvailable()) return;
        try {
            valkey.setStringEx(wsPresenceKey(machineId), instanceId, WS_PRESENCE_TTL_SECONDS);
        } catch (RuntimeException ignored) {
            // Presence lease is best-effort; never fail WebSocket handshake.
        }
    }

    private void renewValkeyPresenceBatch(java.util.List<String> machineIds) {
        if (machineIds.isEmpty() || valkey == null || !valkey.isEnabled() || !valkey.isAvailable()) return;
        try {
            var commands = new java.util.ArrayList<java.util.List<byte[]>>(machineIds.size());
            var ttl = Integer.toString(WS_PRESENCE_TTL_SECONDS);
            for (var id : machineIds) {
                commands.add(ValkeyRespClient.cmd("SET", wsPresenceKey(id), instanceId, "EX", ttl));
            }
            valkey.executePipeline(commands);
        } catch (RuntimeException ignored) {
            // Best-effort lease renewal; next 25s tick or client ping refreshes it.
        }
    }

    private void clearValkeyPresenceAsync(String machineId) {
        if (closed.get() || valkey == null || !valkey.isEnabled()) return;
        database.execute(() -> clearValkeyPresenceIfOwned(machineId));
    }

    private void clearValkeyPresenceIfOwned(String machineId) {
        if (valkey == null || !valkey.isEnabled() || !valkey.isAvailable()) return;
        try {
            var key = wsPresenceKey(machineId);
            var owner = valkey.getString(key);
            if (instanceId.equals(owner)) {
                valkey.del(key);
            }
        } catch (RuntimeException ignored) {
            // Best-effort cleanup; 90s TTL expires naturally.
        }
    }

    private void sendPing(String machineId, WebSocketSession session) {
        if (!session.isOpen()) {
            unregister(machineId, session);
            return;
        }
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new PingMessage());
                }
            }
        } catch (IOException | RuntimeException exception) {
            LOG.log(Level.FINE, "Agent WebSocket keepalive ping failed; closing stale session", exception);
            unregister(machineId, session);
            rejectSession(session);
        }
    }

    private void publish(String machineId) {
        var payload = instanceId + "|" + machineId;
        if (valkey != null && valkey.isEnabled()
                && valkey.publish(valkey.config().key("pub:agent_wake"), payload)) {
            return;
        }
        if (dataSource == null) return;
        // pg_notify is deliberately best-effort. A transient database outage
        // must not make task creation fail; the Agent's HTTPS poll remains the
        // correctness path and will observe the queued row.
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, CHANNEL);
            statement.setString(2, payload);
            statement.execute();
        } catch (SQLException | RuntimeException exception) {
            LOG.log(Level.FINE, "could not publish cross-replica Agent wake hint", exception);
        }
    }

    private void listenLoop() {
        var delayMillis = 1000L;
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            try (var connection = dataSource.getConnection()) {
                var postgres = connection.unwrap(PGConnection.class);
                try (var statement = connection.createStatement()) {
                    statement.execute("LISTEN " + CHANNEL);
                }
                listenerConnection.set(connection);
                delayMillis = 1000L;
                while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                    // Wait in the driver on the PostgreSQL socket. A
                    // notification returns immediately; the bounded timeout
                    // is only a liveness check for a dead socket and is not a
                    // fleet/task polling interval.
                    var notifications = postgres.getNotifications(NOTIFICATION_WAIT_MILLIS);
                    if (notifications == null) continue;
                    for (var notification : notifications) {
                        dispatchNotification(notification.getParameter());
                    }
                }
            } catch (SQLException | RuntimeException exception) {
                if (!closed.get()) {
                    LOG.log(Level.FINE, "PostgreSQL Agent wake listener unavailable; reconnecting with backoff", exception);
                }
                delayMillis = Math.min(30_000L, delayMillis * 2L);
                sleep(delayMillis);
            } finally {
                listenerConnection.set(null);
            }
        }
    }

    private void dispatchNotification(String payload) {
        if (payload == null || payload.isBlank()) return;
        var separator = payload.indexOf('|');
        if (separator <= 0 || separator == payload.length() - 1) return;
        if (instanceId.equals(payload.substring(0, separator))) return;
        var machineId = payload.substring(separator + 1).trim();
        if ("*".equals(machineId)) {
            signalAllLocal();
        } else if (!machineId.isBlank() && machineId.length() <= 256) {
            signalLocal(machineId);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        var keepalive = keepaliveThread;
        if (keepalive != null) keepalive.interrupt();
        for (var machineId : Set.copyOf(sessions.keySet())) {
            clearValkeyPresenceIfOwned(machineId);
        }
        waitStates.values().forEach(state -> {
            state.lock.lock();
            try {
                state.changed.signalAll();
            } finally {
                state.lock.unlock();
            }
        });
        var connection = listenerConnection.getAndSet(null);
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // The DataSource owns the connection after the listener exits.
            }
        }
        database.shutdownNow();
        sender.shutdownNow();
        sessions.clear();
        sessionCount.set(0);
        waitStates.clear();
    }

    private static void rejectSession(WebSocketSession session) {
        try {
            if (session.isOpen()) session.close(CloseStatus.POLICY_VIOLATION);
        } catch (IOException | RuntimeException ignored) {
            // The peer may already have disconnected; the bounded admission
            // decision is still complete and no retry is needed.
        }
    }

    private boolean reserveSession() {
        while (true) {
            var current = sessionCount.get();
            if (current >= MAX_TOTAL_SESSIONS) return false;
            if (sessionCount.compareAndSet(current, current + 1)) return true;
        }
    }

    private void releaseSession() {
        sessionCount.updateAndGet(value -> Math.max(0, value - 1));
    }

    private static final class WaitState {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final AtomicLong sequence = new AtomicLong();
        private final AtomicLong references = new AtomicLong();
    }
}
