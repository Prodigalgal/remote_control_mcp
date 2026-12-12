package com.prodigalgal.remotecontrolmcp.center;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OAuthClientServiceTest {
    private static final String RESOURCE = "https://remote-control-mcp-center.example.com";
    private static final String GEMINI_A_REDIRECT =
            "https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-account-a";
    private static final String GEMINI_B_REDIRECT =
            "https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-account-b";
    private static final String CUSTOM_WEB_REDIRECT = "https://app.partner.example/oauth/callback";
    private static final String LOCAL_PKCE_REDIRECT = "http://127.0.0.1:8765/callback";

    @Test
    void supportsMultipleIndependentClientsIncludingTwoGoogleAccountsAndLocalPkce() throws Exception {
        var config = new CenterOAuthConfig(Map.of(
                "RCM_CENTER_OAUTH_ENABLED", "true",
                "RCM_CENTER_PUBLIC_BASE_URL", RESOURCE));
        var principals = new McpPrincipalService();
        var bootstrap = principals.issue(new McpPrincipalService.IssueRequest(
                "owner", "Multi Client", 3600L, Set.of("mcp:read", "mcp:execute"),
                Map.of("machine-a", Set.of("command", "files"))));
        var oauthClients = new OAuthClientService(config);
        var oauthService = new McpOAuthService(config, principals, oauthClients);
        var oauthController = new McpOAuthController(config, oauthService);

        try (var audit = new AuditService(null, false); var async = new CenterAsyncExecutor()) {
            var beans = new StaticListableBeanFactory();
            beans.addBean("audit", audit);
            beans.addBean("oauthClients", oauthClients);
            beans.addBean("oauth", oauthService);
            var admin = new AdminController(new AdminTokens(), null, null, principals, null, null, null, null, async,
                    null, null, null, beans.getBeanProvider(AuditService.class), null, null, null, null,
                    beans.getBeanProvider(OAuthClientService.class),
                    beans.getBeanProvider(McpOAuthService.class));

            // Create two independent Gemini account clients + one public local PKCE client.
            var respA = admin.createOAuthClient("Bearer admin", new AdminController.CreateOAuthClientRequest(
                    "Gemini 个人号", "confidential", List.of(GEMINI_A_REDIRECT), List.of(), "reuse"))
                    .get(1, TimeUnit.SECONDS);
            assertEquals(201, respA.getStatusCode().value());
            var bodyA = (Map<?, ?>) respA.getBody();
            var clientIdA = (String) bodyA.get("client_id");
            var secretA = (String) bodyA.get("client_secret");
            assertTrue(clientIdA.startsWith("rcm-oauth-"));
            assertNotNull(secretA);

            var respB = admin.createOAuthClient("Bearer admin", new AdminController.CreateOAuthClientRequest(
                    "Gemini 工作号", "confidential", List.of(GEMINI_B_REDIRECT), List.of(), "reuse"))
                    .get(1, TimeUnit.SECONDS);
            assertEquals(201, respB.getStatusCode().value());
            var bodyB = (Map<?, ?>) respB.getBody();
            var clientIdB = (String) bodyB.get("client_id");
            var secretB = (String) bodyB.get("client_secret");
            assertNotEquals(clientIdA, clientIdB);
            assertNotEquals(secretA, secretB);

            var respLocal = admin.createOAuthClient("Bearer admin", new AdminController.CreateOAuthClientRequest(
                    "本地 CLI", "public", List.of(LOCAL_PKCE_REDIRECT), List.of(), "rotate"))
                    .get(1, TimeUnit.SECONDS);
            assertEquals(201, respLocal.getStatusCode().value());
            var bodyLocal = (Map<?, ?>) respLocal.getBody();
            var clientIdLocal = (String) bodyLocal.get("client_id");
            assertNull(bodyLocal.get("client_secret"));

            // Consent page renders each client's custom display_name and CSP origins cleanly.
            var verifier = "multi-account-verifier-with-more-than-forty-three-characters";
            var challenge = sha256B64Url(verifier);
            var pageA = (String) oauthController.authorizePage(clientIdA, GEMINI_A_REDIRECT, "code",
                    "mcp:read offline_access", "st-a", challenge, "S256", RESOURCE + "/mcp").getBody();
            assertTrue(pageA.contains("Gemini 个人号 正在请求"));
            assertTrue(pageA.contains("https://*.googleusercontent.com"));
            assertEquals(400, oauthController.authorizePage(clientIdA, GEMINI_B_REDIRECT, "code",
                    "mcp:read", "st-cross", challenge, "S256", RESOURCE + "/mcp").getStatusCode().value());

            // Complete OAuth exchange for both accounts independently.
            var tokenA = exchange(oauthController, clientIdA, secretA, GEMINI_A_REDIRECT, challenge, verifier, bootstrap.token());
            var tokenB = exchange(oauthController, clientIdB, secretB, GEMINI_B_REDIRECT, challenge, verifier, bootstrap.token());
            assertEquals("bearer", tokenA.tokenType());
            assertTrue(oauthService.resolve(tokenA.accessToken()).isPresent());
            assertTrue(oauthService.resolve(tokenB.accessToken()).isPresent());

            // Public local PKCE client exchanges without client_secret and rotates refresh tokens.
            var tokenLocal = exchange(oauthController, clientIdLocal, null, LOCAL_PKCE_REDIRECT, challenge, verifier, bootstrap.token());
            assertEquals("Bearer", tokenLocal.tokenType());
            var refreshedLocal = (McpOAuthService.TokenResponse) oauthController.token("refresh_token",
                    clientIdLocal, null, null, null, null, null, tokenLocal.refreshToken(), RESOURCE + "/mcp").getBody();
            assertNotEquals(tokenLocal.refreshToken(), refreshedLocal.refreshToken());

            // Rotating account A's secret or deleting account A MUST NOT affect account B.
            var rotatedA = (Map<?, ?>) admin.rotateOAuthClientSecret("Bearer admin", clientIdA)
                    .get(1, TimeUnit.SECONDS).getBody();
            assertNotEquals(secretA, rotatedA.get("client_secret"));
            assertEquals(400, oauthController.token("refresh_token", clientIdA, secretA, null,
                    null, null, null, tokenA.refreshToken(), RESOURCE + "/mcp").getStatusCode().value());
            assertEquals(200, oauthController.token("refresh_token", clientIdB, secretB, null,
                    null, null, null, tokenB.refreshToken(), RESOURCE + "/mcp").getStatusCode().value());

            var deletedA = (Map<?, ?>) admin.deleteOAuthClient("Bearer admin", clientIdA)
                    .get(1, TimeUnit.SECONDS).getBody();
            assertEquals(true, deletedA.get("deleted"));
            assertTrue(oauthService.resolve(tokenA.accessToken()).isEmpty());
            assertTrue(oauthService.resolve(tokenB.accessToken()).isPresent());

            var inventory = (Map<?, ?>) admin.listOAuthClients("Bearer admin").get(1, TimeUnit.SECONDS).getBody();
            assertEquals(true, inventory.get("dcr_enabled"));
            assertEquals(2, ((List<?>) inventory.get("clients")).size());
        }
    }

    @Test
    void rfc7591DcrRegistersValidClientsEnforcesToggleRateLimitAndRedirectSafety() throws Exception {
        var config = new CenterOAuthConfig(Map.of(
                "RCM_CENTER_OAUTH_ENABLED", "true",
                "RCM_CENTER_PUBLIC_BASE_URL", RESOURCE));
        var principals = new McpPrincipalService();
        var bootstrap = principals.issue(new McpPrincipalService.IssueRequest(
                "owner", "DCR User", 3600L, Set.of("mcp:read", "mcp:execute"),
                Map.of("machine-a", Set.of("command"))));
        var oauthClients = new OAuthClientService(config);
        var oauthService = new McpOAuthService(config, principals, oauthClients);
        var oauthController = new McpOAuthController(config, oauthService);
        var mvc = MockMvcBuilders.standaloneSetup(oauthController).build();

        // DCR enabled by default -> POST /oauth/register succeeds with HTTP 201.
        var regResp = mvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"client_name":"Claude Desktop","redirect_uris":["https://claude.ai/api/mcp/auth_callback"],"token_endpoint_auth_method":"none"}
                        """))
                .andReturn().getResponse();
        assertEquals(201, regResp.getStatus(), regResp.getContentAsString());
        assertTrue(regResp.getContentAsString().contains("\"client_id\":\"rcm-dcr-"));
        assertTrue(regResp.getContentAsString().contains("\"token_endpoint_auth_method\":\"none\""));
        assertFalse(regResp.getContentAsString().contains("client_secret"));

        var registered = oauthClients.inventory().clients().stream()
                .filter(c -> "dcr".equals(c.registrationSource())).findFirst().orElseThrow();
        var verifier = "dcr-pkce-verifier-with-more-than-forty-three-characters-long";
        var challenge = sha256B64Url(verifier);
        var token = exchange(oauthController, registered.clientId(), null,
                "https://claude.ai/api/mcp/auth_callback", challenge, verifier, bootstrap.token());
        assertTrue(oauthService.resolve(token.accessToken()).isPresent());

        // Rejects insecure non-loopback HTTP, wildcards, and query strings.
        for (var badUri : List.of(
                "http://evil.example/callback",
                "https://claude.ai/*",
                "https://claude.ai/callback?next=evil",
                "javascript:alert(1)")) {
            var bad = mvc.perform(post("/oauth/register")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"client_name\":\"Bad\",\"redirect_uris\":[\"" + badUri + "\"]}"))
                    .andReturn().getResponse();
            assertEquals(400, bad.getStatus(), "Expected 400 for " + badUri);
        }

        // Toggle DCR off live -> metadata drops registration_endpoint and POST /oauth/register returns 403.
        oauthClients.setDcrEnabled(false);
        assertFalse(((String) oauthController.authorizationServerMetadata().getBody()).contains("registration_endpoint"));
        var disabled = mvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Blocked\",\"redirect_uris\":[\"" + CUSTOM_WEB_REDIRECT + "\"]}"))
                .andReturn().getResponse();
        assertEquals(403, disabled.getStatus());

        // Re-enable and verify per-IP rate limit triggers HTTP 429 cleanly.
        oauthClients.setDcrEnabled(true);
        var hit429 = false;
        for (int i = 0; i < 20; i++) {
            var attempt = mvc.perform(post("/oauth/register")
                    .header("X-Forwarded-For", "198.51.100.77")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"client_name\":\"Burst " + i + "\",\"redirect_uris\":[\"" + CUSTOM_WEB_REDIRECT + "\"]}"))
                    .andReturn().getResponse();
            if (attempt.getStatus() == 429) {
                hit429 = true;
                break;
            }
            assertEquals(201, attempt.getStatus());
        }
        assertTrue(hit429, "Expected per-IP DCR rate limit to return HTTP 429");
    }

    private static McpOAuthService.TokenResponse exchange(McpOAuthController controller, String clientId,
                                                          String clientSecret, String redirectUri,
                                                          String challenge, String verifier,
                                                          String bootstrapToken) {
        var auth = controller.authorize(clientId, redirectUri, "code", "mcp:read offline_access",
                "state-1", challenge, "S256", RESOURCE + "/mcp", bootstrapToken);
        assertEquals(302, auth.getStatusCode().value());
        var query = URI.create(auth.getHeaders().getFirst("Location")).getRawQuery();
        var params = java.util.Arrays.stream(query.split("&"))
                .map(part -> part.split("=", 2))
                .collect(Collectors.toMap(p -> p[0], p -> URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
        var code = params.get("code");
        ResponseEntity<?> exchanged;
        if (clientSecret != null) {
            var basic = "Basic " + Base64.getEncoder().encodeToString((URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                    + ":" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
            exchanged = controller.token("authorization_code", null, null, basic,
                    redirectUri, code, verifier, null, RESOURCE + "/mcp");
        } else {
            exchanged = controller.token("authorization_code", clientId, null, null,
                    redirectUri, code, verifier, null, RESOURCE + "/mcp");
        }
        assertEquals(200, exchanged.getStatusCode().value());
        return (McpOAuthService.TokenResponse) exchanged.getBody();
    }

    private static String sha256B64Url(String value) throws Exception {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII)));
    }

    private static final class AdminTokens extends CenterTokenConfig {
        @Override
        public boolean acceptsAdmin(String candidate) {
            return "admin".equals(candidate);
        }
    }
}
