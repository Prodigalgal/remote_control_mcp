package com.prodigalgal.remotecontrolmcp.center;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Shared-nothing PostgreSQL chunked artifact store ({@code pg-v1/...}).
 *
 * <p>Payloads are streamed in bounded 1 MiB slices into {@code rcm_artifact_chunk}
 * so multiple Center replicas can run behind a standard load balancer with
 * {@code RollingUpdate} zero-downtime deployments and no ReadWriteOnce PVC lock.</p>
 */
public final class PostgresArtifactStore implements ArtifactStore {
    static final String PREFIX = "pg-v1/";
    static final int CHUNK_BYTES = 1024 * 1024;
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final long MAX_STREAM_BYTES = ArtifactStore.MAX_STREAM_BYTES;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public PostgresArtifactStore(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc is required");
        this.transactions = transactions;
    }

    @Override
    public String put(String taskId, String sha256, byte[] data) {
        ArtifactStore.validateInput(taskId, sha256, data);
        if (data.length > MAX_BYTES) {
            throw new IllegalArgumentException("artifact exceeds 64 MiB store limit");
        }
        return put(taskId, sha256, new ByteArrayInputStream(data), data.length);
    }

    @Override
    public String put(String taskId, String sha256, InputStream input, long expectedBytes) {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("artifact task/transfer id is required");
        }
        if (sha256 == null || !sha256.matches("(?i)[0-9a-f]{64}")) {
            throw new IllegalArgumentException("artifact sha256 must be a 64-character hex digest");
        }
        if (input == null || expectedBytes < 0 || expectedBytes > MAX_STREAM_BYTES) {
            throw new IllegalArgumentException("artifact stream size is outside the allowed range");
        }
        var normalizedDigest = sha256.trim().toLowerCase();
        var objectKey = PREFIX + digest(taskId) + "/" + normalizedDigest + ".blob";

        if (existsVerified(objectKey, normalizedDigest, expectedBytes)) {
            drainAndVerify(input, normalizedDigest, expectedBytes);
            return objectKey;
        }

        try {
            runInTransaction(() -> writeStreamedInTransaction(objectKey, taskId.trim(), normalizedDigest, input, expectedBytes));
            return objectKey;
        } catch (DuplicateKeyException race) {
            if (existsVerified(objectKey, normalizedDigest, expectedBytes)) {
                return objectKey;
            }
            throw new ArtifactStore.StorageException("concurrent artifact write conflict", race);
        } catch (DataAccessException exception) {
            throw new ArtifactStore.StorageException("cannot persist artifact chunks in PostgreSQL", exception);
        }
    }

    private void writeStreamedInTransaction(String objectKey, String taskId, String normalizedDigest,
                                            InputStream input, long expectedBytes) {
        var inserted = jdbc.update("""
                INSERT INTO rcm_artifact_object(object_key, task_id, sha256, total_bytes, chunk_count)
                VALUES (?, ?, ?, ?, 0)
                ON CONFLICT (object_key) DO NOTHING
                """, objectKey, truncate(taskId, 128), normalizedDigest, expectedBytes);
        if (inserted == 0) {
            if (existsVerified(objectKey, normalizedDigest, expectedBytes)) {
                drainAndVerify(input, normalizedDigest, expectedBytes);
                return;
            }
            throw new ArtifactStore.StorageException("existing artifact object metadata mismatch for " + objectKey);
        }

        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var buffer = new byte[CHUNK_BYTES];
            long totalRead = 0L;
            int chunkIndex = 0;
            while (true) {
                int filled = readChunk(input, buffer);
                if (filled < 0) break;
                totalRead += filled;
                if (totalRead > expectedBytes || totalRead > MAX_STREAM_BYTES) {
                    throw new ArtifactStore.StorageException("artifact stream exceeds declared size");
                }
                var slice = filled == buffer.length ? buffer : Arrays.copyOf(buffer, filled);
                digest.update(slice, 0, filled);
                final int currentChunk = chunkIndex++;
                jdbc.update("""
                        INSERT INTO rcm_artifact_chunk(object_key, chunk_index, chunk_data)
                        VALUES (?, ?, ?)
                        """, ps -> {
                    ps.setString(1, objectKey);
                    ps.setInt(2, currentChunk);
                    ps.setBytes(3, slice);
                });
            }
            if (totalRead != expectedBytes) {
                throw new ArtifactStore.StorageException("artifact stream size does not match metadata");
            }
            var actualDigest = HexFormat.of().formatHex(digest.digest());
            if (!actualDigest.equalsIgnoreCase(normalizedDigest)) {
                throw new ArtifactStore.StorageException("artifact stream SHA-256 mismatch");
            }
            jdbc.update("UPDATE rcm_artifact_object SET chunk_count = ? WHERE object_key = ?", chunkIndex, objectKey);
        } catch (NoSuchAlgorithmException | IOException exception) {
            throw new ArtifactStore.StorageException("cannot read artifact stream", exception);
        }
    }

    private static int readChunk(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = input.read(buffer, offset, buffer.length - offset);
            if (read < 0) {
                return offset == 0 ? -1 : offset;
            }
            offset += read;
        }
        return offset;
    }

    private static void drainAndVerify(InputStream input, String expectedDigest, long expectedBytes) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var buffer = new byte[64 * 1024];
            long count = 0;
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                count += read;
                if (count > expectedBytes || count > MAX_STREAM_BYTES) {
                    throw new ArtifactStore.StorageException("artifact stream exceeds declared size");
                }
                digest.update(buffer, 0, read);
            }
            if (count != expectedBytes) {
                throw new ArtifactStore.StorageException("artifact stream size does not match metadata");
            }
            var actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equalsIgnoreCase(expectedDigest)) {
                throw new ArtifactStore.StorageException("artifact stream SHA-256 mismatch");
            }
        } catch (NoSuchAlgorithmException | IOException exception) {
            throw new ArtifactStore.StorageException("cannot verify duplicate artifact stream", exception);
        }
    }

    private boolean existsVerified(String objectKey, String expectedDigest, long expectedBytes) {
        var meta = loadMeta(objectKey);
        return meta != null
                && meta.totalBytes() == expectedBytes
                && meta.sha256().equalsIgnoreCase(expectedDigest);
    }

    @Override
    public byte[] read(String objectKey) {
        var normalizedKey = validateKey(objectKey);
        var meta = loadMeta(normalizedKey);
        if (meta == null) {
            throw new ArtifactStore.StorageException("artifact object is missing");
        }
        if (meta.totalBytes() < 0 || meta.totalBytes() > MAX_BYTES) {
            throw new ArtifactStore.StorageException("artifact object exceeds 64 MiB store limit");
        }
        try (var stream = open(normalizedKey)) {
            var bytes = stream.readAllBytes();
            if (bytes.length != meta.totalBytes()) {
                throw new ArtifactStore.StorageException("stored artifact byte length mismatch");
            }
            var actual = sha256Hex(bytes);
            if (!actual.equalsIgnoreCase(meta.sha256())) {
                throw new ArtifactStore.StorageException("stored artifact SHA-256 mismatch");
            }
            return bytes;
        } catch (IOException exception) {
            throw new ArtifactStore.StorageException("cannot read artifact object", exception);
        }
    }

    @Override
    public InputStream open(String objectKey) {
        var normalizedKey = validateKey(objectKey);
        var meta = loadMeta(normalizedKey);
        if (meta == null) {
            throw new ArtifactStore.StorageException("artifact object is missing");
        }
        return new ChunkedInputStream(normalizedKey, meta.totalBytes(), meta.chunkCount());
    }

    @Override
    public void delete(String objectKey) {
        var normalizedKey = validateKey(objectKey);
        try {
            jdbc.update("DELETE FROM rcm_artifact_object WHERE object_key = ?", normalizedKey);
        } catch (DataAccessException exception) {
            throw new ArtifactStore.StorageException("cannot delete artifact object", exception);
        }
    }

    @Override
    public int sweepOrphans(Set<String> referencedKeys, Instant olderThan, int limit) {
        if (olderThan == null || limit <= 0) return 0;
        var keep = referencedKeys == null ? Set.<String>of() : referencedKeys;
        var scanLimit = Math.min(Math.max(limit * 4, limit), 1000);
        var candidates = jdbc.query("""
                SELECT object_key FROM rcm_artifact_object
                 WHERE created_at < ?
                 ORDER BY created_at
                 LIMIT ?
                """, ps -> {
            ps.setTimestamp(1, Timestamp.from(olderThan));
            ps.setInt(2, scanLimit);
        }, (rs, rowNum) -> rs.getString(1));
        int deleted = 0;
        for (var key : candidates) {
            if (deleted >= limit) break;
            if (keep.contains(key)) continue;
            deleted += jdbc.update("DELETE FROM rcm_artifact_object WHERE object_key = ?", key);
        }
        return deleted;
    }

    @Override
    public String backend() {
        return "postgres";
    }

    private ObjectMeta loadMeta(String objectKey) {
        return jdbc.query("""
                SELECT sha256, total_bytes, chunk_count
                  FROM rcm_artifact_object
                 WHERE object_key = ?
                """, ps -> ps.setString(1, objectKey), rs -> {
            if (!rs.next()) return null;
            return new ObjectMeta(rs.getString("sha256").trim(), rs.getLong("total_bytes"), rs.getInt("chunk_count"));
        });
    }

    private void runInTransaction(Runnable action) {
        if (transactions == null) action.run();
        else transactions.executeWithoutResult(status -> action.run());
    }

    private static String validateKey(String objectKey) {
        var normalized = ArtifactStore.normalizeKey(objectKey);
        if (!normalized.startsWith(PREFIX) || normalized.length() > 256 || normalized.contains("..")) {
            throw new ArtifactStore.StorageException("invalid postgres artifact object key");
        }
        return normalized;
    }

    private static String truncate(String value, int maxLen) {
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static String digest(String value) {
        return sha256Hex(value.trim().getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record ObjectMeta(String sha256, long totalBytes, int chunkCount) {
    }

    private final class ChunkedInputStream extends InputStream {
        private final String objectKey;
        private final long totalBytes;
        private final int chunkCount;
        private int nextChunkIndex;
        private byte[] currentChunk = new byte[0];
        private int currentOffset;
        private long emittedBytes;
        private boolean closed;

        private ChunkedInputStream(String objectKey, long totalBytes, int chunkCount) {
            this.objectKey = objectKey;
            this.totalBytes = totalBytes;
            this.chunkCount = chunkCount;
        }

        @Override
        public int read() throws IOException {
            var single = new byte[1];
            int n = read(single, 0, 1);
            return n < 0 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] target, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, target.length);
            if (closed) throw new IOException("stream is closed");
            if (len == 0) return 0;
            if (!ensureChunk()) return -1;
            int available = currentChunk.length - currentOffset;
            int toCopy = Math.min(len, available);
            System.arraycopy(currentChunk, currentOffset, target, off, toCopy);
            currentOffset += toCopy;
            emittedBytes += toCopy;
            return toCopy;
        }

        private boolean ensureChunk() throws IOException {
            while (currentOffset >= currentChunk.length) {
                if (nextChunkIndex >= chunkCount) {
                    if (emittedBytes != totalBytes) {
                        throw new IOException("stored artifact truncated before expected byte count");
                    }
                    return false;
                }
                final int fetchIndex = nextChunkIndex++;
                byte[] fetched;
                try {
                    fetched = jdbc.query("""
                            SELECT chunk_data FROM rcm_artifact_chunk
                             WHERE object_key = ? AND chunk_index = ?
                            """, ps -> {
                        ps.setString(1, objectKey);
                        ps.setInt(2, fetchIndex);
                    }, rs -> rs.next() ? rs.getBytes(1) : null);
                } catch (DataAccessException exception) {
                    throw new IOException("cannot read artifact chunk from PostgreSQL", exception);
                }
                if (fetched == null) {
                    throw new IOException("missing artifact chunk " + fetchIndex + " for " + objectKey);
                }
                currentChunk = fetched;
                currentOffset = 0;
            }
            return true;
        }

        @Override
        public void close() {
            closed = true;
            currentChunk = new byte[0];
        }
    }
}
