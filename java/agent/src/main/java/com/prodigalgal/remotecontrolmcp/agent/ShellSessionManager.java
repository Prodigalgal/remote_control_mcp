package com.prodigalgal.remotecontrolmcp.agent;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Zero-resident-process stateful shell session manager.
 *
 * <p>Rather than keeping idle {@code bash} or {@code pwsh} processes resident in
 * memory, each session persists a compact (&lt; 4 KiB) capsule of {@code cwd} and
 * exported environment deltas. Idle sessions expire lazily on access after 30
 * minutes with zero background threads and zero idle CPU/process footprint.</p>
 */
final class ShellSessionManager {
    static final String ENV_SESSION_KEY = "__RCM_SHELL_SESSION";
    static final String ENV_SESSION_CLOSE = "__RCM_SHELL_SESSION_CLOSE";

    private static final String INTERNAL_PREFIX = "__RCM_";
    private static final Duration SESSION_TTL = Duration.ofMinutes(30);
    private static final int MAX_SESSIONS = 16;
    private static final int MAX_ENV_ENTRIES = 48;
    private static final int MAX_ENV_VALUE_CHARS = 4096;
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("win");

    private static final Map<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final Map<String, Capsule> MEMORY = new ConcurrentHashMap<>();
    private static final Set<String> VOLATILE_SHELL_KEYS = Set.of(
            "PWD", "OLDPWD", "SHLVL", "_", "PROMPT", "ERRORLEVEL", "__RCM_EC");

    private ShellSessionManager() {
    }

    static String sessionKey(Map<String, String> env) {
        if (env == null) return null;
        var raw = env.get(ENV_SESSION_KEY);
        if (raw == null || raw.isBlank()) return null;
        var trimmed = raw.trim();
        if (trimmed.length() > 192 || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("invalid shell_session identifier");
        }
        return trimmed;
    }

    static boolean isCloseRequested(Map<String, String> env) {
        return env != null && "true".equalsIgnoreCase(env.get(ENV_SESSION_CLOSE));
    }

    static boolean isInternalKey(String key) {
        return key != null && key.startsWith(INTERNAL_PREFIX);
    }

    /** Return count of non-expired in-memory shell session capsules without disk I/O. */
    static int activeCount() {
        var now = Instant.now();
        int count = 0;
        for (var entry : MEMORY.values()) {
            if (entry != null && !isExpired(entry, now)) {
                count++;
            }
        }
        return count;
    }

    static Prepared prepare(Path stateDir, String sessionKey, boolean closeAfter,
                            String rawCommand, Path fallbackCwd,
                            Map<String, String> baselineEnv,
                            Map<String, String> taskEnv) throws IOException {
        var normalizedStateDir = stateDir.toAbsolutePath().normalize().resolve("shell-sessions");
        Files.createDirectories(normalizedStateDir);
        restrictOwner(normalizedStateDir);

        var now = Instant.now();
        evictExpired(normalizedStateDir, now);

        var lock = LOCKS.computeIfAbsent(sessionKey, ignored -> new ReentrantLock());
        lock.lock();
        Path scriptFile = null;
        Path cwdCapture = null;
        Path envCapture = null;
        boolean handedOff = false;
        try {
            var existing = loadCapsule(normalizedStateDir, sessionKey, now);
            Path effectiveCwd = fallbackCwd;
            if (existing != null && existing.cwd() != null && !existing.cwd().isBlank()) {
                try {
                    var savedPath = Path.of(existing.cwd()).toAbsolutePath().normalize();
                    if (Files.isDirectory(savedPath, LinkOption.NOFOLLOW_LINKS)) {
                        effectiveCwd = savedPath;
                    }
                } catch (RuntimeException ignored) {
                }
            }

            var mergedEnv = new LinkedHashMap<String, String>();
            if (existing != null && existing.envDelta() != null) {
                existing.envDelta().forEach((k, v) -> {
                    if (isValidEnvKey(k) && v != null) mergedEnv.put(k, v);
                });
            }
            if (taskEnv != null) {
                taskEnv.forEach((k, v) -> {
                    if (isValidEnvKey(k) && v != null) mergedEnv.put(k, v);
                });
            }

            var effectiveBaseline = new LinkedHashMap<String, String>(baselineEnv);
            effectiveBaseline.keySet().removeIf(k -> isInternalKey(k) || CommandRunner.isSensitive(k));

            scriptFile = Files.createTempFile(normalizedStateDir, ".cmd-", IS_WINDOWS ? ".cmd" : ".sh");
            cwdCapture = Files.createTempFile(normalizedStateDir, ".cwd-", ".tmp");
            envCapture = Files.createTempFile(normalizedStateDir, ".env-", ".tmp");
            restrictOwner(scriptFile);
            restrictOwner(cwdCapture);
            restrictOwner(envCapture);

            List<String> argv;
            if (IS_WINDOWS) {
                var body = "@echo off\r\n" + (rawCommand == null ? "" : rawCommand) + "\r\n";
                Files.writeString(scriptFile, body, StandardCharsets.UTF_8);
                var wrapper = "@call \"%__RCM_USER_SCRIPT%\" & set \"__RCM_EC=%ERRORLEVEL%\" & cd > \"%__RCM_CAP_CWD%\" 2>nul & set > \"%__RCM_CAP_ENV%\" 2>nul & exit /b %__RCM_EC%";
                argv = List.of("cmd.exe", "/d", "/s", "/c", wrapper);
            } else {
                Files.writeString(scriptFile, (rawCommand == null ? "" : rawCommand) + "\n", StandardCharsets.UTF_8);
                var wrapper = "__rcm_dump() { __rcm_ec=$?; pwd > \"$__RCM_CAP_CWD\" 2>/dev/null || true; "
                        + "(env -0 2>/dev/null || env) > \"$__RCM_CAP_ENV\" 2>/dev/null || true; exit $__rcm_ec; }; "
                        + "trap __rcm_dump EXIT; . \"$__RCM_USER_SCRIPT\"";
                argv = List.of("/bin/sh", "-lc", wrapper);
            }

            var processEnv = new LinkedHashMap<String, String>(mergedEnv);
            processEnv.put("__RCM_USER_SCRIPT", scriptFile.toString());
            processEnv.put("__RCM_CAP_CWD", cwdCapture.toString());
            processEnv.put("__RCM_CAP_ENV", envCapture.toString());

            handedOff = true;
            return new Prepared(normalizedStateDir, sessionKey, closeAfter, lock, effectiveCwd,
                    argv, processEnv, effectiveBaseline, existing, scriptFile, cwdCapture, envCapture);
        } finally {
            if (!handedOff) {
                deleteQuietly(scriptFile);
                deleteQuietly(cwdCapture);
                deleteQuietly(envCapture);
                lock.unlock();
            }
        }
    }

    static void closeExplicitly(Path stateDir, String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return;
        var dir = stateDir.toAbsolutePath().normalize().resolve("shell-sessions");
        var lock = LOCKS.computeIfAbsent(sessionKey, ignored -> new ReentrantLock());
        lock.lock();
        try {
            MEMORY.remove(sessionKey);
            deleteQuietly(capsulePath(dir, sessionKey));
        } finally {
            lock.unlock();
        }
    }

    static final class Prepared implements AutoCloseable {
        private final Path sessionsDir;
        private final String sessionKey;
        private final boolean closeAfter;
        private final ReentrantLock lock;
        private final Path cwd;
        private final List<String> command;
        private final Map<String, String> envOverlay;
        private final Map<String, String> baselineEnv;
        private final Capsule previous;
        private final Path scriptFile;
        private final Path cwdCapture;
        private final Path envCapture;
        private boolean finished;

        private Prepared(Path sessionsDir, String sessionKey, boolean closeAfter, ReentrantLock lock,
                         Path cwd, List<String> command, Map<String, String> envOverlay,
                         Map<String, String> baselineEnv, Capsule previous,
                         Path scriptFile, Path cwdCapture, Path envCapture) {
            this.sessionsDir = sessionsDir;
            this.sessionKey = sessionKey;
            this.closeAfter = closeAfter;
            this.lock = lock;
            this.cwd = cwd;
            this.command = command;
            this.envOverlay = envOverlay;
            this.baselineEnv = baselineEnv;
            this.previous = previous;
            this.scriptFile = scriptFile;
            this.cwdCapture = cwdCapture;
            this.envCapture = envCapture;
        }

        Path cwd() { return cwd; }
        List<String> command() { return command; }
        Map<String, String> envOverlay() { return envOverlay; }

        void commitAfterRun() {
            if (closeAfter) {
                MEMORY.remove(sessionKey);
                deleteQuietly(capsulePath(sessionsDir, sessionKey));
                return;
            }
            var nextCwd = readCapturedCwd(cwdCapture, cwd);
            var nextDelta = readCapturedEnvDelta(envCapture, baselineEnv,
                    previous == null ? Map.of() : previous.envDelta());
            var capsule = new Capsule(nextCwd.toString(), nextDelta, Instant.now());
            enforceCapacity(sessionsDir, sessionKey);
            MEMORY.put(sessionKey, capsule);
            saveCapsule(sessionsDir, sessionKey, capsule);
        }

        @Override
        public void close() {
            if (finished) return;
            finished = true;
            try {
                deleteQuietly(scriptFile);
                deleteQuietly(cwdCapture);
                deleteQuietly(envCapture);
            } finally {
                lock.unlock();
            }
        }
    }

    private static Path readCapturedCwd(Path file, Path fallback) {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 8192) {
                var text = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    var candidate = Path.of(text).toAbsolutePath().normalize();
                    if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                        return candidate;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private static Map<String, String> readCapturedEnvDelta(Path file, Map<String, String> baseline,
                                                            Map<String, String> fallback) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return fallback;
            long size = Files.size(file);
            if (size <= 0 || size > 256 * 1024) return fallback;
            var raw = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String[] entries = raw.indexOf('\0') >= 0 ? raw.split("\0") : raw.split("\r?\n");
            var delta = new LinkedHashMap<String, String>();
            for (var entry : entries) {
                int eq = entry.indexOf('=');
                if (eq <= 0) continue;
                var key = entry.substring(0, eq).trim();
                var val = entry.substring(eq + 1);
                if (!isValidEnvKey(key) || isVolatileShellKey(key)) continue;
                var baseVal = lookupBaseline(baseline, key);
                if (Objects.equals(baseVal, val)) continue;
                if (val.length() > MAX_ENV_VALUE_CHARS) {
                    val = val.substring(0, MAX_ENV_VALUE_CHARS);
                }
                delta.put(key, val);
                if (delta.size() >= MAX_ENV_ENTRIES) break;
            }
            return Map.copyOf(delta);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static String lookupBaseline(Map<String, String> baseline, String key) {
        if (!IS_WINDOWS) return baseline.get(key);
        var exact = baseline.get(key);
        if (exact != null) return exact;
        for (var e : baseline.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static boolean isValidEnvKey(String key) {
        return key != null && !key.isBlank() && key.length() <= 128
                && !isInternalKey(key) && !CommandRunner.isSensitive(key)
                && key.indexOf('\0') < 0 && key.indexOf('=') < 0;
    }

    private static boolean isVolatileShellKey(String key) {
        return VOLATILE_SHELL_KEYS.contains(key.toUpperCase(Locale.ROOT));
    }

    private static Capsule loadCapsule(Path dir, String sessionKey, Instant now) {
        var mem = MEMORY.get(sessionKey);
        if (mem != null) {
            if (isExpired(mem, now)) {
                MEMORY.remove(sessionKey);
                deleteQuietly(capsulePath(dir, sessionKey));
                return null;
            }
            return mem;
        }
        var path = capsulePath(dir, sessionKey);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            if (Files.size(path) > 64 * 1024) {
                deleteQuietly(path);
                return null;
            }
            var loaded = JsonCodec.read(Files.readAllBytes(path), Capsule.class);
            if (loaded == null || isExpired(loaded, now)) {
                deleteQuietly(path);
                return null;
            }
            MEMORY.put(sessionKey, loaded);
            return loaded;
        } catch (Exception ignored) {
            deleteQuietly(path);
            return null;
        }
    }

    private static void saveCapsule(Path dir, String sessionKey, Capsule capsule) {
        var target = capsulePath(dir, sessionKey);
        Path temp = null;
        try {
            temp = Files.createTempFile(dir, ".sess-", ".tmp");
            Files.write(temp, JsonCodec.write(capsule));
            restrictOwner(temp);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            restrictOwner(target);
        } catch (Exception ignored) {
            deleteQuietly(temp);
        }
    }

    private static void evictExpired(Path dir, Instant now) {
        MEMORY.entrySet().removeIf(entry -> {
            if (!isExpired(entry.getValue(), now)) return false;
            deleteQuietly(capsulePath(dir, entry.getKey()));
            return true;
        });
    }

    private static void enforceCapacity(Path dir, String keepKey) {
        if (MEMORY.size() < MAX_SESSIONS || MEMORY.containsKey(keepKey)) return;
        MEMORY.entrySet().stream()
                .min(Comparator.comparing(e -> e.getValue().updatedAt() == null ? Instant.EPOCH : e.getValue().updatedAt()))
                .map(Map.Entry::getKey)
                .ifPresent(oldest -> {
                    MEMORY.remove(oldest);
                    deleteQuietly(capsulePath(dir, oldest));
                });
    }

    private static boolean isExpired(Capsule capsule, Instant now) {
        return capsule.updatedAt() == null || capsule.updatedAt().plus(SESSION_TTL).isBefore(now);
    }

    private static Path capsulePath(Path dir, String sessionKey) {
        try {
            var digest = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(sessionKey.getBytes(StandardCharsets.UTF_8)));
            return dir.resolve(digest + ".json");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void restrictOwner(Path path) {
        try {
            var perms = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    ? EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                    : EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try { Files.deleteIfExists(path); } catch (IOException ignored) { }
        }
    }

    public record Capsule(
            String cwd,
            @JsonProperty("env_delta") Map<String, String> envDelta,
            @JsonProperty("updated_at") Instant updatedAt) {
        public Capsule {
            envDelta = envDelta == null ? Map.of() : Map.copyOf(envDelta);
        }
    }
}
