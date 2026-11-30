package dev.isolate.server;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Everything the server can be configured with. Each setting can come from a command-line flag or an
 * environment variable (flags win), so the same image works in Docker, Kubernetes and on a laptop.
 *
 * @param bind            interface to listen on ({@code --bind}, {@code ISOLATE_BIND}; default 0.0.0.0)
 * @param port            HTTP port ({@code --port}, {@code ISOLATE_PORT}; default 7070, 0 = any free port)
 * @param dataDir         where the log lives ({@code --data}, {@code ISOLATE_DATA_DIR}); {@code null} = memory only
 * @param fsync           flush the log to disk on commit ({@code --fsync}, {@code ISOLATE_FSYNC}; default true)
 * @param apiKey          bearer token required on /v1 and /mcp ({@code --api-key}, {@code ISOLATE_API_KEY}); null = open
 * @param effects         webhook effects by name ({@code --effect name=url}, {@code ISOLATE_EFFECTS="a=url,b=url"})
 * @param webhookSecret   HMAC key for X-Isolate-Signature ({@code ISOLATE_WEBHOOK_SECRET}); null = unsigned
 * @param nodeId          coordinator name ({@code --node-id}, {@code ISOLATE_NODE_ID}; default host name)
 * @param maxTransactions active-transaction limit ({@code --max-transactions}; default 10,000)
 */
record ServerConfig(String bind, int port, Path dataDir, boolean fsync, String apiKey, Map<String, URI> effects,
                    String webhookSecret, String nodeId, int maxTransactions) {

    static final int DEFAULT_PORT = 7070;

    ServerConfig {
        Objects.requireNonNull(bind, "bind");
        Objects.requireNonNull(nodeId, "nodeId");
        effects = Map.copyOf(effects);
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        if (maxTransactions < 1) {
            throw new IllegalArgumentException("max-transactions must be >= 1");
        }
    }

    /** In-memory server on a free port: what tests use. */
    static ServerConfig forTests() {
        return new ServerConfig("127.0.0.1", 0, null, false, null, Map.of(), null, "test-node", 10_000);
    }

    ServerConfig withEffects(Map<String, URI> effects) {
        return new ServerConfig(bind, port, dataDir, fsync, apiKey, effects, webhookSecret, nodeId, maxTransactions);
    }

    ServerConfig withApiKey(String key) {
        return new ServerConfig(bind, port, dataDir, fsync, key, effects, webhookSecret, nodeId, maxTransactions);
    }

    ServerConfig withDataDir(Path dir) {
        return new ServerConfig(bind, port, dir, fsync, apiKey, effects, webhookSecret, nodeId, maxTransactions);
    }

    ServerConfig withWebhookSecret(String secret) {
        return new ServerConfig(bind, port, dataDir, fsync, apiKey, effects, secret, nodeId, maxTransactions);
    }

    /**
     * Reads flags of the form {@code --name value} or {@code --name=value} on top of environment variables.
     *
     * @throws IllegalArgumentException on an unknown flag or a bad value
     */
    static ServerConfig parse(String[] args, Map<String, String> env) {
        String bind = env.getOrDefault("ISOLATE_BIND", "0.0.0.0");
        String port = env.getOrDefault("ISOLATE_PORT", String.valueOf(DEFAULT_PORT));
        String data = env.getOrDefault("ISOLATE_DATA_DIR", "./isolate-data");
        String fsync = env.getOrDefault("ISOLATE_FSYNC", "true");
        String apiKey = env.get("ISOLATE_API_KEY");
        String nodeId = env.getOrDefault("ISOLATE_NODE_ID", defaultNodeId(env));
        String maxTx = env.getOrDefault("ISOLATE_MAX_TRANSACTIONS", "10000");
        Map<String, URI> effects = new LinkedHashMap<>();
        String envEffects = env.get("ISOLATE_EFFECTS");
        if (envEffects != null && !envEffects.isBlank()) {
            for (String pair : envEffects.split(",")) {
                if (!pair.isBlank()) {
                    addEffect(effects, pair.trim());
                }
            }
        }

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("unexpected argument: " + arg);
            }
            String name;
            String value;
            int eq = arg.indexOf('=');
            if (eq > 0) {
                name = arg.substring(2, eq);
                value = arg.substring(eq + 1);
            } else {
                name = arg.substring(2);
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("missing value for --" + name);
                }
                value = args[++i];
            }
            switch (name) {
                case "bind" -> bind = value;
                case "port" -> port = value;
                case "data" -> data = value;
                case "fsync" -> fsync = value;
                case "api-key" -> apiKey = value;
                case "node-id" -> nodeId = value;
                case "max-transactions" -> maxTx = value;
                case "effect" -> addEffect(effects, value);
                default -> throw new IllegalArgumentException("unknown option --" + name);
            }
        }

        Path dataDir = "memory".equalsIgnoreCase(data) ? null : Path.of(data);
        String secret = env.get("ISOLATE_WEBHOOK_SECRET");
        return new ServerConfig(bind, parseInt("port", port), dataDir, parseBool("fsync", fsync),
                blankToNull(apiKey), effects, blankToNull(secret), nodeId, parseInt("max-transactions", maxTx));
    }

    private static void addEffect(Map<String, URI> effects, String pair) {
        int eq = pair.indexOf('=');
        if (eq <= 0 || eq == pair.length() - 1) {
            throw new IllegalArgumentException("effect must look like name=https://host/path, got: " + pair);
        }
        String name = pair.substring(0, eq).trim();
        URI url = URI.create(pair.substring(eq + 1).trim());
        if (!"http".equals(url.getScheme()) && !"https".equals(url.getScheme())) {
            throw new IllegalArgumentException("effect '" + name + "' must use an http or https URL");
        }
        if (effects.putIfAbsent(name, url) != null) {
            throw new IllegalArgumentException("effect '" + name + "' is configured twice");
        }
    }

    private static int parseInt(String name, String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a number, got: " + value);
        }
    }

    private static boolean parseBool(String name, String value) {
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "true", "1", "yes" -> true;
            case "false", "0", "no" -> false;
            default -> throw new IllegalArgumentException(name + " must be true or false, got: " + value);
        };
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String defaultNodeId(Map<String, String> env) {
        String host = env.getOrDefault("HOSTNAME", env.get("COMPUTERNAME"));
        return host == null || host.isBlank() ? "isolate-1" : host;
    }
}
