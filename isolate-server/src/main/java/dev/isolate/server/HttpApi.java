package dev.isolate.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The HTTP front end (docs/http-api.md), built on the JDK's own HTTP server so the jar stays
 * dependency-free. One virtual thread per request: a request that waits for a lock (pessimistic policy)
 * costs almost nothing while it waits.
 *
 * <p>This class only does HTTP: routing, authentication, size limits and rendering. All transaction
 * behavior lives in {@link TxService}.
 */
final class HttpApi implements AutoCloseable {
    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final long DRAIN_LIMIT_BYTES = 16L * 1024 * 1024;
    private static final String TX_PREFIX = "/v1/tx/";

    private final TxService service;
    private final McpHandler mcp;
    private final byte[] apiKey; // null: no auth
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    HttpApi(ServerConfig config, TxService service, McpHandler mcp) throws IOException {
        this.service = service;
        this.mcp = mcp;
        this.apiKey = config.apiKey() == null ? null : config.apiKey().getBytes(StandardCharsets.UTF_8);
        this.server = HttpServer.create(new InetSocketAddress(config.bind(), config.port()), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    void start() {
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ routing

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getPath();
            try {
                route(ex, method, path);
            } catch (ApiError e) {
                send(ex, e.status, e.body());
            } catch (IllegalArgumentException e) { // malformed JSON and similar
                send(ex, 400, ApiError.badRequest(e.getMessage()).body());
            } catch (RuntimeException e) {
                System.err.println("isolate: " + method + " " + path + " failed: " + e);
                send(ex, 500, new ApiError(500, "internal_error", String.valueOf(e.getMessage()), null, false).body());
            }
        }
    }

    private void route(HttpExchange ex, String method, String path) throws IOException {
        // Open endpoints: health checks and scraping must work without the API key.
        if (path.equals("/healthz") || path.equals("/readyz")) {
            requireMethod(method, "GET");
            boolean fenced = service.isolate().isFenced();
            send(ex, fenced ? 503 : 200, Map.of("status", fenced ? "fenced" : "ok",
                    "epoch", Long.toString(service.isolate().epoch()), "nodeId", service.isolate().nodeId()));
            return;
        }
        if (path.equals("/metrics")) {
            requireMethod(method, "GET");
            sendText(ex, 200, "text/plain; version=0.0.4; charset=utf-8", PrometheusMetrics.render(service.isolate()));
            return;
        }
        if (path.equals("/")) {
            send(ex, 200, Map.of("name", "isolate", "docs", "https://github.com/tathagata1010/isolate-tx",
                    "api", "/v1", "mcp", "/mcp", "health", "/healthz"));
            return;
        }

        authenticate(ex);
        if (path.equals("/mcp")) {
            handleMcp(ex, method);
            return;
        }
        if (path.equals("/v1/tx")) {
            requireMethod(method, "POST");
            send(ex, 201, service.begin(Json.parseObject(body(ex))));
            return;
        }
        if (path.equals("/v1/kv")) {
            requireMethod(method, "GET");
            send(ex, 200, service.get(query(ex, "key")));
            return;
        }
        if (path.equals("/v1/stats")) {
            requireMethod(method, "GET");
            send(ex, 200, service.stats());
            return;
        }
        if (path.startsWith(TX_PREFIX)) {
            String rest = path.substring(TX_PREFIX.length());
            int slash = rest.indexOf('/');
            String txId = slash < 0 ? rest : rest.substring(0, slash);
            String action = slash < 0 ? "" : rest.substring(slash + 1);
            if (action.isEmpty()) {
                requireMethod(method, "GET");
                send(ex, 200, service.status(txId));
                return;
            }
            requireMethod(method, "POST");
            Map<String, Object> req = Json.parseObject(body(ex));
            Map<String, Object> out = switch (action) {
                case "read" -> service.read(txId, req);
                case "write" -> service.write(txId, req);
                case "effects" -> service.effects(txId, req);
                case "tokens" -> service.tokens(txId, req);
                case "commit" -> service.commit(txId);
                case "abort" -> service.abort(txId);
                default -> throw new ApiError(404, "not_found", "no such endpoint: " + path, null, false);
            };
            send(ex, 200, out);
            return;
        }
        throw new ApiError(404, "not_found", "no such endpoint: " + path, null, false);
    }

    /** Streamable HTTP transport, JSON-response flavor: one JSON-RPC message in, one out (or 202). */
    private void handleMcp(HttpExchange ex, String method) throws IOException {
        if (!method.equals("POST")) {
            ex.getResponseHeaders().set("Allow", "POST");
            sendText(ex, 405, "text/plain; charset=utf-8", "This MCP endpoint accepts POST only (no SSE stream).");
            return;
        }
        Object message;
        try {
            message = Json.parse(body(ex));
        } catch (IllegalArgumentException e) {
            send(ex, 400, McpHandler.error(null, -32700, "parse error: " + e.getMessage()));
            return;
        }
        Map<String, Object> response = mcp.handle(message);
        if (response == null) {
            ex.sendResponseHeaders(202, -1);
            return;
        }
        send(ex, 200, response);
    }

    // ------------------------------------------------------------------ helpers

    private void authenticate(HttpExchange ex) {
        if (apiKey == null) {
            return;
        }
        String header = ex.getRequestHeaders().getFirst("Authorization");
        byte[] given = header != null && header.startsWith("Bearer ")
                ? header.substring(7).trim().getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (!MessageDigest.isEqual(apiKey, given)) { // constant time
            throw new ApiError(401, "unauthorized", "missing or invalid API key (send Authorization: Bearer <key>)",
                    null, false);
        }
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new ApiError(405, "method_not_allowed", "use " + expected, null, false);
        }
    }

    private static String body(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            String length = ex.getRequestHeaders().getFirst("Content-Length");
            if (length != null) {
                try {
                    if (Long.parseLong(length.trim()) > MAX_BODY_BYTES) {
                        discard(in);
                        throw tooLarge();
                    }
                } catch (NumberFormatException ignored) {
                    // fall through to the bounded read
                }
            }
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                discard(in);
                throw tooLarge();
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    // Linux resets a socket closed with unread input, which would drop the 413 before the client reads it.
    private static void discard(InputStream in) throws IOException {
        byte[] buffer = new byte[8192];
        long left = DRAIN_LIMIT_BYTES;
        int n;
        while (left > 0 && (n = in.read(buffer, 0, (int) Math.min(buffer.length, left))) > 0) {
            left -= n;
        }
    }

    private static ApiError tooLarge() {
        return new ApiError(413, "too_large", "request body is larger than 4 MiB", null, false);
    }

    private static String query(HttpExchange ex, String name) {
        String q = ex.getRequestURI().getRawQuery();
        if (q != null) {
            for (String part : q.split("&")) {
                int eq = part.indexOf('=');
                String k = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8);
                if (k.equals(name)) {
                    return eq < 0 ? "" : URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
        }
        throw ApiError.badRequest("query parameter '" + name + "' is required");
    }

    private static void send(HttpExchange ex, int status, Map<String, Object> body) throws IOException {
        sendText(ex, status, "application/json; charset=utf-8", Json.write(body));
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
