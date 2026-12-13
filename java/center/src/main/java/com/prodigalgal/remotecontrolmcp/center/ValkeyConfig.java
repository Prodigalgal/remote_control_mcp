package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.RuntimeEnvironment;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Immutable configuration for the optional pure-memory Valkey hot-state tier.
 *
 * <p>When {@code RCM_CENTER_VALKEY_HOST} is unset (for example in local dev or
 * isolated unit tests), Valkey stays cleanly disabled and Center operates on
 * its in-memory or PostgreSQL store with zero extra dependencies.</p>
 */
@Component
public final class ValkeyConfig {
    private final boolean enabled;
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final int maxPoolSize;
    private final long circuitBreakerMs;
    private final String keyPrefix;

    @Autowired
    public ValkeyConfig() {
        this(RuntimeEnvironment.snapshot());
    }

    public ValkeyConfig(Map<String, String> env) {
        var rawHost = setting(env, "RCM_CENTER_VALKEY_HOST", "").trim();
        var rawEnabled = setting(env, "RCM_CENTER_VALKEY_ENABLED", "").trim();
        boolean active = !rawHost.isEmpty() && (rawEnabled.isEmpty() || Boolean.parseBoolean(rawEnabled));
        this.enabled = active;
        this.host = rawHost;
        this.port = boundedInt(env, "RCM_CENTER_VALKEY_PORT", 6379, 1, 65535);
        this.username = setting(env, "RCM_CENTER_VALKEY_USERNAME", "").trim();
        this.password = setting(env, "RCM_CENTER_VALKEY_PASSWORD", "");
        this.connectTimeoutMs = boundedInt(env, "RCM_CENTER_VALKEY_CONNECT_TIMEOUT_MS", 1500, 100, 15000);
        this.readTimeoutMs = boundedInt(env, "RCM_CENTER_VALKEY_READ_TIMEOUT_MS", 2000, 100, 30000);
        this.maxPoolSize = boundedInt(env, "RCM_CENTER_VALKEY_MAX_POOL_SIZE", 16, 2, 128);
        this.circuitBreakerMs = boundedInt(env, "RCM_CENTER_VALKEY_CIRCUIT_BREAKER_MS", 5000, 200, 60000);
        var prefix = setting(env, "RCM_CENTER_VALKEY_KEY_PREFIX", "rcm:").trim();
        this.keyPrefix = prefix.isEmpty() ? "rcm:" : prefix;
    }

    public ValkeyConfig(boolean enabled, String host, int port, String username, String password,
                        int connectTimeoutMs, int readTimeoutMs, int maxPoolSize,
                        long circuitBreakerMs, String keyPrefix) {
        this.enabled = enabled && host != null && !host.isBlank();
        this.host = host == null ? "" : host.trim();
        this.port = port;
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.maxPoolSize = Math.max(1, maxPoolSize);
        this.circuitBreakerMs = Math.max(100L, circuitBreakerMs);
        this.keyPrefix = keyPrefix == null || keyPrefix.isBlank() ? "rcm:" : keyPrefix;
    }

    public static ValkeyConfig disabled() {
        return new ValkeyConfig(false, "", 6379, "", "", 1500, 2000, 4, 5000L, "rcm:");
    }

    public boolean enabled() {
        return enabled;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String username() {
        return username;
    }

    public String password() {
        return password;
    }

    public int connectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int readTimeoutMs() {
        return readTimeoutMs;
    }

    public int maxPoolSize() {
        return maxPoolSize;
    }

    public long circuitBreakerMs() {
        return circuitBreakerMs;
    }

    public String keyPrefix() {
        return keyPrefix;
    }

    public String key(String suffix) {
        return keyPrefix + suffix;
    }

    private static String setting(Map<String, String> env, String key, String fallback) {
        var sys = System.getProperty(key);
        if (sys != null && !sys.isBlank()) return sys;
        if (env != null) {
            var val = env.get(key);
            if (val != null) return val;
        }
        return fallback;
    }

    private static int boundedInt(Map<String, String> env, String key, int fallback, int min, int max) {
        var raw = setting(env, key, "").trim();
        if (raw.isEmpty()) return fallback;
        try {
            var parsed = Integer.parseInt(raw);
            if (parsed < min || parsed > max) {
                throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException(key + " must be an integer", exception);
        }
    }
}
