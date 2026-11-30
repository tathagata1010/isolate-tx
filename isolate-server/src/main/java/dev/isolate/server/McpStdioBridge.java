package dev.isolate.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Connects an MCP client that only speaks stdio to a running Isolate server.
 *
 * <p>Why a bridge instead of an embedded engine: the point of Isolate is that many agents share one
 * coordinator. If every agent process started its own engine over stdio, they would not see each other.
 * So {@code isolate-server mcp} forwards each newline-delimited JSON-RPC message to the server's
 * {@code /mcp} endpoint and prints the answer. Logs go to stderr; stdout carries only protocol messages.
 */
final class McpStdioBridge {
    private McpStdioBridge() {
    }

    static int run(URI server, String apiKey, PrintStream out, PrintStream err) throws IOException {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        URI endpoint = server.resolve("/mcp");
        err.println("isolate mcp: forwarding stdio to " + endpoint);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            String response = forward(http, endpoint, apiKey, line, err);
            if (response != null && !response.isBlank()) {
                out.println(response);
                out.flush();
            }
        }
        return 0;
    }

    private static String forward(HttpClient http, URI endpoint, String apiKey, String message, PrintStream err) {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMinutes(10)) // a lock wait can be long under the pessimistic policy
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(message, StandardCharsets.UTF_8));
        if (apiKey != null) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 202) {
                return null;
            }
            return response.body();
        } catch (IOException e) {
            err.println("isolate mcp: cannot reach " + endpoint + ": " + e.getMessage());
            return errorFor(message, "Isolate server unreachable at " + endpoint + " (start it with: isolate-server)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return errorFor(message, "interrupted");
        }
    }

    /** A JSON-RPC error with the request's id, so the client is not left waiting. */
    private static String errorFor(String message, String text) {
        Object id = null;
        try {
            if (Json.parse(message) instanceof java.util.Map<?, ?> m) {
                id = m.get("id");
            }
        } catch (IllegalArgumentException ignored) {
            // unparseable request: answer with a null id
        }
        return id == null ? null : Json.write(McpHandler.error(id, -32603, text));
    }
}
