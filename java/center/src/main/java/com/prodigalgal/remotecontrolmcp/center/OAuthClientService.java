package com.prodigalgal.remotecontrolmcp.center;

import com.prodigalgal.remotecontrolmcp.protocol.JsonCodec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Vendor-agnostic OAuth 2.1 client registry supporting:
 * <ul>
 *   <li>Unlimited Console-managed pre-registered clients (multiple Google/Gemini accounts,
 *       custom web platforms, local desktop/CLI PKCE apps).</li>
 *   <li>Standard RFC 7591 Dynamic Client Registration (DCR) with toggleable setting,
 *       strict redirect validation, total cap, and per-IP rate limiting.</li>
 *   <li>Backward-compatible resolution of env-configured Gemini credentials and built-in
 *       ChatGPT CIMD clients without hardcoding vendor logic in controllers.</li>
 * </ul>
 */
@Service
public final class OAuthClientService {
    static final String SETTING_DCR_ENABLED = "oauth.dcr.enabled";
    static final int MAX_REDIRECT_URIS = 20;
    static final int MAX_DCR_REDIRECT_URIS = 10;
    static final int MAX_CONSOLE_CLIENTS = 100;
    static final int MAX_DCR_CLIENTS = 64;
    static final int MAX_EXTRA_ORIGINS = 12;
    private static final int DCR_RATE_LIMIT_PER_WINDOW = 12;
    private static final long DCR_RATE_WINDOW_SECONDS = 600;
    private static final List<String> GOOGLE_MULTI_HOP_ORIGINS = List.of(
            "https://google.com",
            "https://*.google.com",
            "https://*.googleusercontent.com",
            "https://*.google.dev");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final CenterOAuthConfig config;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ValkeyAgentLiveStateStore liveState;
    private final Map<String, StoredClient> memoryClients = new ConcurrentHashMap<>();
    private final AtomicReference<Boolean> memoryDcrOverride = new AtomicReference<>();
    private final Map<String, Deque<Instant>> dcrRateBuckets = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public OAuthClientService(CenterOAuthConfig config,
                              ObjectProvider<JdbcTemplate> jdbcProvider,
                              ObjectProvider<TransactionTemplate> transactionProvider,
                              ObjectProvider<ValkeyAgentLiveStateStore> liveStateProvider) {
        this(config,
                jdbcProvider == null ? null : jdbcProvider.getIfAvailable(),
                transactionProvider == null ? null : transactionProvider.getIfAvailable(),
                liveStateProvider == null ? null : liveStateProvider.getIfAvailable());
    }

    public OAuthClientService(CenterOAuthConfig config,
                              ObjectProvider<JdbcTemplate> jdbcProvider,
                              ObjectProvider<TransactionTemplate> transactionProvider) {
        this(config, jdbcProvider, transactionProvider, null);
    }

    OAuthClientService(CenterOAuthConfig config) {
        this(config, (JdbcTemplate) null, (TransactionTemplate) null, null);
    }

    OAuthClientService(CenterOAuthConfig config, JdbcTemplate jdbc, TransactionTemplate transactions) {
        this(config, jdbc, transactions, null);
    }

    OAuthClientService(CenterOAuthConfig config, JdbcTemplate jdbc, TransactionTemplate transactions,
                       ValkeyAgentLiveStateStore liveState) {
        this.config = config;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.liveState = liveState;
    }

    /** True when RFC 7591 Dynamic Client Registration is currently enabled. */
    public boolean isDcrEnabled() {
        if (jdbc != null) {
            try {
                var rows = jdbc.query(
                        "SELECT setting_value FROM rcm_center_setting WHERE setting_key = ?",
                        ps -> ps.setString(1, SETTING_DCR_ENABLED),
                        (rs, row) -> rs.getString("setting_value"));
                if (!rows.isEmpty()) {
                    return Boolean.parseBoolean(rows.getFirst().trim());
                }
            } catch (DataAccessException ignored) {
                // Fall back to configured default when table is unavailable.
            }
        } else {
            var override = memoryDcrOverride.get();
            if (override != null) return override;
        }
        return config.dcrEnabledByDefault();
    }

    /** Persist the runtime DCR toggle from Console (no Center restart required). */
    public boolean setDcrEnabled(boolean enabled) {
        if (jdbc != null) {
            jdbc.update("""
                    INSERT INTO rcm_center_setting (setting_key, setting_value, updated_at)
                    VALUES (?, ?, CURRENT_TIMESTAMP)
                    ON CONFLICT (setting_key) DO UPDATE
                       SET setting_value = EXCLUDED.setting_value, updated_at = CURRENT_TIMESTAMP
                    """, SETTING_DCR_ENABLED, Boolean.toString(enabled));
        } else {
            memoryDcrOverride.set(enabled);
        }
        return enabled;
    }

    /** Resolve an active (enabled) OAuth client from DB, env, or built-in CIMD profile. */
    public Optional<ResolvedClient> resolveActive(String clientId) {
        if (clientId == null || clientId.isBlank()) return Optional.empty();
        var stored = loadStoredOrEmpty(clientId);
        if (stored.isPresent()) {
            var client = stored.get();
            return client.enabled() ? Optional.of(toResolved(client)) : Optional.empty();
        }
        if (config.isGeminiClient(clientId)) {
            return Optional.of(new ResolvedClient(
                    clientId, "Google", "confidential", "env",
                    List.copyOf(config.geminiRedirectUris()), List.of(), "reuse", true));
        }
        if (CenterOAuthConfig.isChatGptClientId(clientId)) {
            return Optional.of(new ResolvedClient(
                    clientId, "ChatGPT", "public", "cimd",
                    List.of(), List.of(), "rotate", true));
        }
        return Optional.empty();
    }

    public boolean isValidClient(String clientId) {
        return resolveActive(clientId).isPresent();
    }

    public boolean isConfidentialClient(String clientId) {
        return resolveActive(clientId).map(ResolvedClient::confidential).orElse(false);
    }

    public boolean validRedirect(String clientId, String redirectUri) {
        if (clientId == null || clientId.isBlank() || redirectUri == null || redirectUri.isBlank()) return false;
        var stored = loadStoredOrEmpty(clientId);
        if (stored.isPresent()) {
            var client = stored.get();
            return client.enabled() && client.redirectUris().contains(redirectUri);
        }
        return config.validClientRedirect(clientId, redirectUri);
    }

    public boolean isKnownRedirectUri(String redirectUri) {
        if (redirectUri == null || redirectUri.isBlank()) return false;
        if (config.validRedirectUri(redirectUri)) return true;
        return listStoredOrEmpty().stream()
                .filter(StoredClient::enabled)
                .anyMatch(client -> client.redirectUris().contains(redirectUri));
    }

    public boolean authenticate(String clientId, String clientSecret) {
        if (clientId == null || clientId.isBlank()) return false;
        var stored = loadStoredOrEmpty(clientId);
        if (stored.isPresent()) {
            var client = stored.get();
            if (!client.enabled()) return false;
            if (client.publicClient()) {
                return clientSecret == null || clientSecret.isEmpty();
            }
            if (clientSecret == null || clientSecret.isEmpty() || client.secretHash() == null || client.secretHash().isBlank()) {
                return false;
            }
            return MessageDigest.isEqual(
                    client.secretHash().getBytes(StandardCharsets.UTF_8),
                    sha256(clientSecret).getBytes(StandardCharsets.UTF_8));
        }
        return config.authenticateClient(clientId, clientSecret);
    }

    public boolean reusesRefreshToken(String clientId) {
        return resolveActive(clientId)
                .map(client -> "reuse".equalsIgnoreCase(client.refreshTokenPolicy()))
                .orElse(false);
    }

    public String displayName(String clientId) {
        return resolveActive(clientId).map(ResolvedClient::displayName).orElse("MCP 客户端");
    }

    /** Google OAuth clients expect lowercase "bearer" in token responses. */
    public boolean usesLowercaseBearerType(String clientId) {
        if (config.isGeminiClient(clientId)) return true;
        return resolveActive(clientId)
                .map(client -> client.redirectUris().stream().anyMatch(uri -> isGoogleRedirectHost(URI.create(uri).getHost())))
                .orElse(false);
    }

    /** Compute CSP form-action origins for the consent page based on callback + client config. */
    public List<String> formActionOrigins(String clientId, String redirectUri) {
        var origins = new LinkedHashSet<String>();
        var callbackUri = URI.create(redirectUri);
        var callbackOrigin = callbackUri.getScheme() + "://" + callbackUri.getHost()
                + (callbackUri.getPort() < 0 ? "" : ":" + callbackUri.getPort());
        origins.add(callbackOrigin);
        if (isGoogleRedirectHost(callbackUri.getHost())) {
            origins.addAll(GOOGLE_MULTI_HOP_ORIGINS);
        }
        resolveActive(clientId).ifPresent(client -> origins.addAll(client.extraFormOrigins()));
        return List.copyOf(origins);
    }

    /** Admin inventory snapshot for Console OAuth management view. */
    public InventoryView inventory() {
        var items = new ArrayList<ClientView>();
        for (var client : listStoredForAdmin()) {
            items.add(toClientView(client));
        }
        if (config.geminiConfigured() && items.stream().noneMatch(c -> c.clientId().equals(config.geminiClientId()))) {
            items.add(new ClientView(
                    config.geminiClientId(), "Google (环境变量)", "confidential", "env",
                    "env-configured", List.copyOf(config.geminiRedirectUris()), List.of(),
                    "reuse", true, null, null));
        }
        var scopes = new ArrayList<>(config.scopes());
        if (!scopes.contains("offline_access")) scopes.add("offline_access");
        var issuer = config.issuer();
        return new InventoryView(
                config.isConfigured(),
                isDcrEnabled(),
                issuer,
                config.mcpResource(),
                issuer.isEmpty() ? "" : config.authorizationEndpoint(),
                issuer.isEmpty() ? "" : config.tokenEndpoint(),
                issuer.isEmpty() ? "" : issuer + "/oauth/register",
                List.copyOf(scopes),
                List.copyOf(items));
    }

    /** Create a new Console-managed OAuth client (multi-account Gemini, custom web, or local PKCE app). */
    public ClientMutationResult createConsoleClient(String rawName,
                                                    String rawClientType,
                                                    List<String> rawRedirectUris,
                                                    List<String> rawExtraFormOrigins,
                                                    String rawRefreshPolicy) {
        var displayName = normalizeDisplayName(rawName, "自定义 OAuth 客户端");
        var clientType = normalizeClientType(rawClientType, "confidential");
        var redirectUris = validateRedirectUris(rawRedirectUris, MAX_REDIRECT_URIS);
        var extraOrigins = validateFormOrigins(rawExtraFormOrigins);
        var refreshPolicy = normalizeRefreshPolicy(rawRefreshPolicy, "reuse");
        var now = Instant.now();
        var clientId = generateClientId("rcm-oauth-");
        String secret = "confidential".equals(clientType) ? generateClientSecret() : null;
        String hash = secret == null ? null : sha256(secret);
        String hint = secret == null ? "" : maskSecret(secret);
        var stored = new StoredClient(clientId, displayName, clientType, "console",
                hash, hint, redirectUris, extraOrigins, refreshPolicy, true, now, now);

        if (jdbc != null && transactions != null) {
            return transactions.execute(status -> {
                var count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM rcm_oauth_client WHERE registration_source = 'console'", Integer.class);
                if (count != null && count >= MAX_CONSOLE_CLIENTS) {
                    throw new IllegalArgumentException("maximum number of Console OAuth clients (" + MAX_CONSOLE_CLIENTS + ") reached");
                }
                insertClient(stored);
                return new ClientMutationResult(toClientView(stored), secret, true, secret != null);
            });
        }
        var consoleCount = memoryClients.values().stream().filter(c -> "console".equals(c.registrationSource())).count();
        if (consoleCount >= MAX_CONSOLE_CLIENTS) {
            throw new IllegalArgumentException("maximum number of Console OAuth clients (" + MAX_CONSOLE_CLIENTS + ") reached");
        }
        memoryClients.put(clientId, stored);
        return new ClientMutationResult(toClientView(stored), secret, true, secret != null);
    }

    /** Update an existing OAuth client's name, redirects, CSP origins, refresh policy, or enabled flag without changing its secret. */
    public UpdateResult updateClient(String clientId,
                                     String rawName,
                                     List<String> rawRedirectUris,
                                     List<String> rawExtraFormOrigins,
                                     String rawRefreshPolicy,
                                     Boolean enabled) {
        var id = requireClientId(clientId);
        if (jdbc != null && transactions != null) {
            return transactions.execute(status -> {
                var existing = loadFromDatabase(id, true)
                        .orElseThrow(() -> new IllegalArgumentException("OAuth client not found"));
                var updated = mergeUpdate(existing, rawName, rawRedirectUris, rawExtraFormOrigins, rawRefreshPolicy, enabled);
                jdbc.update("""
                        UPDATE rcm_oauth_client
                           SET display_name = ?, redirect_uris_json = CAST(? AS jsonb),
                               extra_form_origins_json = CAST(? AS jsonb), refresh_token_policy = ?,
                               enabled = ?, updated_at = ?
                         WHERE client_id = ?
                        """, updated.displayName(), json(updated.redirectUris()), json(updated.extraFormOrigins()),
                        updated.refreshTokenPolicy(), updated.enabled(), timestamp(updated.updatedAt()), id);
                var revokedTokens = existing.enabled() && !updated.enabled();
                if (revokedTokens) revokeDatabaseTokens(id);
                return new UpdateResult(toClientView(updated), revokedTokens);
            });
        }
        var existing = memoryClients.get(id);
        if (existing == null) throw new IllegalArgumentException("OAuth client not found");
        var updated = mergeUpdate(existing, rawName, rawRedirectUris, rawExtraFormOrigins, rawRefreshPolicy, enabled);
        memoryClients.put(id, updated);
        return new UpdateResult(toClientView(updated), existing.enabled() && !updated.enabled());
    }

    /** Rotate client_secret for one confidential client while preserving client_id and other clients. */
    public ClientMutationResult rotateSecret(String clientId) {
        var id = requireClientId(clientId);
        var now = Instant.now();
        if (jdbc != null && transactions != null) {
            return transactions.execute(status -> {
                var existing = loadFromDatabase(id, true)
                        .orElseThrow(() -> new IllegalArgumentException("OAuth client not found"));
                if (existing.publicClient()) {
                    throw new IllegalArgumentException("public PKCE clients do not use a client_secret");
                }
                var secret = generateClientSecret();
                var hash = sha256(secret);
                var hint = maskSecret(secret);
                jdbc.update("""
                        UPDATE rcm_oauth_client
                           SET client_secret_hash = ?, secret_hint = ?, updated_at = ?
                         WHERE client_id = ?
                        """, hash, hint, timestamp(now), id);
                var updated = existing.withSecret(hash, hint, now);
                return new ClientMutationResult(toClientView(updated), secret, false, true);
            });
        }
        var existing = memoryClients.get(id);
        if (existing == null) throw new IllegalArgumentException("OAuth client not found");
        if (existing.publicClient()) {
            throw new IllegalArgumentException("public PKCE clients do not use a client_secret");
        }
        var secret = generateClientSecret();
        var updated = existing.withSecret(sha256(secret), maskSecret(secret), now);
        memoryClients.put(id, updated);
        return new ClientMutationResult(toClientView(updated), secret, false, true);
    }

    /** Delete one OAuth client and revoke only that client's active OAuth tokens/codes. */
    public boolean deleteClient(String clientId) {
        var id = requireClientId(clientId);
        if (jdbc != null && transactions != null) {
            return Boolean.TRUE.equals(transactions.execute(status -> {
                var deleted = jdbc.update("DELETE FROM rcm_oauth_client WHERE client_id = ?", id);
                if (deleted == 0) return false;
                revokeDatabaseTokens(id);
                return true;
            }));
        }
        return memoryClients.remove(id) != null;
    }

    /**
     * Standard RFC 7591 Dynamic Client Registration for MCP clients (Claude Web, Cursor,
     * VS Code, Windsurf, etc.). Grants zero machine authority by itself; consent still
     * requires a Console-issued RCM Token.
     */
    public DcrRegistrationResult registerDynamicClient(String rawClientName,
                                                       List<String> rawRedirectUris,
                                                       String rawAuthMethod,
                                                       List<String> rawGrantTypes,
                                                       List<String> rawResponseTypes,
                                                       String clientIp) {
        if (!isDcrEnabled()) {
            throw new SecurityException("dynamic client registration is disabled");
        }
        enforceDcrRateLimit(clientIp);
        var redirectUris = validateRedirectUris(rawRedirectUris, MAX_DCR_REDIRECT_URIS);
        var authMethod = normalizeDcrAuthMethod(rawAuthMethod);
        validateDcrGrantsAndResponses(rawGrantTypes, rawResponseTypes);
        var clientType = "none".equals(authMethod) ? "public" : "confidential";
        var fallbackName = URI.create(redirectUris.getFirst()).getHost();
        var displayName = normalizeDisplayName(rawClientName, fallbackName == null ? "MCP 客户端" : fallbackName);
        var now = Instant.now();
        var clientId = generateClientId("rcm-dcr-");
        String secret = "confidential".equals(clientType) ? generateClientSecret() : null;
        String hash = secret == null ? null : sha256(secret);
        String hint = secret == null ? "" : maskSecret(secret);
        var stored = new StoredClient(clientId, displayName, clientType, "dcr",
                hash, hint, redirectUris, List.of(), "reuse", true, now, now);

        if (jdbc != null && transactions != null) {
            transactions.executeWithoutResult(status -> {
                var count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM rcm_oauth_client WHERE registration_source = 'dcr'", Integer.class);
                if (count != null && count >= MAX_DCR_CLIENTS) {
                    throw new IllegalStateException("dynamic client registration quota reached; remove unused DCR clients in Console");
                }
                insertClient(stored);
            });
        } else {
            var dcrCount = memoryClients.values().stream().filter(c -> "dcr".equals(c.registrationSource())).count();
            if (dcrCount >= MAX_DCR_CLIENTS) {
                throw new IllegalStateException("dynamic client registration quota reached; remove unused DCR clients in Console");
            }
            memoryClients.put(clientId, stored);
        }
        return new DcrRegistrationResult(
                clientId,
                secret,
                now.getEpochSecond(),
                secret == null ? null : 0L,
                displayName,
                redirectUris,
                List.of("authorization_code", "refresh_token"),
                List.of("code"),
                authMethod);
    }

    private void enforceDcrRateLimit(String rawIp) {
        var key = rawIp == null || rawIp.isBlank() ? "unknown" : rawIp.trim();
        var now = Instant.now();
        var cutoff = now.minusSeconds(DCR_RATE_WINDOW_SECONDS);
        if (jdbc != null) {
            // Cluster-wide rate ceiling across all Center replicas in addition
            // to per-pod IP buckets so horizontal scaling cannot multiply abuse.
            var globalRecent = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM rcm_oauth_client
                     WHERE registration_source = 'dcr' AND created_at >= ?
                    """, Integer.class, timestamp(cutoff));
            if (globalRecent != null && globalRecent >= DCR_RATE_LIMIT_PER_WINDOW * 4) {
                throw new RateLimitException("too many dynamic client registrations; try again later");
            }
        }
        var deque = dcrRateBuckets.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (deque) {
            while (!deque.isEmpty() && deque.peekFirst().isBefore(cutoff)) {
                deque.removeFirst();
            }
            if (deque.size() >= DCR_RATE_LIMIT_PER_WINDOW) {
                throw new RateLimitException("too many dynamic client registrations; try again later");
            }
            deque.addLast(now);
        }
        if (dcrRateBuckets.size() > 1024) {
            dcrRateBuckets.entrySet().removeIf(entry -> {
                synchronized (entry.getValue()) {
                    while (!entry.getValue().isEmpty() && entry.getValue().peekFirst().isBefore(cutoff)) {
                        entry.getValue().removeFirst();
                    }
                    return entry.getValue().isEmpty();
                }
            });
        }
    }

    private StoredClient mergeUpdate(StoredClient existing,
                                     String rawName,
                                     List<String> rawRedirectUris,
                                     List<String> rawExtraFormOrigins,
                                     String rawRefreshPolicy,
                                     Boolean enabled) {
        var displayName = rawName == null || rawName.isBlank()
                ? existing.displayName() : normalizeDisplayName(rawName, existing.displayName());
        var redirectUris = rawRedirectUris == null
                ? existing.redirectUris() : validateRedirectUris(rawRedirectUris, MAX_REDIRECT_URIS);
        var extraOrigins = rawExtraFormOrigins == null
                ? existing.extraFormOrigins() : validateFormOrigins(rawExtraFormOrigins);
        var refreshPolicy = rawRefreshPolicy == null || rawRefreshPolicy.isBlank()
                ? existing.refreshTokenPolicy() : normalizeRefreshPolicy(rawRefreshPolicy, existing.refreshTokenPolicy());
        var active = enabled == null ? existing.enabled() : enabled;
        return new StoredClient(existing.clientId(), displayName, existing.clientType(), existing.registrationSource(),
                existing.secretHash(), existing.secretHint(), redirectUris, extraOrigins,
                refreshPolicy, active, existing.createdAt(), Instant.now());
    }

    private void insertClient(StoredClient client) {
        jdbc.update("""
                INSERT INTO rcm_oauth_client (
                    client_id, display_name, client_type, registration_source,
                    client_secret_hash, secret_hint, redirect_uris_json,
                    extra_form_origins_json, refresh_token_policy, enabled, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?)
                """, client.clientId(), client.displayName(), client.clientType(), client.registrationSource(),
                client.secretHash(), client.secretHint(), json(client.redirectUris()),
                json(client.extraFormOrigins()), client.refreshTokenPolicy(), client.enabled(),
                timestamp(client.createdAt()), timestamp(client.updatedAt()));
    }

    private void revokeDatabaseTokens(String clientId) {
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
        if (liveState != null) liveState.bumpAuthEpoch();
    }

    private Optional<StoredClient> loadStoredOrEmpty(String clientId) {
        if (jdbc == null) return Optional.ofNullable(memoryClients.get(clientId));
        try {
            return loadFromDatabase(clientId, false);
        } catch (DataAccessException ignored) {
            return Optional.empty();
        }
    }

    private Optional<StoredClient> loadFromDatabase(String clientId, boolean forUpdate) {
        var sql = """
                SELECT client_id, display_name, client_type, registration_source,
                       client_secret_hash, secret_hint, redirect_uris_json,
                       extra_form_origins_json, refresh_token_policy, enabled, created_at, updated_at
                  FROM rcm_oauth_client
                 WHERE client_id = ?
                """ + (forUpdate ? " FOR UPDATE" : "");
        return jdbc.query(sql, ps -> ps.setString(1, clientId), (rs, row) -> mapRow(rs)).stream().findFirst();
    }

    private List<StoredClient> listStoredOrEmpty() {
        if (jdbc == null) {
            return memoryClients.values().stream()
                    .sorted(Comparator.comparing(StoredClient::createdAt).reversed())
                    .toList();
        }
        try {
            return listStoredForAdmin();
        } catch (DataAccessException ignored) {
            return List.of();
        }
    }

    private List<StoredClient> listStoredForAdmin() {
        if (jdbc == null) {
            return memoryClients.values().stream()
                    .sorted(Comparator.comparing(StoredClient::createdAt).reversed())
                    .toList();
        }
        return jdbc.query("""
                SELECT client_id, display_name, client_type, registration_source,
                       client_secret_hash, secret_hint, redirect_uris_json,
                       extra_form_origins_json, refresh_token_policy, enabled, created_at, updated_at
                  FROM rcm_oauth_client
                 ORDER BY created_at DESC, client_id ASC
                """, (rs, row) -> mapRow(rs));
    }

    private static StoredClient mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new StoredClient(
                rs.getString("client_id"),
                rs.getString("display_name"),
                rs.getString("client_type"),
                rs.getString("registration_source"),
                rs.getString("client_secret_hash"),
                rs.getString("secret_hint") == null ? "" : rs.getString("secret_hint"),
                parseStringList(rs.getString("redirect_uris_json")),
                parseStringList(rs.getString("extra_form_origins_json")),
                rs.getString("refresh_token_policy"),
                rs.getBoolean("enabled"),
                instant(rs.getTimestamp("created_at")),
                instant(rs.getTimestamp("updated_at")));
    }

    static List<String> validateRedirectUris(List<String> rawRedirectUris, int maxCount) {
        if (rawRedirectUris == null) {
            throw new IllegalArgumentException("redirect_uris must include at least one exact HTTPS or localhost loopback URI");
        }
        var uris = new LinkedHashSet<String>();
        for (var item : rawRedirectUris) {
            if (item == null) continue;
            var trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            if (!validGenericRedirectUri(trimmed)) {
                throw new IllegalArgumentException(
                        "invalid redirect_uri: must be an exact HTTPS URL (or http://127.0.0.1 / http://localhost loopback) without wildcards, credentials, query, or fragment");
            }
            uris.add(trimmed);
            if (uris.size() > maxCount) {
                throw new IllegalArgumentException("at most " + maxCount + " redirect URIs are allowed");
            }
        }
        if (uris.isEmpty()) {
            throw new IllegalArgumentException("redirect_uris must include at least one exact HTTPS or localhost loopback URI");
        }
        return List.copyOf(uris);
    }

    /**
     * Vendor-agnostic OAuth 2.1 redirect URI check:
     * allows exact HTTPS URLs on any domain, plus RFC 8252 loopback HTTP URLs for local apps.
     */
    public static boolean validGenericRedirectUri(String value) {
        if (value == null || value.isBlank() || value.length() > 2048) return false;
        if (value.contains("*") || value.chars().anyMatch(Character::isISOControl) || value.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        try {
            var uri = URI.create(value);
            var scheme = uri.getScheme();
            var host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) return false;
            if (uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getRawQuery() != null) return false;
            if ("https".equalsIgnoreCase(scheme)) {
                return true;
            }
            if ("http".equalsIgnoreCase(scheme)) {
                return isLoopbackHost(host);
            }
            return false;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    static List<String> validateFormOrigins(List<String> rawOrigins) {
        if (rawOrigins == null || rawOrigins.isEmpty()) return List.of();
        var origins = new LinkedHashSet<String>();
        for (var item : rawOrigins) {
            if (item == null) continue;
            var trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            if (!validFormOrigin(trimmed)) {
                throw new IllegalArgumentException("invalid CSP form-action origin: " + trimmed);
            }
            origins.add(trimmed);
            if (origins.size() > MAX_EXTRA_ORIGINS) {
                throw new IllegalArgumentException("at most " + MAX_EXTRA_ORIGINS + " extra form-action origins are allowed");
            }
        }
        return List.copyOf(origins);
    }

    static boolean validFormOrigin(String origin) {
        if (origin == null || origin.isBlank() || origin.length() > 256) return false;
        if (origin.chars().anyMatch(c -> Character.isISOControl(c) || Character.isWhitespace(c) || c == ';' || c == '\'' || c == '"')) {
            return false;
        }
        // Allow optional wildcard subdomain like https://*.example.com
        var normalized = origin.replaceFirst("^(https?://)\\*\\.", "$1wildcard.");
        try {
            var uri = URI.create(normalized);
            var scheme = uri.getScheme();
            var host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) return false;
            if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
            if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) return false;
            return "https".equalsIgnoreCase(scheme) || ("http".equalsIgnoreCase(scheme) && isLoopbackHost(host));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isLoopbackHost(String host) {
        var lower = host.toLowerCase(Locale.ROOT);
        return "localhost".equals(lower) || "127.0.0.1".equals(lower) || "[::1]".equals(lower) || "::1".equals(lower);
    }

    private static boolean isGoogleRedirectHost(String host) {
        if (host == null) return false;
        var lower = host.toLowerCase(Locale.ROOT);
        return lower.equals("vertexaisearch.cloud.google.com")
                || lower.equals("googleusercontent.com")
                || lower.endsWith(".googleusercontent.com");
    }

    private static String normalizeDisplayName(String raw, String fallback) {
        var text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) text = fallback;
        if (text.length() > 128 || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("display_name must be 1..128 non-control characters");
        }
        return text;
    }

    private static String normalizeClientType(String raw, String fallback) {
        var value = raw == null || raw.isBlank() ? fallback : raw.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("confidential", "public").contains(value)) {
            throw new IllegalArgumentException("client_type must be confidential or public");
        }
        return value;
    }

    private static String normalizeRefreshPolicy(String raw, String fallback) {
        var value = raw == null || raw.isBlank() ? fallback : raw.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("reuse", "rotate").contains(value)) {
            throw new IllegalArgumentException("refresh_token_policy must be reuse or rotate");
        }
        return value;
    }

    private static String normalizeDcrAuthMethod(String raw) {
        var value = raw == null || raw.isBlank() ? "none" : raw.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("none", "client_secret_basic", "client_secret_post").contains(value)) {
            throw new IllegalArgumentException("unsupported token_endpoint_auth_method: " + value);
        }
        return value;
    }

    private static void validateDcrGrantsAndResponses(List<String> grantTypes, List<String> responseTypes) {
        if (grantTypes != null && !grantTypes.isEmpty()) {
            for (var grant : grantTypes) {
                if (!Set.of("authorization_code", "refresh_token").contains(grant)) {
                    throw new IllegalArgumentException("unsupported grant_type: " + grant);
                }
            }
            if (!grantTypes.contains("authorization_code")) {
                throw new IllegalArgumentException("grant_types must include authorization_code");
            }
        }
        if (responseTypes != null && !responseTypes.isEmpty()) {
            if (responseTypes.size() != 1 || !"code".equals(responseTypes.getFirst())) {
                throw new IllegalArgumentException("response_types must be ['code']");
            }
        }
    }

    private static String requireClientId(String clientId) {
        if (clientId == null || clientId.isBlank() || clientId.length() > 256
                || clientId.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("client_id is invalid");
        }
        return clientId.trim();
    }

    private String generateClientId(String prefix) {
        for (var attempt = 0; attempt < 8; attempt++) {
            var candidate = prefix + randomHex(12);
            if (!config.isGeminiClient(candidate) && !CenterOAuthConfig.isChatGptClientId(candidate)
                    && loadStoredOrEmpty(candidate).isEmpty()) {
                return candidate;
            }
        }
        throw new IllegalStateException("unable to allocate unique OAuth client ID");
    }

    private static String generateClientSecret() {
        return "rcm_cs_" + randomToken();
    }

    private static String maskSecret(String secret) {
        var tail = secret.length() >= 4 ? secret.substring(secret.length() - 4) : secret;
        var prefix = secret.startsWith("rcm_gs_") ? "rcm_gs_****" : "rcm_cs_****";
        return prefix + tail;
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

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var values = JsonCodec.read(json.getBytes(StandardCharsets.UTF_8), List.class);
            if (values == null) return List.of();
            var result = new LinkedHashSet<String>();
            for (var item : values) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).trim());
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

    private static ResolvedClient toResolved(StoredClient client) {
        return new ResolvedClient(client.clientId(), client.displayName(), client.clientType(),
                client.registrationSource(), client.redirectUris(), client.extraFormOrigins(),
                client.refreshTokenPolicy(), client.enabled());
    }

    private static ClientView toClientView(StoredClient client) {
        return new ClientView(client.clientId(), client.displayName(), client.clientType(),
                client.registrationSource(), client.secretHint(), client.redirectUris(),
                client.extraFormOrigins(), client.refreshTokenPolicy(), client.enabled(),
                client.createdAt(), client.updatedAt());
    }

    private record StoredClient(String clientId,
                                String displayName,
                                String clientType,
                                String registrationSource,
                                String secretHash,
                                String secretHint,
                                List<String> redirectUris,
                                List<String> extraFormOrigins,
                                String refreshTokenPolicy,
                                boolean enabled,
                                Instant createdAt,
                                Instant updatedAt) {
        boolean publicClient() { return "public".equalsIgnoreCase(clientType); }

        StoredClient withSecret(String newHash, String newHint, Instant now) {
            return new StoredClient(clientId, displayName, clientType, registrationSource,
                    newHash, newHint, redirectUris, extraFormOrigins, refreshTokenPolicy,
                    enabled, createdAt, now);
        }
    }

    public record ResolvedClient(String clientId,
                                 String displayName,
                                 String clientType,
                                 String registrationSource,
                                 List<String> redirectUris,
                                 List<String> extraFormOrigins,
                                 String refreshTokenPolicy,
                                 boolean enabled) {
        public boolean confidential() { return "confidential".equalsIgnoreCase(clientType); }
    }

    public record ClientView(String clientId,
                             String displayName,
                             String clientType,
                             String registrationSource,
                             String secretHint,
                             List<String> redirectUris,
                             List<String> extraFormOrigins,
                             String refreshTokenPolicy,
                             boolean enabled,
                             Instant createdAt,
                             Instant updatedAt) {
    }

    public record InventoryView(boolean oauthEnabled,
                                boolean dcrEnabled,
                                String issuer,
                                String mcpUrl,
                                String authorizeUrl,
                                String tokenUrl,
                                String registrationUrl,
                                List<String> scopes,
                                List<ClientView> clients) {
    }

    public record ClientMutationResult(ClientView client, String clientSecret, boolean created, boolean secretRotated) {
    }

    public record UpdateResult(ClientView client, boolean tokensRevoked) {
    }

    public record DcrRegistrationResult(String clientId,
                                        String clientSecret,
                                        long clientIdIssuedAt,
                                        Long clientSecretExpiresAt,
                                        String clientName,
                                        List<String> redirectUris,
                                        List<String> grantTypes,
                                        List<String> responseTypes,
                                        String tokenEndpointAuthMethod) {
    }

    static final class RateLimitException extends RuntimeException {
        RateLimitException(String message) {
            super(message);
        }
    }
}
