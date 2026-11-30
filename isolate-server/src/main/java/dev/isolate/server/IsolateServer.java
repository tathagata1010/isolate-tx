package dev.isolate.server;

import dev.isolate.Isolate;
import dev.isolate.IsolateBuilder;
import dev.isolate.log.FileTxLog;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.TxLog;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Map;

/**
 * Composition root of the server: opens the log, rebuilds the store from it, starts the coordinator,
 * then puts the HTTP API (and the MCP endpoint) in front of it. Closing it reverses the order.
 *
 * <p>Startup order matters: the store is replayed from the log <b>before</b> the coordinator is built,
 * because the coordinator's recovery expects the history of every committed write to be in place.
 */
final class IsolateServer implements AutoCloseable {
    static final String VERSION = "0.1.0";

    private final ServerConfig config;
    private final TxLog log;
    private final KvStore store;
    private final Isolate isolate;
    private final TxService service;
    private final HttpApi http;
    private final int replayed;

    private IsolateServer(ServerConfig config) throws IOException {
        this.config = config;
        this.log = openLog(config);
        this.store = new KvStore();
        Isolate built = null;
        TxService svc = null;
        try {
            this.replayed = store.replay(log.readAll());
            HttpClient webhooks = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            IsolateBuilder builder = Isolate.builder()
                    .nodeId(config.nodeId())
                    .log(log)
                    .adapter(store)
                    .autoVacuumEvery(Duration.ofSeconds(30));
            for (Map.Entry<String, URI> e : config.effects().entrySet()) {
                builder.effect(e.getKey(), new WebhookEffect(e.getKey(), e.getValue(), config.webhookSecret(), webhooks));
            }
            built = builder.build();
            svc = new TxService(built, config.effects().keySet(), config.maxTransactions());
            this.isolate = built;
            this.service = svc;
            this.http = new HttpApi(config, svc, new McpHandler(svc, VERSION));
        } catch (IOException | RuntimeException e) {
            if (svc != null) {
                svc.close();
            }
            if (built != null) {
                built.close();
            }
            log.close();
            throw e;
        }
    }

    /** Builds and starts a server; it accepts requests when this returns. */
    static IsolateServer start(ServerConfig config) throws IOException {
        IsolateServer server = new IsolateServer(config);
        server.http.start();
        return server;
    }

    private static TxLog openLog(ServerConfig config) throws IOException {
        if (config.dataDir() == null) {
            return new InMemoryTxLog();
        }
        Files.createDirectories(config.dataDir());
        return new FileTxLog(config.dataDir().resolve("isolate.log"), config.fsync());
    }

    int port() {
        return http.port();
    }

    Isolate isolate() {
        return isolate;
    }

    KvStore store() {
        return store;
    }

    int replayedTransactions() {
        return replayed;
    }

    ServerConfig config() {
        return config;
    }

    /**
     * Graceful shutdown: stop taking requests, abort open transactions, let post-commit work drain for a
     * few seconds, then stop the coordinator and close the log. Anything still pending is finished by the
     * next start's recovery.
     */
    @Override
    public void close() {
        http.close();
        service.close();
        try {
            isolate.awaitBackgroundIdle(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        isolate.close();
        log.close();
    }
}
