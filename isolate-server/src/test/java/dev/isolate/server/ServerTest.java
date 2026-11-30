package dev.isolate.server;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end tests over real HTTP against a real coordinator. */
class ServerTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<AutoCloseable> toClose = new ArrayList<>();
    private IsolateServer server;
    private String apiKey;

    @AfterEach
    void tearDown() throws Exception {
        for (int i = toClose.size() - 1; i >= 0; i--) {
            toClose.get(i).close();
        }
    }

    private IsolateServer start(ServerConfig config) throws IOException {
        server = IsolateServer.start(config);
        toClose.add(server);
        return server;
    }

    private record Res(int status, Map<String, Object> body, String raw) {
        @SuppressWarnings("unchecked")
        Map<String, Object> map(String field) {
            return (Map<String, Object>) body.get(field);
        }
    }

    private Res call(String method, String path, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : Json.write(body)));
        if (apiKey != null) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        Map<String, Object> parsed = r.body().startsWith("{") ? Json.parseObject(r.body()) : Map.of();
        return new Res(r.statusCode(), parsed, r.body());
    }

    private String begin(String agent, String isolation) throws Exception {
        Res r = call("POST", "/v1/tx", Map.of("agent", agent, "isolation", isolation));
        assertEquals(201, r.status(), r.raw());
        return (String) r.body().get("txId");
    }

    private void commitValue(String key, String value) throws Exception {
        String tx = begin("setup", "snapshot");
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/write", Map.of("writes", Map.of(key, value))).status());
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/commit", null).status());
    }

    private String read(String tx, String key) throws Exception {
        Res r = call("POST", "/v1/tx/" + tx + "/read", Map.of("keys", List.of(key)));
        assertEquals(200, r.status(), r.raw());
        return (String) r.map("values").get(key);
    }

    @Test
    void lostUpdateIsRejectedWithARetryableConflictAndRetryOfKeepsGoing() throws Exception {
        start(ServerConfig.forTests());
        commitValue("refunds/account-42", "10000");

        String a = begin("agent-a", "snapshot");
        String b = begin("agent-b", "snapshot");
        assertEquals("10000", read(a, "refunds/account-42"));
        assertEquals("10000", read(b, "refunds/account-42"));
        call("POST", "/v1/tx/" + a + "/write", Map.of("writes", Map.of("refunds/account-42", "3000")));
        call("POST", "/v1/tx/" + b + "/write", Map.of("writes", Map.of("refunds/account-42", "3000")));
        assertEquals(200, call("POST", "/v1/tx/" + a + "/commit", null).status());

        Res conflict = call("POST", "/v1/tx/" + b + "/commit", null);
        assertEquals(409, conflict.status(), conflict.raw());
        assertEquals("aborted", conflict.body().get("error"));
        assertEquals("WRITE_WRITE_CONFLICT", conflict.body().get("reason"));
        assertEquals(Boolean.TRUE, conflict.body().get("retryable"));

        Res retry = call("POST", "/v1/tx", Map.of("agent", "agent-b", "retryOf", b));
        assertEquals(201, retry.status());
        assertEquals(2L, retry.body().get("attempt"));
        String b2 = (String) retry.body().get("txId");
        assertEquals("3000", read(b2, "refunds/account-42"), "the retry sees agent A's refund");
        assertEquals(200, call("POST", "/v1/tx/" + b2 + "/commit", null).status());

        Res kv = call("GET", "/v1/kv?key=refunds/account-42", null);
        assertEquals("3000", kv.body().get("value"));
        Res stats = call("GET", "/v1/stats", null);
        assertEquals(1L, stats.body().get("retries"));
    }

    @Test
    void serializablePreventsWriteSkewOverHttp() throws Exception {
        start(ServerConfig.forTests());
        commitValue("oncall/alice", "on");
        commitValue("oncall/bob", "on");

        String alice = begin("alice", "serializable");
        String bob = begin("bob", "serializable");
        for (String tx : List.of(alice, bob)) {
            call("POST", "/v1/tx/" + tx + "/read", Map.of("keys", List.of("oncall/alice", "oncall/bob")));
        }
        call("POST", "/v1/tx/" + alice + "/write", Map.of("writes", Map.of("oncall/alice", "off")));
        call("POST", "/v1/tx/" + bob + "/write", Map.of("writes", Map.of("oncall/bob", "off")));
        assertEquals(200, call("POST", "/v1/tx/" + alice + "/commit", null).status());
        Res second = call("POST", "/v1/tx/" + bob + "/commit", null);
        assertEquals(409, second.status());
        assertEquals("READ_WRITE_CONFLICT", second.body().get("reason"));
    }

    @Test
    void readsSeeOwnWritesAndNullMeansAbsentOrDelete() throws Exception {
        start(ServerConfig.forTests());
        commitValue("k", "v");
        String tx = begin("agent", "snapshot");
        assertEquals("v", read(tx, "k"));
        java.util.HashMap<String, Object> writes = new java.util.HashMap<>();
        writes.put("k", null);
        writes.put("new", "x");
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/write", Map.of("writes", writes)).status());
        assertEquals(null, read(tx, "k"));
        assertEquals("x", read(tx, "new"));
        assertEquals(null, read(tx, "missing"));
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/commit", null).status());
        assertEquals(null, call("GET", "/v1/kv?key=k", null).body().get("value"));
    }

    @Test
    void apiKeyIsRequiredOnV1AndMcpButNotOnHealthAndMetrics() throws Exception {
        start(ServerConfig.forTests().withApiKey("s3cret"));
        assertEquals(401, call("POST", "/v1/tx", Map.of("agent", "a")).status());
        assertEquals(401, call("POST", "/mcp", Map.of("jsonrpc", "2.0", "id", 1, "method", "ping")).status());
        assertEquals(200, call("GET", "/healthz", null).status());
        assertEquals(200, call("GET", "/metrics", null).status());
        apiKey = "s3cret";
        assertEquals(201, call("POST", "/v1/tx", Map.of("agent", "a")).status());
    }

    @Test
    void effectsAreDeliveredOnlyAfterCommitSignedAndWithAStableIdempotencyKey() throws Exception {
        List<Map<String, String>> received = new CopyOnWriteArrayList<>();
        CountDownLatch delivered = new CountDownLatch(1);
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/refund", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(Map.of("body", body,
                    "key", ex.getRequestHeaders().getFirst("Idempotency-Key"),
                    "sig", ex.getRequestHeaders().getFirst("X-Isolate-Signature")));
            ex.sendResponseHeaders(204, -1);
            ex.close();
            delivered.countDown();
        });
        receiver.start();
        toClose.add(() -> receiver.stop(0));
        URI url = URI.create("http://127.0.0.1:" + receiver.getAddress().getPort() + "/refund");
        start(ServerConfig.forTests().withEffects(Map.of("issue-refund", url)).withWebhookSecret("whsec"));

        String aborted = begin("agent", "snapshot");
        call("POST", "/v1/tx/" + aborted + "/effects",
                Map.of("effects", List.of(Map.of("name", "issue-refund", "payload", "{\"amount\":1}"))));
        call("POST", "/v1/tx/" + aborted + "/abort", null);

        String tx = begin("agent", "snapshot");
        Res queued = call("POST", "/v1/tx/" + tx + "/effects",
                Map.of("effects", List.of(Map.of("name", "issue-refund", "payload", "{\"amount\":7000}"))));
        assertEquals(1L, queued.body().get("queued"));
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/commit", null).status());

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        assertTrue(server.isolate().awaitBackgroundIdle(java.time.Duration.ofSeconds(5)));
        assertEquals(1, received.size(), "the aborted transaction's effect was never sent");
        Map<String, String> call = received.get(0);
        assertEquals(tx + ":0", call.get("key"));
        assertTrue(call.get("body").contains("\\\"amount\\\":7000"), call.get("body"));
        assertEquals("sha256=" + WebhookEffect.sign("whsec".getBytes(StandardCharsets.UTF_8), call.get("body")),
                call.get("sig"));

        Res unknown = call("POST", "/v1/tx/" + begin("agent", "snapshot") + "/effects",
                Map.of("effects", List.of(Map.of("name", "send-email"))));
        assertEquals(422, unknown.status());
        assertEquals("unknown_effect", unknown.body().get("error"));
    }

    @Test
    void idleTransactionsAreAbortedSoACrashedAgentCannotHoldLocks() throws Exception {
        start(ServerConfig.forTests());
        Res r = call("POST", "/v1/tx", Map.of("agent", "crashy", "policy", "pessimistic", "idleTimeoutMs", 1000));
        String tx = (String) r.body().get("txId");
        call("POST", "/v1/tx/" + tx + "/write", Map.of("writes", Map.of("hot", "mine")));

        long deadline = System.currentTimeMillis() + 5_000;
        Res status;
        do {
            Thread.sleep(200);
            status = call("GET", "/v1/tx/" + tx, null);
        } while (!"ABORTED".equals(status.body().get("status")) && System.currentTimeMillis() < deadline);
        assertEquals("IDLE_TIMEOUT", status.body().get("reason"));

        Res late = call("POST", "/v1/tx/" + tx + "/commit", null);
        assertEquals(409, late.status());
        assertEquals("IDLE_TIMEOUT", late.body().get("reason"));
        assertEquals(Boolean.FALSE, late.body().get("retryable"));

        // The lock is free again: another pessimistic agent writes the key at once.
        Res other = call("POST", "/v1/tx", Map.of("agent", "next", "policy", "pessimistic", "lockTimeoutMs", 500));
        String next = (String) other.body().get("txId");
        assertEquals(200, call("POST", "/v1/tx/" + next + "/write", Map.of("writes", Map.of("hot", "next"))).status());
        assertEquals(200, call("POST", "/v1/tx/" + next + "/commit", null).status());
    }

    @Test
    void committedDataSurvivesARestart(@TempDir Path dir) throws Exception {
        start(ServerConfig.forTests().withDataDir(dir));
        commitValue("tickets/T-42", "triaged");
        commitValue("tickets/T-42", "resolved");
        server.close();
        toClose.remove(server);

        start(ServerConfig.forTests().withDataDir(dir));
        assertEquals(2, server.replayedTransactions());
        assertEquals("resolved", call("GET", "/v1/kv?key=tickets/T-42", null).body().get("value"));
        commitValue("tickets/T-42", "closed"); // and keeps committing after recovery
        assertEquals("closed", call("GET", "/v1/kv?key=tickets/T-42", null).body().get("value"));
    }

    @Test
    void errorsHaveStableCodes() throws Exception {
        start(ServerConfig.forTests());
        assertEquals("tx_not_found", call("POST", "/v1/tx/abc/read", Map.of("keys", List.of("k"))).body().get("error"));
        assertEquals("invalid_request", call("POST", "/v1/tx", "{not json").body().get("error"));
        assertEquals("invalid_request", call("POST", "/v1/tx", Map.of()).body().get("error"));
        assertEquals("invalid_request", call("POST", "/v1/tx", Map.of("agent", "a", "isolation", "chaos")).body().get("error"));
        String tx = begin("a", "snapshot");
        assertEquals(400, call("POST", "/v1/tx/" + tx + "/write", Map.of("writes", Map.of("k", 5))).status());
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/commit", null).status());
        assertEquals("not_active", call("POST", "/v1/tx/" + tx + "/write",
                Map.of("writes", Map.of("k", "v"))).body().get("error"));
        assertEquals(200, call("POST", "/v1/tx/" + tx + "/abort", null).status(), "abort after commit is a no-op");
        assertEquals(404, call("GET", "/nope", null).status());
        Res big = call("POST", "/v1/tx", "{\"agent\":\"" + "x".repeat(HttpApi.MAX_BODY_BYTES) + "\"}");
        assertEquals(413, big.status());
    }

    @Test
    void metricsAndHealthAreExposed() throws Exception {
        start(ServerConfig.forTests());
        commitValue("k", "v");
        Res health = call("GET", "/healthz", null);
        assertEquals("ok", health.body().get("status"));
        String metrics = call("GET", "/metrics", null).raw();
        assertTrue(metrics.contains("# TYPE isolate_commits_total counter"), metrics);
        assertTrue(metrics.contains("isolate_aborts_total{reason=\"WRITE_WRITE_CONFLICT\"} 0"), metrics);
        assertTrue(metrics.contains("isolate_up 1"), metrics);
    }

    @Test
    void mcpClientsCanRunATransactionWithToolsAndGetAHintOnConflict() throws Exception {
        start(ServerConfig.forTests());
        Res init = call("POST", "/mcp", Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
                "params", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test", "version", "1"))));
        assertEquals("2025-06-18", init.map("result").get("protocolVersion"));
        assertNotNull(init.map("result").get("instructions"));

        Res notification = call("POST", "/mcp", Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
        assertEquals(202, notification.status());

        Res list = call("POST", "/mcp", Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list"));
        String tools = Json.write(list.body());
        for (String name : List.of("begin_transaction", "read_keys", "write_keys", "queue_effect",
                "commit_transaction", "abort_transaction", "get_value")) {
            assertTrue(tools.contains("\"" + name + "\""), name);
        }

        String a = toolTx(tool(3, "begin_transaction", Map.of("agent", "claude-1")));
        String b = toolTx(tool(4, "begin_transaction", Map.of("agent", "claude-2")));
        tool(5, "read_keys", Map.of("tx_id", a, "keys", List.of("notes/plan")));
        tool(6, "read_keys", Map.of("tx_id", b, "keys", List.of("notes/plan")));
        tool(7, "write_keys", Map.of("tx_id", a, "writes", Map.of("notes/plan", "A's plan")));
        tool(8, "write_keys", Map.of("tx_id", b, "writes", Map.of("notes/plan", "B's plan")));
        Map<String, Object> ok = tool(9, "commit_transaction", Map.of("tx_id", a));
        assertEquals(Boolean.FALSE, ok.get("isError"));
        Map<String, Object> conflict = tool(10, "commit_transaction", Map.of("tx_id", b));
        assertEquals(Boolean.TRUE, conflict.get("isError"));
        String text = toolText(conflict);
        assertTrue(text.contains("WRITE_WRITE_CONFLICT") && text.contains("retry_of"), text);

        Map<String, Object> got = tool(11, "get_value", Map.of("key", "notes/plan"));
        assertTrue(toolText(got).contains("A's plan"));

        Res unknown = call("POST", "/mcp", Map.of("jsonrpc", "2.0", "id", 12, "method", "resources/list"));
        assertEquals(-32601L, unknown.map("error").get("code"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> tool(int id, String name, Map<String, Object> args) throws Exception {
        Res r = call("POST", "/mcp", Map.of("jsonrpc", "2.0", "id", id, "method", "tools/call",
                "params", Map.of("name", name, "arguments", args)));
        assertEquals(200, r.status(), r.raw());
        return (Map<String, Object>) r.body().get("result");
    }

    @SuppressWarnings("unchecked")
    private static String toolText(Map<String, Object> result) {
        return (String) ((List<Map<String, Object>>) result.get("content")).get(0).get("text");
    }

    private static String toolTx(Map<String, Object> result) {
        assertFalse((Boolean) result.get("isError"), toolText(result));
        return (String) Json.parseObject(toolText(result)).get("txId");
    }
}
