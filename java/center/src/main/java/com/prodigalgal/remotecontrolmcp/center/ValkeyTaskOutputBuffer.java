package com.prodigalgal.remotecontrolmcp.center;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Tier 2 in-memory streaming buffer for active task terminal output.
 *
 * <p>Eliminates PostgreSQL quadratic {@code bytea || chunk} TOAST rewrite
 * amplification by appending live chunks in Valkey memory ({@code APPEND}) and
 * serving live Console/MCP readers via {@code GETRANGE}, then flushing the
 * consolidated byte stream to {@code rcm_task_output} in a single write when
 * the task reaches a terminal state (with periodic checkpoints for no-timeout
 * durable tasks).</p>
 */
@Service
public final class ValkeyTaskOutputBuffer {
    static final int BUFFER_TTL_SECONDS = 24 * 3600;
    static final long DURABLE_CHECKPOINT_BYTES = 1024L * 1024L;
    static final long DURABLE_CHECKPOINT_SECONDS = 60L;

    private final ValkeyRespClient valkey;
    private final Map<String, CheckpointMarker> durableCheckpoints = new ConcurrentHashMap<>();
    private final AtomicLong chunksBuffered = new AtomicLong();
    private final AtomicLong bytesBuffered = new AtomicLong();
    private final AtomicLong terminalFlushes = new AtomicLong();

    @Autowired
    public ValkeyTaskOutputBuffer(ObjectProvider<ValkeyRespClient> valkeyProvider) {
        this(valkeyProvider == null ? null : valkeyProvider.getIfAvailable());
    }

    public ValkeyTaskOutputBuffer(ValkeyRespClient valkey) {
        this.valkey = valkey;
    }

    public boolean isEnabled() {
        return valkey != null && valkey.isEnabled();
    }

    public boolean isAvailable() {
        return valkey != null && valkey.isAvailable();
    }

    public long chunksBuffered() {
        return chunksBuffered.get();
    }

    public long bytesBuffered() {
        return bytesBuffered.get();
    }

    public long terminalFlushes() {
        return terminalFlushes.get();
    }

    private String key(String taskId) {
        return valkey.config().key("out:" + taskId.trim());
    }

    public Long length(String taskId) {
        if (!isAvailable() || taskId == null || taskId.isBlank()) return null;
        return valkey.strlen(key(taskId));
    }

    public boolean putFull(String taskId, byte[] fullBytes) {
        if (!isAvailable() || taskId == null || taskId.isBlank() || fullBytes == null) return false;
        return valkey.setEx(key(taskId), fullBytes, BUFFER_TTL_SECONDS);
    }

    public Long append(String taskId, byte[] chunk) {
        if (!isAvailable() || taskId == null || taskId.isBlank() || chunk == null) return null;
        var nextLen = valkey.appendWithExpire(key(taskId), chunk, BUFFER_TTL_SECONDS);
        if (nextLen != null) {
            chunksBuffered.incrementAndGet();
            bytesBuffered.addAndGet(chunk.length);
        }
        return nextLen;
    }

    public ValkeyRespClient.RangeSlice readRange(String taskId, long startInclusive, int limit) {
        if (!isAvailable() || taskId == null || taskId.isBlank() || startInclusive < 0 || limit <= 0) {
            return null;
        }
        return valkey.getRangeWithLength(key(taskId), startInclusive, limit);
    }

    public byte[] readFull(String taskId) {
        if (!isAvailable() || taskId == null || taskId.isBlank()) return null;
        return valkey.getBytes(key(taskId));
    }

    public void evict(String taskId) {
        if (taskId == null || taskId.isBlank()) return;
        durableCheckpoints.remove(taskId.trim());
        if (!isAvailable()) return;
        valkey.del(key(taskId));
    }

    public void recordTerminalFlush(String taskId) {
        terminalFlushes.incrementAndGet();
        if (taskId != null) durableCheckpoints.remove(taskId.trim());
    }

    public boolean shouldCheckpointDurable(String taskId, long currentBytes) {
        if (taskId == null || taskId.isBlank() || currentBytes <= 0) return false;
        var id = taskId.trim();
        var nowSec = Instant.now().getEpochSecond();
        var prev = durableCheckpoints.get(id);
        if (prev == null) {
            if (currentBytes >= DURABLE_CHECKPOINT_BYTES) {
                durableCheckpoints.put(id, new CheckpointMarker(currentBytes, nowSec));
                return true;
            }
            durableCheckpoints.put(id, new CheckpointMarker(0L, nowSec));
            return false;
        }
        if ((currentBytes - prev.bytes()) >= DURABLE_CHECKPOINT_BYTES
                || (nowSec - prev.epochSeconds()) >= DURABLE_CHECKPOINT_SECONDS) {
            durableCheckpoints.put(id, new CheckpointMarker(currentBytes, nowSec));
            return true;
        }
        return false;
    }

    private record CheckpointMarker(long bytes, long epochSeconds) {
    }
}
