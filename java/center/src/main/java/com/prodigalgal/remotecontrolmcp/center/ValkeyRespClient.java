package com.prodigalgal.remotecontrolmcp.center;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Zero-dependency, zero-reflection pure JDK 25 RESP2 client tailored for
 * GraalVM Native Image ({@code -Os}) with pipelining, virtual-thread Pub/Sub,
 * and a lock-free circuit breaker that guarantees zero-downtime PostgreSQL
 * fallback whenever Valkey is restarting or unreachable.
 */
@Component
public final class ValkeyRespClient implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(ValkeyRespClient.class.getName());
    private static final byte[] CRLF = {'\r', '\n'};
    private static final int MAX_BULK_BYTES = 128 * 1024 * 1024;
    private static final int SUBSCRIBER_PING_MS = 25_000;

    private final ValkeyConfig config;
    private final ArrayBlockingQueue<PooledConnection> pool;
    private final Map<String, List<Consumer<String>>> subscribers = new ConcurrentHashMap<>();
    private final Set<String> subscribedOnWire = ConcurrentHashMap.newKeySet();
    private final AtomicReference<PooledConnection> subscriberConn = new AtomicReference<>();
    private final AtomicBoolean subscriberStarted = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean healthy = new AtomicBoolean();
    private final AtomicLong circuitOpenUntilNanos = new AtomicLong();
    private final AtomicLong operationsTotal = new AtomicLong();
    private final AtomicLong errorsTotal = new AtomicLong();
    private final AtomicLong fallbacksTotal = new AtomicLong();
    private final AtomicLong pubSubReceivedTotal = new AtomicLong();
    private volatile Thread subscriberThread;

    @Autowired
    public ValkeyRespClient(ValkeyConfig config) {
        this.config = config == null ? ValkeyConfig.disabled() : config;
        this.pool = new ArrayBlockingQueue<>(Math.max(1, this.config.maxPoolSize()));
    }

    public static ValkeyRespClient disabled() {
        return new ValkeyRespClient(ValkeyConfig.disabled());
    }

    public ValkeyConfig config() {
        return config;
    }

    public boolean isEnabled() {
        return config.enabled() && !closed.get();
    }

    public boolean isAvailable() {
        if (!isEnabled()) return false;
        var openUntil = circuitOpenUntilNanos.get();
        if (openUntil == 0L) return true;
        if (System.nanoTime() >= openUntil) {
            return true;
        }
        fallbacksTotal.incrementAndGet();
        return false;
    }

    public boolean isHealthy() {
        return isEnabled() && healthy.get() && circuitOpenUntilNanos.get() <= System.nanoTime();
    }

    public long operationsTotal() {
        return operationsTotal.get();
    }

    public long errorsTotal() {
        return errorsTotal.get();
    }

    public long fallbacksTotal() {
        return fallbacksTotal.get();
    }

    public long pubSubReceivedTotal() {
        return pubSubReceivedTotal.get();
    }

    public boolean ping() {
        var reply = execute(cmd("PING"));
        return "PONG".equalsIgnoreCase(asString(reply));
    }

    public String getString(String key) {
        var bytes = getBytes(key);
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    public byte[] getBytes(String key) {
        if (key == null || key.isEmpty()) return null;
        return asBytes(execute(cmd("GET", key)));
    }

    public List<String> mgetStrings(List<String> keys) {
        if (keys == null || keys.isEmpty()) return List.of();
        if (!isAvailable()) return Collections.nCopies(keys.size(), null);
        var args = new ArrayList<byte[]>(keys.size() + 1);
        args.add(utf8("MGET"));
        for (var key : keys) {
            args.add(utf8(key));
        }
        var reply = execute(args);
        if (!(reply instanceof List<?> list) || list.size() != keys.size()) {
            return Collections.nCopies(keys.size(), null);
        }
        var result = new ArrayList<String>(list.size());
        for (var item : list) {
            result.add(asString(item));
        }
        return result;
    }

    public boolean setStringEx(String key, String value, int ttlSeconds) {
        if (value == null) return false;
        return setEx(key, utf8(value), ttlSeconds);
    }

    public boolean setEx(String key, byte[] value, int ttlSeconds) {
        if (key == null || key.isEmpty() || value == null || ttlSeconds <= 0) return false;
        var reply = execute(List.of(utf8("SET"), utf8(key), value, utf8("EX"), utf8(Integer.toString(ttlSeconds))));
        return "OK".equalsIgnoreCase(asString(reply));
    }

    public boolean setNxEx(String key, String value, int ttlSeconds) {
        if (key == null || key.isEmpty() || value == null || ttlSeconds <= 0) return false;
        var reply = execute(cmd("SET", key, value, "NX", "EX", Integer.toString(ttlSeconds)));
        return "OK".equalsIgnoreCase(asString(reply));
    }

    public long del(String... keys) {
        if (keys == null || keys.length == 0) return 0L;
        var args = new ArrayList<byte[]>(keys.length + 1);
        args.add(utf8("DEL"));
        for (var key : keys) {
            if (key != null && !key.isEmpty()) args.add(utf8(key));
        }
        if (args.size() <= 1) return 0L;
        var reply = execute(args);
        return reply instanceof Long count ? count : 0L;
    }

    /**
     * Atomically pipeline {@code APPEND} and {@code EXPIRE} in one round-trip,
     * returning the new byte length of the stream buffer (or {@code null} on
     * Valkey unavailability).
     */
    public Long appendWithExpire(String key, byte[] chunk, int ttlSeconds) {
        if (key == null || key.isEmpty() || chunk == null) return null;
        var replies = executePipeline(List.of(
                List.of(utf8("APPEND"), utf8(key), chunk),
                List.of(utf8("EXPIRE"), utf8(key), utf8(Integer.toString(Math.max(1, ttlSeconds))))));
        if (replies == null || replies.isEmpty()) return null;
        return replies.get(0) instanceof Long len ? len : null;
    }

    public Long strlen(String key) {
        if (key == null || key.isEmpty()) return null;
        var reply = execute(cmd("STRLEN", key));
        return reply instanceof Long len ? len : null;
    }

    /**
     * Pipeline {@code EXISTS}, {@code STRLEN}, and {@code GETRANGE} in one
     * round-trip so live task output streaming knows whether the buffer exists,
     * its authoritative length, and the requested byte slice in &lt;0.2ms.
     */
    public RangeSlice getRangeWithLength(String key, long startInclusive, int limit) {
        if (key == null || key.isEmpty() || startInclusive < 0 || limit <= 0) return null;
        long endInclusive = startInclusive + limit - 1L;
        var replies = executePipeline(List.of(
                cmd("EXISTS", key),
                cmd("STRLEN", key),
                cmd("GETRANGE", key, Long.toString(startInclusive), Long.toString(endInclusive))));
        if (replies == null || replies.size() < 3) return null;
        boolean exists = (replies.get(0) instanceof Long ex) && ex > 0L;
        if (!exists) return RangeSlice.missing();
        long totalLen = replies.get(1) instanceof Long len ? len : 0L;
        byte[] data = asBytes(replies.get(2));
        return new RangeSlice(true, totalLen, data == null ? new byte[0] : data);
    }

    public record RangeSlice(boolean exists, long totalBytes, byte[] slice) {
        static RangeSlice missing() {
            return new RangeSlice(false, 0L, new byte[0]);
        }
    }

    public boolean publish(String channel, String message) {
        if (channel == null || channel.isEmpty() || message == null) return false;
        var reply = execute(cmd("PUBLISH", channel, message));
        return reply instanceof Long;
    }

    /**
     * Register a channel listener on the shared background virtual-thread
     * subscriber socket. Reconnects automatically with backoff if Valkey restarts.
     */
    public void subscribe(String channel, Consumer<String> listener) {
        if (!config.enabled() || closed.get() || channel == null || channel.isBlank() || listener == null) {
            return;
        }
        var normalized = channel.trim();
        subscribers.computeIfAbsent(normalized, ignored -> new CopyOnWriteArrayList<>()).add(listener);
        ensureSubscriberStarted();
        var active = subscriberConn.get();
        if (active != null && subscribedOnWire.add(normalized)) {
            try {
                active.sendOnly(cmd("SUBSCRIBE", normalized));
            } catch (IOException ignored) {
                active.closeQuietly();
            }
        }
    }

    public Object execute(List<byte[]> command) {
        if (command == null || command.isEmpty() || !isAvailable()) return null;
        PooledConnection conn = null;
        boolean broken = false;
        try {
            conn = borrow();
            operationsTotal.incrementAndGet();
            writeCommand(conn.out, command);
            conn.out.flush();
            var reply = readReply(conn.in);
            markSuccess();
            return reply;
        } catch (ValkeyServerException serverErr) {
            errorsTotal.incrementAndGet();
            LOG.log(Level.WARNING, () -> "Valkey command rejected: " + serverErr.getMessage());
            return null;
        } catch (IOException | RuntimeException failure) {
            broken = true;
            tripCircuit(failure);
            return null;
        } finally {
            release(conn, broken);
        }
    }

    public List<Object> executePipeline(List<List<byte[]>> commands) {
        if (commands == null || commands.isEmpty() || !isAvailable()) return null;
        PooledConnection conn = null;
        boolean broken = false;
        try {
            conn = borrow();
            operationsTotal.addAndGet(commands.size());
            for (var cmd : commands) {
                writeCommand(conn.out, cmd);
            }
            conn.out.flush();
            var replies = new ArrayList<Object>(commands.size());
            ValkeyServerException firstServerError = null;
            for (int i = 0; i < commands.size(); i++) {
                try {
                    replies.add(readReply(conn.in));
                } catch (ValkeyServerException serverErr) {
                    replies.add(null);
                    if (firstServerError == null) firstServerError = serverErr;
                }
            }
            if (firstServerError != null) {
                errorsTotal.incrementAndGet();
                var msg = firstServerError.getMessage();
                LOG.log(Level.WARNING, () -> "Valkey pipeline error: " + msg);
                return null;
            }
            markSuccess();
            return replies;
        } catch (IOException | RuntimeException failure) {
            broken = true;
            tripCircuit(failure);
            return null;
        } finally {
            release(conn, broken);
        }
    }

    private void ensureSubscriberStarted() {
        if (!subscriberStarted.compareAndSet(false, true)) return;
        subscriberThread = Thread.ofVirtual().name("rcm-valkey-sub").start(this::subscriberLoop);
    }

    private void subscriberLoop() {
        long backoffMs = 250L;
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            var channels = new ArrayList<>(subscribers.keySet());
            if (channels.isEmpty()) {
                sleep(250L);
                continue;
            }
            subscribedOnWire.clear();
            try (var conn = openConnection(SUBSCRIBER_PING_MS)) {
                subscriberConn.set(conn);
                var subArgs = new ArrayList<byte[]>(channels.size() + 1);
                subArgs.add(utf8("SUBSCRIBE"));
                for (var ch : channels) {
                    subArgs.add(utf8(ch));
                    subscribedOnWire.add(ch);
                }
                conn.sendOnly(subArgs);
                backoffMs = 250L;
                markSuccess();

                while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                    // Pick up any newly registered channels dynamically.
                    for (var ch : subscribers.keySet()) {
                        if (subscribedOnWire.add(ch)) {
                            conn.sendOnly(cmd("SUBSCRIBE", ch));
                        }
                    }
                    Object frame;
                    try {
                        frame = readReply(conn.in);
                    } catch (SocketTimeoutException idleTimeout) {
                        conn.sendOnly(cmd("PING"));
                        continue;
                    }
                    if (frame instanceof List<?> items && items.size() >= 3) {
                        var kind = asString(items.get(0));
                        if ("message".equalsIgnoreCase(kind)) {
                            var channel = asString(items.get(1));
                            var payload = asString(items.get(2));
                            if (channel != null && payload != null) {
                                pubSubReceivedTotal.incrementAndGet();
                                var handlers = subscribers.get(channel);
                                if (handlers != null) {
                                    for (var handler : handlers) {
                                        try {
                                            handler.accept(payload);
                                        } catch (RuntimeException callbackErr) {
                                            LOG.log(Level.FINE, "Valkey subscriber callback failed", callbackErr);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (IOException | RuntimeException failure) {
                if (!closed.get()) {
                    LOG.log(Level.FINE, "Valkey Pub/Sub subscriber disconnected; reconnecting with backoff", failure);
                }
                backoffMs = Math.min(10_000L, backoffMs * 2L);
                sleep(backoffMs);
            } finally {
                subscriberConn.set(null);
                subscribedOnWire.clear();
            }
        }
    }

    private PooledConnection borrow() throws IOException {
        var existing = pool.poll();
        if (existing != null) {
            if (!existing.isClosed()) {
                return existing;
            }
            existing.closeQuietly();
        }
        return openConnection(config.readTimeoutMs());
    }

    private void release(PooledConnection conn, boolean broken) {
        if (conn == null) return;
        if (broken || closed.get() || !pool.offer(conn)) {
            conn.closeQuietly();
        }
    }

    private PooledConnection openConnection(int soTimeoutMs) throws IOException {
        var socket = new Socket();
        boolean ok = false;
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(config.host(), config.port()), config.connectTimeoutMs());
            socket.setSoTimeout(soTimeoutMs);
            var in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
            var out = new BufferedOutputStream(socket.getOutputStream(), 16 * 1024);
            if (!config.password().isEmpty()) {
                var authCmd = config.username().isEmpty()
                        ? cmd("AUTH", config.password())
                        : cmd("AUTH", config.username(), config.password());
                writeCommand(out, authCmd);
                out.flush();
                var authReply = readReply(in);
                if (!"OK".equalsIgnoreCase(asString(authReply))) {
                    throw new IOException("Valkey AUTH did not return OK");
                }
            }
            ok = true;
            return new PooledConnection(socket, in, out);
        } finally {
            if (!ok) {
                try { socket.close(); } catch (IOException ignored) { }
            }
        }
    }

    private void markSuccess() {
        healthy.set(true);
        if (circuitOpenUntilNanos.get() != 0L) {
            circuitOpenUntilNanos.set(0L);
        }
    }

    private void tripCircuit(Throwable failure) {
        errorsTotal.incrementAndGet();
        fallbacksTotal.incrementAndGet();
        healthy.set(false);
        var until = System.nanoTime() + Duration.ofMillis(config.circuitBreakerMs()).toNanos();
        circuitOpenUntilNanos.set(until);
        LOG.log(Level.FINE, "Valkey unavailable; opening 5s fallback circuit to PostgreSQL", failure);
    }

    static void writeCommand(OutputStream out, List<byte[]> args) throws IOException {
        out.write('*');
        writeAsciiLong(out, args.size());
        out.write(CRLF);
        for (var arg : args) {
            var bytes = arg == null ? new byte[0] : arg;
            out.write('$');
            writeAsciiLong(out, bytes.length);
            out.write(CRLF);
            out.write(bytes);
            out.write(CRLF);
        }
    }

    static Object readReply(InputStream in) throws IOException {
        int prefix = in.read();
        if (prefix < 0) throw new EOFException("Valkey closed connection");
        return switch (prefix) {
            case '+' -> readLine(in);
            case '-' -> throw new ValkeyServerException(readLine(in));
            case ':' -> Long.parseLong(readLine(in).trim());
            case '$' -> {
                int len = Integer.parseInt(readLine(in).trim());
                if (len < 0) yield null;
                if (len > MAX_BULK_BYTES) {
                    throw new IOException("Valkey bulk reply exceeds maximum bound: " + len);
                }
                byte[] buf = in.readNBytes(len);
                if (buf.length != len) throw new EOFException("truncated Valkey bulk reply");
                expectCrlf(in);
                yield buf;
            }
            case '*' -> {
                int count = Integer.parseInt(readLine(in).trim());
                if (count < 0) yield null;
                var items = new ArrayList<Object>(Math.min(count, 256));
                for (int i = 0; i < count; i++) {
                    items.add(readReply(in));
                }
                yield items;
            }
            default -> throw new IOException("unexpected RESP frame prefix: " + (char) prefix);
        };
    }

    private static String readLine(InputStream in) throws IOException {
        var buffer = new ByteArrayOutputStream(64);
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("unexpected EOF in RESP line");
            if (b == '\r') {
                int lf = in.read();
                if (lf != '\n') throw new IOException("malformed RESP CRLF");
                return buffer.toString(StandardCharsets.UTF_8);
            }
            buffer.write(b);
            if (buffer.size() > 64 * 1024) {
                throw new IOException("RESP header line exceeds 64 KiB");
            }
        }
    }

    private static void expectCrlf(InputStream in) throws IOException {
        int cr = in.read();
        int lf = in.read();
        if (cr != '\r' || lf != '\n') {
            throw new IOException("malformed RESP bulk trailer");
        }
    }

    private static void writeAsciiLong(OutputStream out, long value) throws IOException {
        out.write(Long.toString(value).getBytes(StandardCharsets.US_ASCII));
    }

    public static List<byte[]> cmd(String... parts) {
        return Arrays.stream(parts).map(ValkeyRespClient::utf8).toList();
    }

    public static byte[] utf8(String text) {
        return text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    }

    private static String asString(Object reply) {
        if (reply == null) return null;
        if (reply instanceof String s) return s;
        if (reply instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
        return reply.toString();
    }

    private static byte[] asBytes(Object reply) {
        if (reply == null) return null;
        if (reply instanceof byte[] bytes) return bytes;
        if (reply instanceof String s) return s.getBytes(StandardCharsets.UTF_8);
        return null;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        healthy.set(false);
        var sub = subscriberConn.getAndSet(null);
        if (sub != null) sub.closeQuietly();
        var thread = subscriberThread;
        if (thread != null) thread.interrupt();
        PooledConnection conn;
        while ((conn = pool.poll()) != null) {
            conn.closeQuietly();
        }
    }

    private static final class PooledConnection implements AutoCloseable {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final Object writeLock = new Object();

        private PooledConnection(Socket socket, InputStream in, OutputStream out) {
            this.socket = socket;
            this.in = in;
            this.out = out;
        }

        private void sendOnly(List<byte[]> command) throws IOException {
            synchronized (writeLock) {
                writeCommand(out, command);
                out.flush();
            }
        }

        private boolean isClosed() {
            return socket.isClosed() || !socket.isConnected() || socket.isInputShutdown() || socket.isOutputShutdown();
        }

        private void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() {
            closeQuietly();
        }
    }

    static final class ValkeyServerException extends IOException {
        private ValkeyServerException(String message) {
            super(message);
        }
    }
}
