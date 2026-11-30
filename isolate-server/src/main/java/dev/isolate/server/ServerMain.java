package dev.isolate.server;

import java.io.PrintStream;
import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * Command-line entry point.
 *
 * <pre>
 *   isolate-server [serve] [options]     start the HTTP + MCP server (default)
 *   isolate-server mcp [--url URL]       bridge a stdio MCP client to a running server
 *   isolate-server version | help
 * </pre>
 */
public final class ServerMain {
    private ServerMain() {
    }

    public static void main(String[] args) throws Exception {
        int code = run(args, System.getenv(), System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) throws Exception {
        String command = args.length > 0 && !args[0].startsWith("--") ? args[0] : "serve";
        String[] rest = args.length > 0 && !args[0].startsWith("--") ? Arrays.copyOfRange(args, 1, args.length) : args;
        switch (command) {
            case "serve" -> {
                return serve(rest, env, out, err);
            }
            case "mcp" -> {
                String url = env.getOrDefault("ISOLATE_URL", "http://localhost:" + ServerConfig.DEFAULT_PORT);
                for (int i = 0; i < rest.length; i++) {
                    if (rest[i].equals("--url") && i + 1 < rest.length) {
                        url = rest[++i];
                    } else if (rest[i].startsWith("--url=")) {
                        url = rest[i].substring("--url=".length());
                    } else {
                        err.println("unknown option for mcp: " + rest[i]);
                        return 2;
                    }
                }
                return McpStdioBridge.run(URI.create(url), env.get("ISOLATE_API_KEY"), out, err);
            }
            case "version", "--version" -> {
                out.println("isolate-server " + IsolateServer.VERSION);
                return 0;
            }
            case "help", "--help", "-h" -> {
                out.print(HELP);
                return 0;
            }
            default -> {
                err.println("unknown command: " + command + "\n");
                err.print(HELP);
                return 2;
            }
        }
    }

    private static int serve(String[] args, Map<String, String> env, PrintStream out, PrintStream err) throws Exception {
        if (Arrays.asList(args).contains("--help")) {
            out.print(HELP);
            return 0;
        }
        ServerConfig config;
        try {
            config = ServerConfig.parse(args, env);
        } catch (IllegalArgumentException e) {
            err.println("isolate: " + e.getMessage());
            return 2;
        }
        IsolateServer server = IsolateServer.start(config);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            err.println("isolate: shutting down");
            server.close();
            stopped.countDown();
        }, "isolate-shutdown"));

        out.println("""

                  ╦╔═╗╔═╗╦  ╔═╗╔╦╗╔═╗
                  ║╚═╗║ ║║  ╠═╣ ║ ║╣    transactions for AI agents
                  ╩╚═╝╚═╝╩═╝╩ ╩ ╩ ╚═╝   v%s
                """.formatted(IsolateServer.VERSION));
        out.printf("  HTTP API   http://%s:%d/v1%n", displayHost(config.bind()), server.port());
        out.printf("  MCP        http://%s:%d/mcp%n", displayHost(config.bind()), server.port());
        out.printf("  Metrics    http://%s:%d/metrics%n", displayHost(config.bind()), server.port());
        out.printf("  Data       %s%s%n", config.dataDir() == null ? "in memory (lost on exit)" : config.dataDir().toAbsolutePath(),
                config.dataDir() != null && !config.fsync() ? " (fsync off)" : "");
        out.printf("  Auth       %s%n", config.apiKey() == null ? "off (set ISOLATE_API_KEY to require a key)" : "API key required");
        if (config.apiKey() == null && !isLoopback(config.bind())) {
            out.printf("  WARNING    no API key and listening on %s: anyone who can reach this port can read and%n"
                    + "             write agent state. Set ISOLATE_API_KEY, or bind to 127.0.0.1.%n", config.bind());
        }
        out.printf("  Effects    %s%n", config.effects().isEmpty() ? "none" : String.join(", ", config.effects().keySet()));
        out.printf("  Recovered  %d committed transactions, epoch %d%n%n", server.replayedTransactions(),
                server.isolate().epoch());
        out.flush();
        stopped.await();
        return 0;
    }

    private static String displayHost(String bind) {
        return bind.equals("0.0.0.0") ? "localhost" : bind;
    }

    private static boolean isLoopback(String bind) {
        return bind.equals("127.0.0.1") || bind.equals("localhost") || bind.equals("::1");
    }

    private static final String HELP = """
            Isolate server: safe shared state for AI agents, over HTTP and MCP.

            Usage:
              isolate-server [serve] [options]   Start the server (default command)
              isolate-server mcp [--url URL]     Bridge a stdio MCP client to a running server
              isolate-server version

            Options (each also has an environment variable):
              --port N               ISOLATE_PORT        HTTP port (default 7070)
              --bind ADDR            ISOLATE_BIND        Interface to listen on (default 0.0.0.0)
              --data DIR|memory      ISOLATE_DATA_DIR    Log directory (default ./isolate-data)
              --fsync true|false     ISOLATE_FSYNC       Flush to disk on commit (default true)
              --api-key KEY          ISOLATE_API_KEY     Require "Authorization: Bearer KEY"
              --effect NAME=URL      ISOLATE_EFFECTS     Post-commit webhook (repeatable; env: a=url,b=url)
              --node-id NAME         ISOLATE_NODE_ID     Coordinator name (default host name)
              --max-transactions N   ISOLATE_MAX_TRANSACTIONS  Active transaction limit (default 10000)
                                     ISOLATE_WEBHOOK_SECRET    HMAC key for X-Isolate-Signature

            Docs: https://github.com/tathagata1010/isolate-tx
            """;
}
