package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manages the Console-persisted pre-registered Gemini OAuth client alongside
 * any optional environment-configured Gemini client.
 *
 * <p>PostgreSQL is authoritative in production so operators can paste exact
 * Google callback URIs in the Console, auto-generate a fixed Client ID and
 * high-entropy Client Secret once, update callbacks later without changing
 * credentials, rotate the secret, or disable the integration without touching
 * Kubernetes Secrets or restarting the Center. Only the SHA-256 digest of the
 * Client Secret is stored in the database.</p>
 */
@Service
public final class GeminiOAuthClientService {
    static final String DEFAULT_CONFIG_KEY = "default";
    private static final int MAX_REDIRECT_URIS = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final CenterOAuthConfig config;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ValkeyAgentLiveStateStore liveState;
    private final AtomicReference<StoredClient> memoryClient = new AtomicReference<>();
    private final Object memoryLock = new Object();

    @org.springframework.beans.factory.annotation.Autowired
    public GeminiOAuthClientService(CenterOAuthConfig config,
                                    ObjectProvider<JdbcTemplate> jdbcProvider,
                                    ObjectProvider<TransactionTemplate> transactionProvider,
                                    ObjectProvider<ValkeyAgentLiveStateStore> liveStateProvider) {
        this.config = config;
        this.jdbc = jdbcProvider == null ? null : jdbcProvider.getIfAvailable();
        this.transactions = transactionProvider == null ? null : transactionProvider.getIfAvailable();
        this.liveState = liveStateProvider == null ? null : liveStateProvider.getIfAvailable();
    }

    public GeminiOAuthClientService(CenterOAuthConfig config,
                                    ObjectProvider<JdbcTemplate> jdbcProvider,
                                    ObjectProvider<TransactionTemplate> transactionProvider) {
        this(config, jdbcProvider, transactionProvider, null);
    }

    GeminiOAuthClientService(CenterOAuthConfig config) {
        this.config = config;
        this.jdbc = null;
        this.transactions = null;
        this.liveState = null;
    }

    /** True when either Console-managed or env-configured Gemini OAuth is active. */
    public boolean isConfigured() {
        return config.geminiConfigured() || loadStoredOrEmpty().isPresent();
    }

    public boolean isGeminiClient(String clientId) {
        if (clientId == null || clientId.isBlank()) return false;
        if (config.isGeminiClient(clientId)) return true;
        return loadStoredOrEmpty().map(client -> client.clientId().equals(clientId)).orElse(false);
    }

    public boolean validRedirect(String clientId, String redirectUri) {
        if (clientId == null || clientId.isBlank() || redirectUri == null || redirectUri.isBlank()) return false;
        if (config.isGeminiClient(clientId)) return config.validClientRedirect(clientId, redirectUri);
        return loadStoredOrEmpty()
                .filter(client -> client.clientId().equals(clientId))
                .map(client -> client.redirectUris().contains(redirectUri))
                .orElse(false);
    }

    public boolean isKnownRedirectUri(String redirectUri) {
        if (redirectUri == null || redirectUri.isBlank()) return false;
        if (config.geminiRedirectUris().contains(redirectUri)) return true;
        return loadStoredOrEmpty().map(client -> client.redirectUris().contains(redirectUri)).orElse(false);
    }

    public boolean authenticate(String clientId, String clientSecret) {
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isEmpty()) return false;
        if (config.isGeminiClient(clientId)) return config.authenticateClient(clientId, clientSecret);
        return loadStoredOrEmpty()
                .filter(client -> client.clientId().equals(clientId))
                .map(client -> MessageDigest.isEqual(
                        client.secretHash().getBytes(StandardCharsets.UTF_8),
                        sha256(clientSecret).getBytes(StandardCharsets.UTF_8)))
                .orElse(false);
    }

    /** Return current Gemini OAuth configuration snapshot for Console display (never includes plaintext secret). */
    public StatusView status() {
        return toStatusView(loadStoredForAdmin().orElse(null));
    }

    /**
     * Create or update the Console-managed Gemini OAuth client.
     *
     * <p>First creation generates a fixed {@code client_id} and a one-time
     * {@code client_secret}. Subsequent saves with {@code rotateSecret=false}
     * update only the redirect URI allowlist while preserving the existing
     * {@code client_id} and {@code client_secret}. Rotating the secret keeps
     * the same {@code client_id} and issues a fresh one-time secret.</p>
     */
    public ConfigureResult configure(List<String> rawRedirectUris, boolean rotateSecret) {
        if (jdbc != null && transactions != null) {
            return transactions.execute(status -> {
                var existing = loadFromDatabase(true).orElse(null);
                var redirectUris = resolveRedirectUris(rawRedirectUris, existing, rotateSecret);
                var now = Instant.now();
                if (existing == null) {
                    var clientId = generateClientId();
                    var secret = generateClientSecret();
                    var hash = sha256(secret);
                    var hint = maskSecret(secret);
                    jdbc.update("""
                            INSERT INTO rcm_oauth_gemini_client
                                (config_key, client_id, client_secret_hash, secret_hint, redirect_uris_json, created_at, updated_at)
                            VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?)
                            """, DEFAULT_CONFIG_KEY, clientId, hash, hint, json(redirectUris),
                            timestamp(now), timestamp(now));
                    var stored = new StoredClient(clientId, hash, hint, redirectUris, now, now);
                    return new ConfigureResult(toStatusView(stored), secret, true, true);
                }
                if (rotateSecret) {
                    var secret = generateClientSecret();
                    var hash = sha256(secret);
                    var hint = maskSecret(secret);
                    jdbc.update("""
                            UPDATE rcm_oauth_gemini_client
                               SET client_secret_hash = ?, secret_hint = ?, redirect_uris_json = CAST(? AS jsonb), updated_at = ?
                             WHERE config_key = ?
                            """, hash, hint, json(redirectUris), timestamp(now), DEFAULT_CONFIG_KEY);
                    var stored = new StoredClient(existing.clientId(), hash, hint, redirectUris, existing.createdAt(), now);
                    return new ConfigureResult(toStatusView(stored), secret, false, true);
                }
                jdbc.update("""
                        UPDATE rcm_oauth_gemini_client
                           SET redirect_uris_json = CAST(? AS jsonb), updated_at = ?
                         WHERE config_key = ?
                        """, json(redirectUris), timestamp(now), DEFAULT_CONFIG_KEY);
                var stored = new StoredClient(existing.clientId(), existing.secretHash(), existing.secretHint(),
                        redirectUris, existing.createdAt(), now);
                return new ConfigureResult(toStatusView(stored), null, false, false);
            });
        }
        synchronized (memoryLock) {
            var existing = memoryClient.get();
            var redirectUris = resolveRedirectUris(rawRedirectUris, existing, rotateSecret);
            var now = Instant.now();
            if (existing == null) {
                var clientId = generateClientId();
                var secret = generateClientSecret();
                var stored = new StoredClient(clientId, sha256(secret), maskSecret(secret), redirectUris, now, now);
                memoryClient.set(stored);
                return new ConfigureResult(toStatusView(stored), secret, true, true);
            }
            if (rotateSecret) {
                var secret = generateClientSecret();
                var stored = new StoredClient(existing.clientId(), sha256(secret), maskSecret(secret),
                        redirectUris, existing.createdAt(), now);
                memoryClient.set(stored);
                return new ConfigureResult(toStatusView(stored), secret, false, true);
            }
            var stored = new StoredClient(existing.clientId(), existing.secretHash(), existing.secretHint(),
                    redirectUris, existing.createdAt(), now);
            memoryClient.set(stored);
            return new ConfigureResult(toStatusView(stored), null, false, false);
        }
    }

    /**
     * Disable the Console-managed Gemini OAuth client and revoke any active
     * OAuth tokens or unconsumed authorization codes issued for it.
     */
    public Optional<String> disable() {
        if (jdbc != null && transactions != null) {
            var disabled = transactions.execute(status -> {
                var existing = loadFromDatabase(true);
                if (existing.isEmpty()) return Optional.<String>empty();
                var clientId = existing.get().clientId();
                jdbc.update("DELETE FROM rcm_oauth_gemini_client WHERE config_key = ?", DEFAULT_CONFIG_KEY);
                jdbc.update("""
                        UPDATE rcm_oauth_access_token
                           SET revoked_at = CURRENT_TIMESTAMP
                         WHERE client_id = ? AND revoked_at IS NULL
                        """, clientId);
                jdbc.update("""
                        UPDATE rcm_oauth_refresh_token
                           SET revoked_at = CURRENT_TIMESTAMP
                         WHERE client_id = ? AND revoked_at IS NULL
                        """, clientId);
                jdbc.update("""
                        UPDATE rcm_oauth_authorization_code
                           SET consumed_at = CURRENT_TIMESTAMP
                         WHERE client_id = ? AND consumed_at IS NULL
                        """, clientId);
                return Optional.of(clientId);
            });
            if (disabled.isPresent() && liveState != null) {
                liveState.bumpAuthEpoch();
            }
            return disabled;
        }
        synchronized (memoryLock) {
            var previous = memoryClient.getAndSet(null);
            return previous == null ? Optional.empty() : Optional.of(previous.clientId());
        }
    }

    private Optional<StoredClient> loadStoredOrEmpty() {
        if (jdbc == null) return Optional.ofNullable(memoryClient.get());
        try {
            return loadFromDatabase(false);
        } catch (DataAccessException ignored) {
            return Optional.empty();
        }
    }

    private Optional<StoredClient> loadStoredForAdmin() {
        if (jdbc == null) return Optional.ofNullable(memoryClient.get());
        return loadFromDatabase(false);
    }

    private Optional<StoredClient> loadFromDatabase(boolean forUpdate) {
        var sql = """
                SELECT client_id, client_secret_hash, secret_hint, redirect_uris_json, created_at, updated_at
                  FROM rcm_oauth_gemini_client
                 WHERE config_key = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        return jdbc.query(sql, ps -> ps.setString(1, DEFAULT_CONFIG_KEY), (rs, row) -> new StoredClient(
                rs.getString("client_id"),
                rs.getString("client_secret_hash"),
                rs.getString("secret_hint") == null ? "" : rs.getString("secret_hint"),
                parseRedirectUris(rs.getString("redirect_uris_json")),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")))).stream().findFirst();
    }

    private StatusView toStatusView(StoredClient consoleClient) {
        var envConfigured = config.geminiConfigured();
        var consoleConfigured = consoleClient != null;
        var source = consoleConfigured ? "console" : (envConfigured ? "env" : "none");
        var envRedirects = envConfigured ? List.copyOf(config.geminiRedirectUris()) : List.<String>of();
        var activeClientId = consoleConfigured ? consoleClient.clientId() : (envConfigured ? config.geminiClientId() : "");
        var activeRedirects = consoleConfigured ? consoleClient.redirectUris() : envRedirects;
        var scopes = new ArrayList<>(config.scopes());
        if (!scopes.contains("offline_access")) scopes.add("offline_access");
        var issuer = config.issuer();
        var mcpUrl = config.mcpResource();
        var authorizeUrl = issuer.isEmpty() ? "" : config.authorizationEndpoint();
        var tokenUrl = issuer.isEmpty() ? "" : config.tokenEndpoint();
        return new StatusView(
                config.isConfigured(),
                consoleConfigured || envConfigured,
                source,
                consoleConfigured,
                envConfigured,
                activeClientId,
                consoleConfigured ? consoleClient.secretHint() : "",
                activeRedirects,
                consoleConfigured ? consoleClient.createdAt() : null,
                consoleConfigured ? consoleClient.updatedAt() : null,
                envConfigured ? config.geminiClientId() : "",
                envRedirects,
                issuer,
                mcpUrl,
                authorizeUrl,
                tokenUrl,
                List.copyOf(scopes));
    }

    private List<String> resolveRedirectUris(List<String> rawRedirectUris, StoredClient existing, boolean rotateSecret) {
        if ((rawRedirectUris == null || rawRedirectUris.isEmpty()) && existing != null && rotateSecret) {
            return existing.redirectUris();
        }
        return validateRedirectUris(rawRedirectUris);
    }

    static List<String> validateRedirectUris(List<String> rawRedirectUris) {
        if (rawRedirectUris == null) {
            throw new IllegalArgumentException("redirect_uris must include at least one exact Google OAuth callback URI");
        }
        var uris = new LinkedHashSet<String>();
        for (var item : rawRedirectUris) {
            if (item == null) continue;
            var trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            if (!CenterOAuthConfig.validGoogleRedirect(trimmed)) {
                throw new IllegalArgumentException(
                        "invalid Google redirect URI; use an exact HTTPS oauth-redirect*.googleusercontent.com (/r/ or /a/) or vertexaisearch.cloud.google.com/oauth-redirect URL without wildcards");
            }
            uris.add(trimmed);
            if (uris.size() > MAX_REDIRECT_URIS) {
                throw new IllegalArgumentException("at most " + MAX_REDIRECT_URIS + " redirect URIs are allowed");
            }
        }
        if (uris.isEmpty()) {
            throw new IllegalArgumentException("redirect_uris must include at least one exact Google OAuth callback URI");
        }
        return List.copyOf(uris);
    }

    private String generateClientId() {
        for (var attempt = 0; attempt < 8; attempt++) {
            var candidate = "rcm-gemini-" + randomHex(12);
            if (!config.isGeminiClient(candidate) && !CenterOAuthConfig.isChatGptClientId(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("unable to allocate unique Gemini OAuth client ID");
    }

    private static String generateClientSecret() {
        return "rcm_gs_" + randomToken();
    }

    private static String maskSecret(String secret) {
        var tail = secret.length() >= 4 ? secret.substring(secret.length() - 4) : secret;
        return "rcm_gs_****" + tail;
    }

    private static String randomToken() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String randomHex(int bytes) {
        var value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static String json(List<String> values) {
        return new String(JsonCodec.write(values), StandardCharsets.UTF_8);
    }

    private static List<String> parseRedirectUris(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var values = JsonCodec.read(json.getBytes(StandardCharsets.UTF_8), List.class);
            if (values == null) return List.of();
            var result = new LinkedHashSet<String>();
            for (var value : values) {
                if (value == null) continue;
                var normalized = String.valueOf(value).trim();
                if (CenterOAuthConfig.validGoogleRedirect(normalized)) {
                    result.add(normalized);
                }
            }
            return List.copyOf(result);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private record StoredClient(String clientId, String secretHash, String secretHint,
                                List<String> redirectUris, Instant createdAt, Instant updatedAt) {
    }

    public record StatusView(boolean oauthEnabled,
                             boolean configured,
                             String source,
                             boolean consoleConfigured,
                             boolean envConfigured,
                             String clientId,
                             String secretHint,
                             List<String> redirectUris,
                             Instant createdAt,
                             Instant updatedAt,
                             String envClientId,
                             List<String> envRedirectUris,
                             String issuer,
                             String mcpUrl,
                             String authorizeUrl,
                             String tokenUrl,
                             List<String> scopes) {
    }

    public record ConfigureResult(StatusView status, String clientSecret, boolean created, boolean secretRotated) {
    }
}
