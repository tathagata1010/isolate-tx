package dev.isolate.server;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Model Context Protocol (MCP) server: exposes Isolate transactions as tools, so any MCP-capable agent
 * (Claude Code, Claude Desktop, Cursor, VS Code, agent frameworks) can share state safely without an SDK.
 *
 * <p>Transport-independent: {@link #handle} takes one parsed JSON-RPC 2.0 message and returns the
 * response, or {@code null} for notifications. {@link HttpApi} serves it at {@code POST /mcp}
 * (Streamable HTTP with plain JSON responses); {@link McpStdioBridge} serves stdio-only clients.
 *
 * <p>The tool descriptions are written for the model: they say when to use a transaction and what to do
 * after a conflict, because that is where agents go wrong.
 */
final class McpHandler {
    static final String PROTOCOL_VERSION = "2025-06-18";
    private static final List<String> SUPPORTED_VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");

    private static final String INSTRUCTIONS = """
            Isolate gives agents that share data the safety of database transactions.
            Use it whenever you read shared state, decide something, and then write a change based on what you read.
            1. begin_transaction, 2. read_keys, 3. decide, 4. write_keys / queue_effect, 5. commit_transaction.
            If commit_transaction reports a conflict, another agent changed what you read: begin_transaction again with
            retry_of set to the old tx_id, read again, and redo your decision with the fresh values. Never reuse old values.
            Effects (emails, refunds, webhooks) queued with queue_effect run only if the commit succeeds.""";

    private final TxService service;
    private final String version;

    McpHandler(TxService service, String version) {
        this.service = service;
        this.version = version;
    }

    /** @return the JSON-RPC response, or {@code null} when the message needs none (notification) */
    Map<String, Object> handle(Object message) {
        if (!(message instanceof Map<?, ?> raw)) {
            return error(null, -32600, "expected a JSON-RPC request object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> msg = (Map<String, Object>) raw;
        Object id = msg.get("id");
        Object method = msg.get("method");
        if (!(method instanceof String m)) {
            return id == null ? null : error(id, -32600, "missing method"); // a response from the client: ignore
        }
        if (id == null) {
            return null; // notifications (initialized, cancelled, ...) need no answer
        }
        Map<String, Object> params = msg.get("params") instanceof Map<?, ?> p ? cast(p) : Map.of();
        try {
            return switch (m) {
                case "initialize" -> result(id, initialize(params));
                case "ping" -> result(id, Map.of());
                case "tools/list" -> result(id, Map.of("tools", tools()));
                case "tools/call" -> result(id, call(params));
                default -> error(id, -32601, "method not found: " + m);
            };
        } catch (IllegalArgumentException e) {
            return error(id, -32602, e.getMessage());
        }
    }

    private Map<String, Object> initialize(Map<String, Object> params) {
        String requested = params.get("protocolVersion") instanceof String s ? s : PROTOCOL_VERSION;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", SUPPORTED_VERSIONS.contains(requested) ? requested : PROTOCOL_VERSION);
        out.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        out.put("serverInfo", Map.of("name", "isolate", "title", "Isolate transactions for agents", "version", version));
        out.put("instructions", INSTRUCTIONS);
        return out;
    }

    // ------------------------------------------------------------------ tools

    private Map<String, Object> call(Map<String, Object> params) {
        if (!(params.get("name") instanceof String name)) {
            throw new IllegalArgumentException("tools/call needs a tool name");
        }
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> a ? cast(a) : Map.of();
        try {
            Object result = switch (name) {
                case "begin_transaction" -> service.begin(beginRequest(args));
                case "read_keys" -> service.read(txId(args), Map.of("keys", args.getOrDefault("keys", List.of())));
                case "write_keys" -> service.write(txId(args), Map.of("writes", args.getOrDefault("writes", Map.of())));
                case "queue_effect" -> service.effects(txId(args), Map.of("effects", List.of(effect(args))));
                case "commit_transaction" -> service.commit(txId(args));
                case "abort_transaction" -> service.abort(txId(args));
                case "get_value" -> service.get(Requests.string(args, "key", null));
                default -> throw new IllegalArgumentException("unknown tool: " + name);
            };
            return toolResult(Json.write(result), false);
        } catch (ApiError e) {
            return toolResult(Json.write(e.body()) + "\n" + hint(e), true);
        }
    }

    private static Map<String, Object> beginRequest(Map<String, Object> args) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("agent", args.getOrDefault("agent", "mcp-agent"));
        copy(args, "isolation", req, "isolation");
        copy(args, "policy", req, "policy");
        copy(args, "retry_of", req, "retryOf");
        copy(args, "idle_timeout_ms", req, "idleTimeoutMs");
        return req;
    }

    private static Map<String, Object> effect(Map<String, Object> args) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", args.get("name"));
        Object payload = args.get("payload");
        e.put("payload", payload == null || payload instanceof String ? payload : Json.write(payload));
        return e;
    }

    private static String txId(Map<String, Object> args) {
        if (!(args.get("tx_id") instanceof String id) || id.isBlank()) {
            throw ApiError.badRequest("'tx_id' is required (from begin_transaction)");
        }
        return id;
    }

    private static String hint(ApiError e) {
        return switch (e.code) {
            case "aborted" -> e.retryable
                    ? "Another agent changed data you used. Call begin_transaction with retry_of set to this tx_id, "
                    + "read the keys again, and redo your decision with the new values."
                    : "This transaction cannot be retried as is. Start a new one if the task still needs doing.";
            case "tx_not_found" -> "The transaction expired or never existed. Call begin_transaction.";
            case "not_active" -> "The transaction already finished. Call begin_transaction for new work.";
            case "unknown_effect" -> "Use one of the configured effect names, or skip the effect.";
            default -> "Check the arguments and try again.";
        };
    }

    private static List<Map<String, Object>> tools() {
        List<Map<String, Object>> tools = new ArrayList<>();
        tools.add(tool("begin_transaction",
                "Start a transaction before reading shared data you might change. Every read in it sees one consistent "
                        + "snapshot; writes stay private until commit_transaction. Returns tx_id.",
                props(
                        "agent", schema("string", "Your name or role, e.g. 'billing-agent' (used in metrics)"),
                        "isolation", enumSchema("snapshot prevents lost updates (default); serializable also prevents "
                                + "decisions based on data another agent changed", "snapshot", "serializable", "read_committed"),
                        "policy", enumSchema("optimistic (default) or pessimistic (lock keys on first use: best when "
                                + "many agents fight over the same keys)", "optimistic", "pessimistic", "adaptive"),
                        "retry_of", schema("string", "tx_id of the aborted attempt you are retrying (keeps your priority)"),
                        "idle_timeout_ms", schema("integer", "Abort automatically after this long without a call (default 120000)")),
                List.of("agent"), false));
        tools.add(tool("read_keys", "Read keys inside a transaction. Missing keys come back as null.",
                props("tx_id", schema("string", "From begin_transaction"),
                        "keys", Map.of("type", "array", "items", Map.of("type", "string"), "description",
                                "Keys such as 'tickets/T-42'")),
                List.of("tx_id", "keys"), true));
        tools.add(tool("write_keys", "Buffer writes inside a transaction. Nothing is visible to others until commit. "
                        + "Values are strings (serialize JSON); null deletes the key.",
                props("tx_id", schema("string", "From begin_transaction"),
                        "writes", Map.of("type", "object", "description", "Map of key to new string value, or null to delete",
                                "additionalProperties", Map.of("type", List.of("string", "null")))),
                List.of("tx_id", "writes"), false));
        tools.add(tool("queue_effect", "Queue an irreversible action (email, refund, webhook) that runs only if this "
                        + "transaction commits. It is never sent for an aborted attempt.",
                props("tx_id", schema("string", "From begin_transaction"),
                        "name", schema("string", "Effect name configured on the server"),
                        "payload", schema("string", "Data for the effect, usually JSON")),
                List.of("tx_id", "name"), false));
        tools.add(tool("commit_transaction", "Validate and commit. Fails with a conflict if another agent changed data "
                        + "you used; then retry with begin_transaction(retry_of=tx_id) and fresh reads.",
                props("tx_id", schema("string", "From begin_transaction")), List.of("tx_id"), false));
        tools.add(tool("abort_transaction", "Throw away the transaction's writes and queued effects.",
                props("tx_id", schema("string", "From begin_transaction")), List.of("tx_id"), false));
        tools.add(tool("get_value", "Read the latest committed value of one key, outside any transaction. Use for "
                        + "looking only; use a transaction when you will write based on what you read.",
                props("key", schema("string", "Key such as 'tickets/T-42'")), List.of("key"), true));
        return tools;
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties,
                                            List<String> required, boolean readOnly) {
        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", properties);
        inputSchema.put("required", required);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("description", description);
        t.put("inputSchema", inputSchema);
        t.put("annotations", Map.of("readOnlyHint", readOnly, "openWorldHint", false));
        return t;
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> schema(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    private static Map<String, Object> enumSchema(String description, String... values) {
        return Map.of("type", "string", "description", description, "enum", List.of(values));
    }

    // ------------------------------------------------------------------ JSON-RPC

    private static Map<String, Object> toolResult(String text, boolean isError) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", text)));
        out.put("isError", isError);
        return out;
    }

    private static Map<String, Object> result(Object id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    static Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return out;
    }

    private static void copy(Map<String, Object> from, String key, Map<String, Object> to, String as) {
        if (from.get(key) != null) {
            to.put(as, from.get(key));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }
}
