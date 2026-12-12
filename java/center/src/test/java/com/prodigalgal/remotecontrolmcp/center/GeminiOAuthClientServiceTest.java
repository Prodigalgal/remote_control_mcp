package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class GeminiOAuthClientServiceTest {
    private static final String RESOURCE = "https://remote-control-mcp-center.example.com";
    private static final String REDIRECT_ONE =
            "https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-d286d82b275a70f8f5282480";
    private static final String REDIRECT_TWO =
            "https://oauth-redirect-test.googleusercontent.com/r/user_bound_custom-mcp-test";

    @Test
    void consoleConfiguredGeminiClientSupportsLiveOAuthRotationAndDisable() throws Exception {
        var config = new CenterOAuthConfig(Map.of(
                "RCM_CENTER_OAUTH_ENABLED", "true",
                "RCM_CENTER_PUBLIC_BASE_URL", RESOURCE));
        var principals = new McpPrincipalService();
        var bootstrap = principals.issue(new McpPrincipalService.IssueRequest(
                "owner", "Gemini Web", 3600L, Set.of("mcp:read", "mcp:execute"),
                Map.of("machine-a", Set.of("command", "task_read"))));
        var geminiClients = new GeminiOAuthClientService(config);
        var oauthService = new McpOAuthService(config, principals, geminiClients);
        var oauthController = new McpOAuthController(config, oauthService);

        try (var audit = new AuditService(null, false); var async = new CenterAsyncExecutor()) {
            var beans = new StaticListableBeanFactory();
            beans.addBean("audit", audit);
            beans.addBean("geminiOAuth", geminiClients);
            beans.addBean("oauth", oauthService);
            var admin = new AdminController(new AdminTokens(), null, null, principals, null, null, null, null, async,
                    null, null, null, beans.getBeanProvider(AuditService.class), null, null, null,
                    beans.getBeanProvider(GeminiOAuthClientService.class),
                    beans.getBeanProvider(McpOAuthService.class));

            // Metadata advertises all supported OAuth 2.1 client authentication methods generically.
            var initialMeta = (String) oauthController.authorizationServerMetadata().getBody();
            assertTrue(initialMeta.contains(
                    "\"token_endpoint_auth_methods_supported\":[\"none\",\"client_secret_basic\",\"client_secret_post\"]"));
            assertEquals(401, admin.geminiOAuthStatus("Bearer wrong").get(1, TimeUnit.SECONDS).getStatusCode().value());

            var initialStatus = (Map<?, ?>) admin.geminiOAuthStatus("Bearer admin").get(1, TimeUnit.SECONDS).getBody();
            assertEquals(false, initialStatus.get("configured"));
            assertEquals("none", initialStatus.get("source"));
            assertEquals(true, initialStatus.get("oauth_enabled"));
            assertEquals(RESOURCE, initialStatus.get("issuer"));

            // Step 1: Save redirect URI from Console -> auto-generates fixed client_id + one-time client_secret.
            var createdResponse = admin.configureGeminiOAuth("Bearer admin",
                    new AdminController.ConfigureGeminiOAuthRequest(List.of(REDIRECT_ONE), false))
                    .get(1, TimeUnit.SECONDS);
            assertEquals(201, createdResponse.getStatusCode().value());
            assertEquals("no-store", createdResponse.getHeaders().getFirst("Cache-Control"));
            var created = (Map<?, ?>) createdResponse.getBody();
            var clientId = (String) created.get("client_id");
            var firstSecret = (String) created.get("client_secret");
            assertNotNull(clientId);
            assertTrue(clientId.startsWith("rcm-gemini-"));
            assertNotNull(firstSecret);
            assertTrue(firstSecret.startsWith("rcm_gs_"));
            assertEquals("console", created.get("source"));
            assertEquals(true, created.get("console_configured"));
            assertEquals(List.of(REDIRECT_ONE), created.get("redirect_uris"));

            // Status endpoint never exposes plaintext client_secret.
            var readBack = (Map<?, ?>) admin.geminiOAuthStatus("Bearer admin").get(1, TimeUnit.SECONDS).getBody();
            assertEquals(clientId, readBack.get("client_id"));
            assertNull(readBack.get("client_secret"));
            assertTrue(String.valueOf(readBack.get("secret_hint")).startsWith("rcm_gs_****"));

            // Metadata immediately advertises confidential Gemini auth without restarting Center.
            var activeMeta = (String) oauthController.authorizationServerMetadata().getBody();
            assertTrue(activeMeta.contains(
                    "\"token_endpoint_auth_methods_supported\":[\"none\",\"client_secret_basic\",\"client_secret_post\"]"));

            // Full OAuth authorize + token exchange + refresh works live.
            var verifier = "console-gemini-oauth-verifier-with-more-than-forty-three-characters";
            var challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
            var authorizePage = oauthController.authorizePage(clientId, REDIRECT_ONE, "code",
                    "mcp:read offline_access", "state-1", challenge, "S256", RESOURCE + "/mcp");
            assertEquals(200, authorizePage.getStatusCode().value());
            assertTrue(((String) authorizePage.getBody()).contains("Google 正在请求"));

            var authorized = oauthController.authorize(clientId, REDIRECT_ONE, "code",
                    "mcp:read offline_access", "state-1", challenge, "S256", RESOURCE + "/mcp", bootstrap.token());
            assertEquals(302, authorized.getStatusCode().value());
            var code = queryParams(authorized.getHeaders().getFirst("Location")).get("code");

            var basicHeader = basicAuth(clientId, firstSecret);
            var exchanged = oauthController.token("authorization_code", null, null, basicHeader,
                    REDIRECT_ONE, code, verifier, null, RESOURCE + "/mcp");
            assertEquals(200, exchanged.getStatusCode().value());
            var tokenResponse = (McpOAuthService.TokenResponse) exchanged.getBody();
            assertEquals("bearer", tokenResponse.tokenType());
            assertTrue(oauthService.resolve(tokenResponse.accessToken()).isPresent());

            // Step 2: Update redirect URIs with rotate_secret=false -> client_id and secret stay fixed!
            var updatedResponse = admin.configureGeminiOAuth("Bearer admin",
                    new AdminController.ConfigureGeminiOAuthRequest(List.of(REDIRECT_ONE, REDIRECT_TWO), false))
                    .get(1, TimeUnit.SECONDS);
            assertEquals(200, updatedResponse.getStatusCode().value());
            var updated = (Map<?, ?>) updatedResponse.getBody();
            assertEquals(clientId, updated.get("client_id"));
            assertNull(updated.get("client_secret"));
            assertEquals(List.of(REDIRECT_ONE, REDIRECT_TWO), updated.get("redirect_uris"));
            assertTrue(oauthService.validClientRedirect(clientId, REDIRECT_TWO));
            assertEquals(200, oauthController.token("refresh_token", clientId, firstSecret, null,
                    null, null, null, tokenResponse.refreshToken(), RESOURCE + "/mcp").getStatusCode().value());

            // Step 3: Rotate secret -> keeps fixed client_id, rejects old secret, accepts new secret.
            var rotatedResponse = admin.configureGeminiOAuth("Bearer admin",
                    new AdminController.ConfigureGeminiOAuthRequest(List.of(), true))
                    .get(1, TimeUnit.SECONDS);
            assertEquals(200, rotatedResponse.getStatusCode().value());
            var rotated = (Map<?, ?>) rotatedResponse.getBody();
            var rotatedSecret = (String) rotated.get("client_secret");
            assertEquals(clientId, rotated.get("client_id"));
            assertNotNull(rotatedSecret);
            assertNotEquals(firstSecret, rotatedSecret);
            assertEquals(400, oauthController.token("refresh_token", clientId, firstSecret, null,
                    null, null, null, tokenResponse.refreshToken(), RESOURCE + "/mcp").getStatusCode().value());
            var refreshedWithNewSecret = oauthController.token("refresh_token", clientId, rotatedSecret, null,
                    null, null, null, tokenResponse.refreshToken(), RESOURCE + "/mcp");
            assertEquals(200, refreshedWithNewSecret.getStatusCode().value());
            var refreshedToken = (McpOAuthService.TokenResponse) refreshedWithNewSecret.getBody();
            assertEquals(tokenResponse.refreshToken(), refreshedToken.refreshToken());

            // Step 4: Disable -> deletes Console client, reverts metadata, revokes active tokens.
            var disabledResponse = admin.disableGeminiOAuth("Bearer admin").get(1, TimeUnit.SECONDS);
            assertEquals(200, disabledResponse.getStatusCode().value());
            var disabled = (Map<?, ?>) disabledResponse.getBody();
            assertEquals(true, disabled.get("disabled"));
            assertEquals(false, disabled.get("configured"));
            assertTrue(((String) oauthController.authorizationServerMetadata().getBody())
                    .contains("\"token_endpoint_auth_methods_supported\":[\"none\",\"client_secret_basic\",\"client_secret_post\"]"));
            assertTrue(oauthService.resolve(refreshedToken.accessToken()).isEmpty());
            assertEquals(400, oauthController.token("refresh_token", clientId, rotatedSecret, null,
                    null, null, null, refreshedToken.refreshToken(), RESOURCE + "/mcp").getStatusCode().value());

            // Audit events recorded without leaking either plaintext secret.
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            List<AuditEventView> events = List.of();
            while (System.nanoTime() < deadline) {
                events = audit.list(null, null, null, 0, 20);
                if (events.size() >= 4) break;
                Thread.sleep(10);
            }
            assertTrue(events.stream().anyMatch(e -> "oauth.gemini.configure".equals(e.eventType())));
            assertTrue(events.stream().anyMatch(e -> "oauth.gemini.disable".equals(e.eventType())));
            assertFalse(events.stream().anyMatch(e -> e.detail() != null
                    && (e.detail().contains(firstSecret) || e.detail().contains(rotatedSecret))));
        }
    }

    @Test
    void rejectsWildcardsUntrustedDomainsAndExcessiveRedirectUris() {
        var config = new CenterOAuthConfig(Map.of(
                "RCM_CENTER_OAUTH_ENABLED", "true",
                "RCM_CENTER_PUBLIC_BASE_URL", RESOURCE));
        var service = new GeminiOAuthClientService(config);

        assertThrows(IllegalArgumentException.class, () -> service.configure(List.of(), false));
        for (var bad : List.of(
                "https://oauth-redirect.googleusercontent.com/r/*",
                "http://oauth-redirect.googleusercontent.com/r/app",
                "https://evil.example/r/app",
                "https://oauth-redirect.googleusercontent.com/r/app?next=evil",
                "https://oauth-redirect.googleusercontent.com/r/app#frag")) {
            assertThrows(IllegalArgumentException.class, () -> service.configure(List.of(bad), false));
        }
        var tooMany = IntStream.range(0, 21)
                .mapToObj(i -> "https://oauth-redirect.googleusercontent.com/r/app-" + i)
                .toList();
        assertThrows(IllegalArgumentException.class, () -> service.configure(tooMany, false));
    }

    private static Map<String, String> queryParams(String location) {
        var query = URI.create(location).getRawQuery();
        return java.util.Arrays.stream(query.split("&"))
                .map(part -> part.split("=", 2))
                .collect(Collectors.toMap(
                        part -> part[0],
                        part -> URLDecoder.decode(part[1], StandardCharsets.UTF_8)));
    }

    private static String basicAuth(String clientId, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + ":" + URLEncoder.encode(secret, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
    }

    private static final class AdminTokens extends CenterTokenConfig {
        @Override
        public boolean acceptsAdmin(String candidate) {
            return "admin".equals(candidate);
        }
    }
}
