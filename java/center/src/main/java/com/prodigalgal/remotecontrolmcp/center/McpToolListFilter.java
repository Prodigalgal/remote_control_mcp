package com.prodigalgal.remotecontrolmcp.center;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.TypeRef;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.SequenceInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Dynamically filters MCP {@code tools/list} responses per authenticated credential
 * and authorized machines' advertised capabilities so AI models only see the tools
 * their token grants, scopes, and target machines actually support.
 *
 * <p>Non-{@code tools/list} requests (including large {@code tools/call} payloads)
 * bypass response buffering completely. Both JSON and Streamable HTTP SSE responses
 * (sync or Servlet Async) are supported.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class McpToolListFilter extends OncePerRequestFilter {
    private static final int MAX_PEEK_BYTES = 4096;
    private static final TypeRef<Map<String, Object>> MAP_TYPE = new TypeRef<>() {};

    private final McpAuthenticationService authentication;
    private final McpAccessService access;
    private final AgentRegistry agents;

    @Autowired
    public McpToolListFilter(McpAuthenticationService authentication, McpAccessService access,
                             ObjectProvider<AgentRegistry> agentsProvider) {
        this(authentication, access, agentsProvider == null ? null : agentsProvider.getIfAvailable());
    }

    public McpToolListFilter(McpAuthenticationService authentication, McpAccessService access) {
        this(authentication, access, (AgentRegistry) null);
    }

    McpToolListFilter(McpAuthenticationService authentication, McpAccessService access, AgentRegistry agents) {
        this.authentication = authentication;
        this.access = access;
        this.agents = agents;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !"/mcp".equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_PEEK_BYTES) {
            filterChain.doFilter(request, response);
            return;
        }
        var bearer = bearerValue(request.getHeader("Authorization"));
        if (bearer.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }
        var peeked = readUpTo(request.getInputStream(), MAX_PEEK_BYTES + 1);
        if (peeked.length > MAX_PEEK_BYTES) {
            filterChain.doFilter(new PrefixedBodyRequestWrapper(request, peeked), response);
            return;
        }
        if (!isToolsListRequest(peeked)) {
            filterChain.doFilter(new CachedBodyRequestWrapper(request, peeked, null), response);
            return;
        }
        var principal = authentication.resolve(bearer);
        if (principal.isEmpty()) {
            filterChain.doFilter(new CachedBodyRequestWrapper(request, peeked, null), response);
            return;
        }
        var allowedTools = allowedToolsFor(principal.get());
        var filteringResponse = new ToolListFilteringResponseWrapper(response, allowedTools);
        var wrappedRequest = new CachedBodyRequestWrapper(request, peeked, filteringResponse);
        try {
            filterChain.doFilter(wrappedRequest, filteringResponse);
        } finally {
            if (!wrappedRequest.isAsyncStarted()) {
                filteringResponse.flushFiltered();
            }
        }
    }

    /**
     * Resolve visible tools for {@code tools/list}. When at least one authorized
     * machine is registered, intersect each authorized machine's granted tools
     * with its advertised capabilities so headless servers never waste model
     * context on desktop/browser schemas; when no authorized machine is
     * registered yet, fall back conservatively to token grants and scopes.
     */
    Set<String> allowedToolsFor(McpPrincipal principal) {
        var origin = principal.taskOrigin("tools-list");
        var scopes = principal.scopes();
        var authorizedMachines = agents == null ? List.<MachineView>of()
                : agents.listAllMachines(Instant.now()).stream()
                        .filter(machine -> access.canReadMachine(origin, machine.id()))
                        .toList();
        if (authorizedMachines.isEmpty()) {
            var grantedBuckets = access.grantedToolsForToken(origin);
            return Set.copyOf(McpAccessService.visibleMcpTools(grantedBuckets, scopes, null));
        }
        var allowed = new LinkedHashSet<String>();
        if (scopes == null || scopes.isEmpty() || scopes.contains("mcp:read")) {
            allowed.add("machines");
        }
        for (var machine : authorizedMachines) {
            var buckets = access.grantedToolsForMachine(origin, machine.id());
            allowed.addAll(McpAccessService.visibleMcpTools(buckets, scopes, machine.capabilities()));
        }
        return Set.copyOf(allowed);
    }

    static boolean isToolsListRequest(byte[] body) {
        if (body == null || body.length == 0) return false;
        var text = new String(body, StandardCharsets.UTF_8);
        if (!text.contains("tools/list")) return false;
        try {
            var parsed = McpJsonDefaults.getMapper().readValue(text, MAP_TYPE);
            return parsed != null && "tools/list".equals(parsed.get("method"));
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    static byte[] filterToolsListBody(byte[] raw, String contentType, Set<String> allowedTools) {
        if (raw == null || raw.length == 0) return raw;
        var isSse = contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
        if (isSse) {
            return filterSseBody(raw, allowedTools);
        }
        var filtered = filterJsonPayload(new String(raw, StandardCharsets.UTF_8), allowedTools);
        return filtered == null ? raw : filtered.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] filterSseBody(byte[] raw, Set<String> allowedTools) {
        var text = new String(raw, StandardCharsets.UTF_8);
        var output = new StringBuilder(text.length());
        var changed = false;
        int start = 0;
        while (start < text.length()) {
            int newline = text.indexOf('\n', start);
            int lineEnd = newline < 0 ? text.length() : newline;
            boolean hasCr = lineEnd > start && text.charAt(lineEnd - 1) == '\r';
            int contentEnd = hasCr ? lineEnd - 1 : lineEnd;
            var line = text.substring(start, contentEnd);
            if (line.startsWith("data:")) {
                var prefix = line.startsWith("data: ") ? "data: " : "data:";
                var payload = line.substring(prefix.length());
                var filtered = filterJsonPayload(payload, allowedTools);
                if (filtered != null) {
                    output.append(prefix).append(filtered);
                    changed = true;
                } else {
                    output.append(line);
                }
            } else {
                output.append(line);
            }
            if (hasCr) output.append('\r');
            if (newline >= 0) output.append('\n');
            start = newline < 0 ? text.length() : newline + 1;
        }
        return changed ? output.toString().getBytes(StandardCharsets.UTF_8) : raw;
    }

    private static String filterJsonPayload(String json, Set<String> allowedTools) {
        if (json == null || json.isBlank() || !json.contains("\"tools\"")) return null;
        try {
            var root = McpJsonDefaults.getMapper().readValue(json, MAP_TYPE);
            if (root == null) return null;
            if (!(root.get("result") instanceof Map<?, ?> rawResult)) return null;
            if (!(rawResult.get("tools") instanceof List<?> rawTools)) return null;
            var filteredTools = new ArrayList<Object>(rawTools.size());
            for (var item : rawTools) {
                if (item instanceof Map<?, ?> tool && tool.get("name") instanceof String name
                        && allowedTools.contains(name)) {
                    filteredTools.add(item);
                }
            }
            var updatedResult = new LinkedHashMap<String, Object>();
            rawResult.forEach((k, v) -> updatedResult.put(String.valueOf(k), v));
            updatedResult.put("tools", filteredTools);
            var updatedRoot = new LinkedHashMap<>(root);
            updatedRoot.put("result", updatedResult);
            return McpJsonDefaults.getMapper().writeValueAsString(updatedRoot);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static byte[] readUpTo(InputStream input, int maxBytes) throws IOException {
        var out = new ByteArrayOutputStream(Math.min(maxBytes, 512));
        var buffer = new byte[1024];
        int remaining = maxBytes;
        while (remaining > 0) {
            int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read < 0) break;
            out.write(buffer, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private static String bearerValue(String authorization) {
        if (authorization == null) return "";
        var parts = authorization.trim().split("\\s+", 2);
        return parts.length == 2 && "Bearer".equalsIgnoreCase(parts[0]) ? parts[1].trim() : "";
    }

    private static final class CachedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] body;
        private final ToolListFilteringResponseWrapper filteringResponse;
        private AsyncContext wrappedAsyncContext;

        CachedBodyRequestWrapper(HttpServletRequest request, byte[] body,
                                 ToolListFilteringResponseWrapper filteringResponse) {
            super(request);
            this.body = body;
            this.filteringResponse = filteringResponse;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new ByteArrayServletInputStream(body);
        }

        @Override
        public BufferedReader getReader() {
            var charset = getCharacterEncoding() == null ? StandardCharsets.UTF_8 : Charset.forName(getCharacterEncoding());
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }

        @Override
        public AsyncContext startAsync() {
            if (filteringResponse == null) return super.startAsync();
            this.wrappedAsyncContext = wrapAsync(super.startAsync(this, filteringResponse), filteringResponse);
            return this.wrappedAsyncContext;
        }

        @Override
        public AsyncContext startAsync(ServletRequest servletRequest, ServletResponse servletResponse) {
            if (filteringResponse == null) return super.startAsync(servletRequest, servletResponse);
            this.wrappedAsyncContext = wrapAsync(super.startAsync(servletRequest, filteringResponse), filteringResponse);
            return this.wrappedAsyncContext;
        }

        @Override
        public AsyncContext getAsyncContext() {
            return wrappedAsyncContext != null ? wrappedAsyncContext : super.getAsyncContext();
        }

        private static AsyncContext wrapAsync(AsyncContext delegate, ToolListFilteringResponseWrapper response) {
            delegate.addListener(new AsyncListener() {
                @Override public void onComplete(AsyncEvent event) {}
                @Override public void onStartAsync(AsyncEvent event) {}
                @Override public void onTimeout(AsyncEvent event) throws IOException { response.flushFiltered(); }
                @Override public void onError(AsyncEvent event) throws IOException { response.flushFiltered(); }
            });
            return new FilteringAsyncContext(delegate, response);
        }
    }

    private static final class PrefixedBodyRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] prefix;

        PrefixedBodyRequestWrapper(HttpServletRequest request, byte[] prefix) {
            super(request);
            this.prefix = prefix;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            var original = super.getInputStream();
            var combined = new SequenceInputStream(new ByteArrayInputStream(prefix), original);
            return new ServletInputStream() {
                private boolean eof = false;

                @Override
                public int read() throws IOException {
                    int b = combined.read();
                    if (b < 0) eof = true;
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = combined.read(b, off, len);
                    if (n < 0) eof = true;
                    return n;
                }

                @Override public boolean isFinished() { return eof; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener readListener) { original.setReadListener(readListener); }
            };
        }

        @Override
        public BufferedReader getReader() throws IOException {
            var charset = getCharacterEncoding() == null ? StandardCharsets.UTF_8 : Charset.forName(getCharacterEncoding());
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    private static final class ByteArrayServletInputStream extends ServletInputStream {
        private final ByteArrayInputStream delegate;

        ByteArrayServletInputStream(byte[] bytes) {
            this.delegate = new ByteArrayInputStream(bytes);
        }

        @Override public int read() { return delegate.read(); }
        @Override public int read(byte[] b, int off, int len) { return delegate.read(b, off, len); }
        @Override public boolean isFinished() { return delegate.available() == 0; }
        @Override public boolean isReady() { return true; }
        @Override public void setReadListener(ReadListener readListener) {}
    }

    private static final class ToolListFilteringResponseWrapper extends HttpServletResponseWrapper {
        private final Set<String> allowedTools;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        private final AtomicBoolean flushed = new AtomicBoolean(false);
        private ServletOutputStream outputStream;
        private PrintWriter writer;

        ToolListFilteringResponseWrapper(HttpServletResponse response, Set<String> allowedTools) {
            super(response);
            this.allowedTools = allowedTools;
        }

        @Override
        public ServletOutputStream getOutputStream() {
            if (outputStream == null) {
                outputStream = new ServletOutputStream() {
                    @Override public void write(int b) { buffer.write(b); }
                    @Override public void write(byte[] b, int off, int len) { buffer.write(b, off, len); }
                    @Override public boolean isReady() { return true; }
                    @Override public void setWriteListener(WriteListener writeListener) {}
                };
            }
            return outputStream;
        }

        @Override
        public PrintWriter getWriter() {
            if (writer == null) {
                var encoding = getCharacterEncoding();
                var charset = encoding == null || encoding.isBlank() || "ISO-8859-1".equalsIgnoreCase(encoding)
                        ? StandardCharsets.UTF_8 : Charset.forName(encoding);
                writer = new PrintWriter(new OutputStreamWriter(buffer, charset), false);
            }
            return writer;
        }

        @Override public void setContentLength(int len) {}
        @Override public void setContentLengthLong(long len) {}

        @Override
        public void flushBuffer() {
            if (writer != null) writer.flush();
        }

        @Override
        public void resetBuffer() {
            if (writer != null) writer.flush();
            buffer.reset();
        }

        void flushFiltered() throws IOException {
            if (!flushed.compareAndSet(false, true)) return;
            if (writer != null) writer.flush();
            var raw = buffer.toByteArray();
            var delegate = (HttpServletResponse) getResponse();
            if (raw.length == 0) return;
            var status = delegate.getStatus();
            var out = status >= 200 && status < 300
                    ? filterToolsListBody(raw, delegate.getContentType(), allowedTools)
                    : raw;
            delegate.setContentLength(out.length);
            var target = delegate.getOutputStream();
            target.write(out);
            target.flush();
        }
    }

    private static final class FilteringAsyncContext implements AsyncContext {
        private final AsyncContext delegate;
        private final ToolListFilteringResponseWrapper response;

        FilteringAsyncContext(AsyncContext delegate, ToolListFilteringResponseWrapper response) {
            this.delegate = delegate;
            this.response = response;
        }

        @Override public ServletRequest getRequest() { return delegate.getRequest(); }
        @Override public ServletResponse getResponse() { return response; }
        @Override public boolean hasOriginalRequestAndResponse() { return false; }
        @Override public void dispatch() { delegate.dispatch(); }
        @Override public void dispatch(String path) { delegate.dispatch(path); }
        @Override public void dispatch(ServletContext context, String path) { delegate.dispatch(context, path); }

        @Override
        public void complete() {
            try {
                response.flushFiltered();
            } catch (IOException ignored) {
                // Best effort flush before completing the async response.
            } finally {
                delegate.complete();
            }
        }

        @Override public void start(Runnable run) { delegate.start(run); }
        @Override public void addListener(AsyncListener listener) { delegate.addListener(listener); }
        @Override public void addListener(AsyncListener listener, ServletRequest req, ServletResponse res) {
            delegate.addListener(listener, req, res);
        }
        @Override public <T extends AsyncListener> T createListener(Class<T> clazz) throws ServletException {
            return delegate.createListener(clazz);
        }
        @Override public void setTimeout(long timeout) { delegate.setTimeout(timeout); }
        @Override public long getTimeout() { return delegate.getTimeout(); }
    }
}
