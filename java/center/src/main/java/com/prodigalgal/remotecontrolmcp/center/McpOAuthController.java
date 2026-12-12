package com.prodigalgal.remotecontrolmcp.center;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Vendor-agnostic OAuth 2.1 authorization-code bridge for MCP clients.
 *
 * <p>Supports Console pre-registered clients (multiple Google/Gemini accounts
 * and custom web/desktop apps), RFC 7591 dynamic client registration (Claude,
 * Cursor, VS Code, etc.), and built-in CIMD profiles (ChatGPT). The consent
 * page validates an existing Console-issued RCM Token locally and exchanges it
 * for short-lived OAuth tokens without creating a second user directory.</p>
 */
@RestController
public final class McpOAuthController {
    private static final Logger LOG = Logger.getLogger(McpOAuthController.class.getName());

    private final CenterOAuthConfig config;
    private final McpOAuthService oauth;

    public McpOAuthController(CenterOAuthConfig config, McpOAuthService oauth) {
        this.config = config;
        this.oauth = oauth;
    }

    @GetMapping(value = "/.well-known/oauth-protected-resource", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> protectedResourceMetadata() {
        return protectedResourceMetadata(config.resource());
    }

    @GetMapping(value = "/.well-known/oauth-protected-resource/mcp", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> mcpProtectedResourceMetadata() {
        return protectedResourceMetadata(config.mcpResource());
    }

    private ResponseEntity<?> protectedResourceMetadata(String resource) {
        if (!oauth.isEnabledAndConfigured()) return ResponseEntity.notFound().build();
        var body = new LinkedHashMap<String, Object>();
        body.put("resource", resource);
        body.put("authorization_servers", List.of(config.issuer()));
        body.put("bearer_methods_supported", List.of("header"));
        body.put("scopes_supported", metadataScopes());
        return json(body);
    }

    @GetMapping(value = "/.well-known/oauth-authorization-server", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> authorizationServerMetadata() {
        if (!oauth.isEnabledAndConfigured()) return ResponseEntity.notFound().build();
        var body = new LinkedHashMap<String, Object>();
        body.put("issuer", config.issuer());
        body.put("authorization_response_iss_parameter_supported", true);
        body.put("authorization_endpoint", config.authorizationEndpoint());
        body.put("token_endpoint", config.tokenEndpoint());
        if (oauth.isDcrEnabled()) {
            body.put("registration_endpoint", config.registrationEndpoint());
        }
        body.put("response_types_supported", List.of("code"));
        body.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        body.put("client_id_metadata_document_supported", true);
        body.put("token_endpoint_auth_methods_supported",
                List.of("none", "client_secret_basic", "client_secret_post"));
        body.put("code_challenge_methods_supported", List.of("S256"));
        body.put("scopes_supported", metadataScopes());
        return json(body);
    }

    /** Standard RFC 7591 Dynamic Client Registration for MCP clients (Claude, Cursor, VS Code, etc.). */
    @PostMapping(value = "/oauth/register", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> registerClient(@RequestBody(required = false) DcrRequest request,
                                            HttpServletRequest httpRequest) {
        if (!oauth.isEnabledAndConfigured()) {
            return errorJson("temporarily_unavailable", "OAuth is not enabled", HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (!oauth.isDcrEnabled()) {
            return errorJson("registration_not_supported", "Dynamic client registration is disabled", HttpStatus.FORBIDDEN);
        }
        var body = request == null ? new DcrRequest(null, List.of(), null, null, null) : request;
        try {
            var registered = oauth.registerDynamicClient(
                    body.clientName(),
                    body.redirectUris(),
                    body.tokenEndpointAuthMethod(),
                    body.grantTypes(),
                    body.responseTypes(),
                    clientIp(httpRequest));
            var payload = new LinkedHashMap<String, Object>();
            payload.put("client_id", registered.clientId());
            if (registered.clientSecret() != null) {
                payload.put("client_secret", registered.clientSecret());
                payload.put("client_secret_expires_at", registered.clientSecretExpiresAt());
            }
            payload.put("client_id_issued_at", registered.clientIdIssuedAt());
            payload.put("client_name", registered.clientName());
            payload.put("redirect_uris", registered.redirectUris());
            payload.put("grant_types", registered.grantTypes());
            payload.put("response_types", registered.responseTypes());
            payload.put("token_endpoint_auth_method", registered.tokenEndpointAuthMethod());
            return ResponseEntity.status(HttpStatus.CREATED)
                    .cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(toJson(payload));
        } catch (OAuthClientService.RateLimitException exception) {
            LOG.warning("OAuth DCR rate limited");
            return errorJson("temporarily_unavailable", exception.getMessage(), HttpStatus.TOO_MANY_REQUESTS);
        } catch (SecurityException exception) {
            return errorJson("registration_not_supported", exception.getMessage(), HttpStatus.FORBIDDEN);
        } catch (IllegalArgumentException exception) {
            return errorJson("invalid_client_metadata", exception.getMessage(), HttpStatus.BAD_REQUEST);
        } catch (IllegalStateException exception) {
            return errorJson("server_error", exception.getMessage(), HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    /**
     * The browser-facing consent page.  It intentionally has no script and
     * no external resources so a token cannot be sent to a third party.
     */
    @GetMapping(value = "/oauth/authorize", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<?> authorizePage(
            @RequestParam(name = "client_id", required = false) String client_id,
            @RequestParam(name = "redirect_uri", required = false) String redirect_uri,
            @RequestParam(name = "response_type", required = false) String response_type,
            @RequestParam(name = "scope", required = false) String scope,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "code_challenge", required = false) String code_challenge,
            @RequestParam(name = "code_challenge_method", required = false) String code_challenge_method,
            @RequestParam(name = "resource", required = false) String resource) {
        if (!oauth.isEnabledAndConfigured()) return html(HttpStatus.NOT_FOUND,
                errorPage("OAuth 未启用", "当前 Center 尚未启用 OAuth 连接。"));
        var validation = validateAuthorizeRequest(client_id, redirect_uri, response_type,
                code_challenge, code_challenge_method, resource, state);
        if (validation != null) return validation;
        return html(HttpStatus.OK, form(client_id, redirect_uri, response_type, scope, state,
                code_challenge, code_challenge_method, resource));
    }

    @PostMapping(value = "/oauth/authorize", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<?> authorize(
            @RequestParam(name = "client_id", required = false) String client_id,
            @RequestParam(name = "redirect_uri", required = false) String redirect_uri,
            @RequestParam(name = "response_type", required = false) String response_type,
            @RequestParam(name = "scope", required = false) String scope,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "code_challenge", required = false) String code_challenge,
            @RequestParam(name = "code_challenge_method", required = false) String code_challenge_method,
            @RequestParam(name = "resource", required = false) String resource,
            @RequestParam(name = "rcm_token", required = false) String rcm_token) {
        if (!oauth.isEnabledAndConfigured()) return errorJson("temporarily_unavailable", "OAuth 未启用", HttpStatus.SERVICE_UNAVAILABLE);
        var validation = validateAuthorizeRequest(client_id, redirect_uri, response_type,
                code_challenge, code_challenge_method, resource, state);
        if (validation != null) return validation;
        if (rcm_token == null || rcm_token.isBlank()) {
            return html(HttpStatus.BAD_REQUEST, form(client_id, redirect_uri, response_type, scope, state,
                    code_challenge, code_challenge_method, resource, "请输入 Console 签发的 RCM 连接凭证。"));
        }
        try {
            var issued = oauth.issueAuthorizationCode(client_id, redirect_uri, code_challenge,
                    code_challenge_method, scope, resource, rcm_token);
            var callback = callback(redirect_uri, state, Map.of("code", issued.code(), "iss", config.issuer()));
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, callback)
                    .cacheControl(CacheControl.noStore())
                    .build();
        } catch (McpOAuthService.OAuthException exception) {
            LOG.warning("OAuth authorize rejected: error=" + exception.error()
                    + " client_id=" + safeLogValue(client_id));
            return redirectOrError(redirect_uri, state, exception.error(), safeMessage(exception));
        } catch (SecurityException exception) {
            LOG.warning("OAuth authorize rejected bootstrap token: client_id=" + safeLogValue(client_id));
            return html(HttpStatus.UNAUTHORIZED, form(client_id, redirect_uri, response_type, scope, state,
                    code_challenge, code_challenge_method, resource,
                    "RCM 连接凭证无效、已撤销或已过期。请确认粘贴的是 Console 签发的连接凭证（而非 Admin Token 或 OAuth Client Secret）。"));
        } catch (RuntimeException exception) {
            LOG.warning("OAuth authorize failed: type=" + exception.getClass().getSimpleName()
                    + " client_id=" + safeLogValue(client_id));
            return redirectOrError(redirect_uri, state, "server_error", "授权服务暂时不可用");
        }
    }

    @PostMapping(value = "/oauth/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> token(
            @RequestParam(name = "grant_type", required = false) String grant_type,
            @RequestParam(name = "client_id", required = false) String client_id,
            @RequestParam(name = "client_secret", required = false) String client_secret,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "redirect_uri", required = false) String redirect_uri,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "code_verifier", required = false) String code_verifier,
            @RequestParam(name = "refresh_token", required = false) String refresh_token,
            @RequestParam(name = "resource", required = false) String resource) {
        if (!oauth.isEnabledAndConfigured()) return errorJson("temporarily_unavailable", "OAuth 未启用", HttpStatus.SERVICE_UNAVAILABLE);
        var credentials = clientCredentials(client_id, client_secret, authorization);
        if (credentials == null || !oauth.authenticateClient(credentials.clientId(), credentials.secret())
                || (authorization != null && !oauth.isConfidentialClient(credentials.clientId()))) {
            LOG.warning("OAuth token client authentication failed: grant_type=" + safeLogValue(grant_type)
                    + " client_id=" + safeLogValue(credentials == null ? client_id : credentials.clientId()));
            var response = ResponseEntity.status(authorization == null ? HttpStatus.BAD_REQUEST : HttpStatus.UNAUTHORIZED)
                    .cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON);
            if (authorization != null) response.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"oauth/token\"");
            return response.body(Map.of("error", "invalid_client", "error_description", "OAuth client authentication failed"));
        }
        try {
            McpOAuthService.TokenResponse response;
            if ("authorization_code".equals(grant_type)) {
                response = oauth.exchangeAuthorizationCode(credentials.clientId(), redirect_uri, code, code_verifier, resource);
            } else if ("refresh_token".equals(grant_type)) {
                response = oauth.refresh(credentials.clientId(), refresh_token, resource);
            } else {
                return errorJson("unsupported_grant_type", "仅支持 authorization_code 或 refresh_token", HttpStatus.BAD_REQUEST);
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
        } catch (McpOAuthService.OAuthException exception) {
            LOG.warning("OAuth token rejected: error=" + exception.error()
                    + " grant_type=" + safeLogValue(grant_type)
                    + " client_id=" + safeLogValue(credentials.clientId()));
            return errorJson(exception.error(), safeMessage(exception), HttpStatus.BAD_REQUEST);
        } catch (RuntimeException exception) {
            LOG.warning("OAuth token failed: type=" + exception.getClass().getSimpleName()
                    + " grant_type=" + safeLogValue(grant_type)
                    + " client_id=" + safeLogValue(credentials.clientId()));
            return errorJson("invalid_grant", "授权请求无效", HttpStatus.BAD_REQUEST);
        }
    }

    private ResponseEntity<?> validateAuthorizeRequest(String clientId, String redirectUri,
                                                              String responseType, String codeChallenge,
                                                              String codeChallengeMethod, String resource, String state) {
        if (!oauth.validClientRedirect(clientId, redirectUri)) {
            return html(HttpStatus.BAD_REQUEST, errorPage("OAuth 请求无效", "client_id 或 redirect_uri 不在允许范围内。"));
        }
        if (!"code".equals(responseType) || codeChallenge == null || codeChallenge.isBlank()
                || !"S256".equalsIgnoreCase(codeChallengeMethod) || !config.validResource(resource)) {
            return redirectOrError(redirectUri, state, "invalid_request", "response_type、PKCE 或 resource 参数无效");
        }
        return null;
    }

    private ResponseEntity<?> redirectOrError(String redirectUri, String state, String error, String description) {
        if (oauth.validRedirectUri(redirectUri)) {
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, callback(redirectUri, state,
                            Map.of("error", error, "error_description", description, "iss", config.issuer())))
                    .cacheControl(CacheControl.noStore()).build();
        }
        return errorJson(error, description, HttpStatus.BAD_REQUEST);
    }

    private static String callback(String redirectUri, String state, Map<String, String> parameters) {
        var result = new StringBuilder(redirectUri);
        var separator = redirectUri.contains("?") ? '&' : '?';
        for (var entry : parameters.entrySet()) {
            result.append(separator).append(entry.getKey()).append('=')
                    .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
            separator = '&';
        }
        if (state != null && !state.isBlank()) {
            result.append(separator).append("state=").append(URLEncoder.encode(state, StandardCharsets.UTF_8));
        }
        return result.toString();
    }

    private static ClientCredentials clientCredentials(String clientId, String secret, String authorization) {
        if (authorization == null) return new ClientCredentials(clientId, secret);
        if (secret != null || authorization.length() > 8192) return null;
        var parts = authorization.trim().split("\\s+", 2);
        if (parts.length != 2 || !"Basic".equalsIgnoreCase(parts[0])) return null;
        try {
            var decoded = new String(Base64.getDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            var separator = decoded.indexOf(':');
            if (separator < 0) return null;
            var basicId = URLDecoder.decode(decoded.substring(0, separator), StandardCharsets.UTF_8);
            var basicSecret = URLDecoder.decode(decoded.substring(separator + 1), StandardCharsets.UTF_8);
            if (clientId != null && !clientId.equals(basicId)) return null;
            return new ClientCredentials(basicId, basicSecret);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private record ClientCredentials(String clientId, String secret) { }

    private ResponseEntity<?> errorJson(String error, String description, HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", error, "error_description", description));
    }

    private ResponseEntity<String> json(Map<String, Object> body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(toJson(body));
    }

    private ResponseEntity<String> html(HttpStatus status, String body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .contentType(MediaType.TEXT_HTML).body(body);
    }

    private String form(String clientId, String redirectUri, String responseType, String scope,
                       String state, String codeChallenge, String codeChallengeMethod, String resource) {
        return form(clientId, redirectUri, responseType, scope, state, codeChallenge, codeChallengeMethod, resource, null);
    }

    private String form(String clientId, String redirectUri, String responseType, String scope,
                       String state, String codeChallenge, String codeChallengeMethod, String resource,
                       String errorMessage) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("client_id", clientId);
        fields.put("redirect_uri", redirectUri);
        fields.put("response_type", responseType);
        fields.put("scope", scope == null ? "" : scope);
        fields.put("state", state == null ? "" : state);
        fields.put("code_challenge", codeChallenge);
        fields.put("code_challenge_method", codeChallengeMethod);
        fields.put("resource", resource == null ? "" : resource);
        var hidden = new StringBuilder();
        fields.forEach((key, value) -> hidden.append("<input type=\"hidden\" name=\"")
                .append(htmlEscape(key)).append("\" value=\"")
                .append(htmlEscape(value)).append("\">"));
        // Chromium checks form-action across every hop of the POST redirect chain.
        // Validation has already allowed this callback; derive exact origins from
        // the callback plus any client-configured multi-hop origins.
        var clientName = htmlEscape(oauth.clientDisplayName(clientId));
        var formTargets = oauth.formActionOrigins(clientId, redirectUri).stream()
                .map(McpOAuthController::htmlEscape)
                .collect(Collectors.joining(" "));
        var errorBanner = errorMessage == null || errorMessage.isBlank() ? ""
                : "<p class=\"err\" role=\"alert\">" + htmlEscape(errorMessage) + "</p>";
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>连接 Remote Control MCP</title>"
                + "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; form-action 'self' "
                + formTargets + "; base-uri 'none'\">"
                + "<style>body{font-family:system-ui,sans-serif;max-width:560px;margin:12vh auto;padding:0 24px;color:#172033}main{border:1px solid #d8dee9;border-radius:16px;padding:28px;box-shadow:0 8px 30px #17203318}label{display:block;font-weight:600;margin:18px 0 8px}input{box-sizing:border-box;width:100%;padding:12px;border:1px solid #aeb8c8;border-radius:8px;font-size:16px}button{margin-top:22px;width:100%;padding:12px;border:0;border-radius:8px;background:#1463d8;color:#fff;font-size:16px;cursor:pointer}.muted{color:#5b6575;font-size:14px}.err{margin:14px 0 0;padding:10px 12px;border-radius:8px;background:#fef2f2;border:1px solid #fecaca;color:#b91c1c;font-size:14px}</style></head><body><main><h1>连接 Remote Control MCP</h1><p>" + clientName + " 正在请求访问你的 Remote Control 终端。请输入已分配给你的 RCM Token；Token 只用于本次授权，不会发送给 " + clientName + "。</p>" + errorBanner + "<form method=\"post\" action=\"/oauth/authorize\">"
                + hidden + "<label for=\"rcm_token\">RCM Token</label><input id=\"rcm_token\" name=\"rcm_token\" type=\"password\" autocomplete=\"off\" required maxlength=1024><p class=\"muted\">授权后 " + clientName + " 将使用短期 OAuth 令牌调用 MCP。你可以在 Center 中撤销该连接凭证。</p><button type=\"submit\">授权并返回 " + clientName + "</button></form></main></body></html>";
    }

    private static String clientIp(HttpServletRequest request) {
        if (request == null) return "unknown";
        var forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            var first = forwarded.split(",", 2)[0].trim();
            if (!first.isEmpty()) return first;
        }
        return request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
    }

    public record DcrRequest(
            @JsonProperty("client_name") String clientName,
            @JsonProperty("redirect_uris") List<String> redirectUris,
            @JsonProperty("token_endpoint_auth_method") String tokenEndpointAuthMethod,
            @JsonProperty("grant_types") List<String> grantTypes,
            @JsonProperty("response_types") List<String> responseTypes) {
    }

    private static String safeLogValue(String value) {
        if (value == null || value.isBlank()) return "<empty>";
        var cleaned = value.replaceAll("[\\r\\n\\t]", " ").trim();
        return cleaned.length() > 128 ? cleaned.substring(0, 128) : cleaned;
    }

    private static String errorPage(String title, String message) {
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>"
                + htmlEscape(title) + "</title></head><body style=\"font-family:system-ui,sans-serif;max-width:560px;margin:12vh auto;padding:0 24px\"><h1>"
                + htmlEscape(title) + "</h1><p>" + htmlEscape(message) + "</p></body></html>";
    }

    private List<String> metadataScopes() {
        var scopes = new ArrayList<>(config.scopes());
        if (!scopes.contains("offline_access")) scopes.add("offline_access");
        return List.copyOf(scopes);
    }

    private static String safeMessage(McpOAuthService.OAuthException exception) {
        return exception.getMessage() == null ? "OAuth request is invalid" : exception.getMessage();
    }

    private static String htmlEscape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String toJson(Map<String, Object> value) {
        var result = new StringBuilder("{");
        var first = true;
        for (var entry : value.entrySet()) {
            if (!first) result.append(',');
            first = false;
            result.append('"').append(jsonEscape(entry.getKey())).append("\":");
            result.append(jsonValue(entry.getValue()));
        }
        return result.append('}').toString();
    }

    private static String jsonValue(Object value) {
        if (value == null) return "null";
        if (value instanceof Boolean || value instanceof Number) return String.valueOf(value);
        if (value instanceof List<?> list) {
            return list.stream().map(item -> jsonValue(item)).collect(java.util.stream.Collectors.joining(",", "[", "]"));
        }
        return "\"" + jsonEscape(String.valueOf(value)) + "\"";
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }
}
