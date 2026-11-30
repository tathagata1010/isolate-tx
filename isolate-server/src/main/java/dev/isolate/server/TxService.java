package dev.isolate.server;

import dev.isolate.AgentTransaction;
import dev.isolate.Isolate;
import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.api.IsolationLevel;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.TxStatus;
import dev.isolate.metrics.IsolateMetrics;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * Remote transactions: turns stateless requests into the engine's stateful {@link AgentTransaction}s.
 * Both the HTTP API and the MCP tools call this class, so they behave identically.
 *
 * <p>What it adds on top of the engine:
 * <ul>
 *   <li><b>Sessions by id.</b> A transaction lives here between requests, addressed by its hex id.</li>
 *   <li><b>One request at a time per transaction.</b> Each session has a lock, which also gives the
 *       engine the single-threaded, happens-before access it expects as requests hop threads.</li>
 *   <li><b>Idle timeout.</b> A remote agent can crash without aborting. A reaper aborts transactions
 *       that went quiet, so their locks and snapshots never leak.</li>
 *   <li><b>Fair retries.</b> {@code retryOf} keeps the wound-wait age of the attempt being retried.</li>
 *   <li><b>Error mapping.</b> Engine exceptions become {@link ApiError}s with stable codes.</li>
 * </ul>
 */
final class TxService implements AutoCloseable {
    static final long DEFAULT_IDLE_MS = 120_000;
    static final long MAX_IDLE_MS = 3_600_000;
    static final int MAX_KEYS_PER_REQUEST = 1_000;
    private static final long FINISHED_RETENTION_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final String IDLE_TIMEOUT = "IDLE_TIMEOUT";

    private final Isolate isolate;
    private final Set<String> effectNames;
    private final int maxTransactions;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper;

    TxService(Isolate isolate, Set<String> effectNames, int maxTransactions) {
        this.isolate = isolate;
        this.effectNames = Set.copyOf(effectNames);
        this.maxTransactions = maxTransactions;
        this.reaper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "isolate-session-reaper");
            t.setDaemon(true);
            return t;
        });
        reaper.scheduleWithFixedDelay(this::reap, 1, 1, TimeUnit.SECONDS);
    }

    /** One remote transaction attempt. */
    private static final class Session {
        final String id;
        final AgentTransaction tx;
        final int attempt;
        final long idleNanos;
        final ReentrantLock lock = new ReentrantLock();
        volatile long lastTouch = System.nanoTime();
        volatile long finishedAt;            // 0 while active
        volatile boolean expired;            // aborted by the idle reaper

        Session(AgentTransaction tx, int attempt, long idleMs) {
            this.id = Long.toHexString(tx.txId());
            this.tx = tx;
            this.attempt = attempt;
            this.idleNanos = TimeUnit.MILLISECONDS.toNanos(idleMs);
        }
    }

    // ------------------------------------------------------------------ operations

    Map<String, Object> begin(Map<String, Object> req) {
        if (isolate.activeTransactions() >= maxTransactions) {
            throw new ApiError(429, "too_many_transactions",
                    "the server already runs " + maxTransactions + " transactions; retry shortly", null, true);
        }
        String agent = Requests.string(req, "agent", null);
        if (agent == null || agent.isBlank()) {
            throw ApiError.badRequest("'agent' is required: a name for the agent running this transaction");
        }
        TxOptions options = TxOptions.snapshot(agent)
                .withIsolation(isolation(Requests.string(req, "isolation", "snapshot")))
                .withPolicy(policy(Requests.string(req, "policy", "optimistic")))
                .withExpectedTokens(Requests.longValue(req, "expectedTokens", 0, 0, Long.MAX_VALUE))
                .withLockTimeout(Duration.ofMillis(Requests.longValue(req, "lockTimeoutMs", 5_000, 1, 600_000)));
        long idleMs = Requests.longValue(req, "idleTimeoutMs", DEFAULT_IDLE_MS, 1_000, MAX_IDLE_MS);
        String retryOf = Requests.string(req, "retryOf", null);

        Session session;
        try {
            Session previous = retryOf == null ? null : sessions.get(retryOf);
            if (previous != null) {
                abortQuietly(previous); // a client retrying an attempt it never aborted
                session = new Session(isolate.beginRetry(options, previous.tx, previous.attempt + 1),
                        previous.attempt + 1, idleMs);
            } else {
                session = new Session(isolate.begin(options), 1, idleMs);
            }
        } catch (FencedException e) {
            throw fenced(e);
        }
        sessions.put(session.id, session);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("txId", session.id);
        out.put("snapshotTs", Long.toString(session.tx.snapshotTs()));
        out.put("status", TxStatus.ACTIVE.name());
        out.put("attempt", session.attempt);
        return out;
    }

    Map<String, Object> read(String txId, Map<String, Object> req) {
        List<String> keys = Requests.stringList(req, "keys", MAX_KEYS_PER_REQUEST);
        return withActive(txId, s -> {
            Map<String, Object> values = new LinkedHashMap<>();
            for (String key : keys) {
                values.put(key, s.tx.read(KvStore.key(key)).orElse(null));
            }
            return Map.of("values", values);
        });
    }

    Map<String, Object> write(String txId, Map<String, Object> req) {
        Map<String, Object> writes = Requests.object(req, "writes");
        if (writes.size() > MAX_KEYS_PER_REQUEST) {
            throw ApiError.badRequest("at most " + MAX_KEYS_PER_REQUEST + " writes per request");
        }
        Map<String, String> validated = new LinkedHashMap<>();
        writes.forEach((k, v) -> validated.put(k, KvStore.value(k, v))); // validate everything before applying any
        return withActive(txId, s -> {
            validated.forEach((k, v) -> {
                if (v == null) {
                    s.tx.delete(KvStore.key(k));
                } else {
                    s.tx.write(KvStore.key(k), v);
                }
            });
            return Map.of("buffered", validated.size());
        });
    }

    Map<String, Object> effects(String txId, Map<String, Object> req) {
        List<Object> effects = Requests.list(req, "effects", MAX_KEYS_PER_REQUEST);
        List<String[]> validated = new ArrayList<>();
        for (Object e : effects) {
            if (!(e instanceof Map<?, ?> m) || !(m.get("name") instanceof String name)) {
                throw ApiError.badRequest("each effect needs a string 'name' and an optional string 'payload'");
            }
            if (!effectNames.contains(name)) {
                throw new ApiError(422, "unknown_effect", "no effect named '" + name + "' is configured on the server"
                        + (effectNames.isEmpty() ? " (none are; start it with --effect name=url)" : "; configured: "
                        + String.join(", ", effectNames)), null, false);
            }
            Object payload = m.get("payload");
            if (payload != null && !(payload instanceof String)) {
                throw ApiError.badRequest("effect payload must be a string (serialize JSON first)");
            }
            validated.add(new String[]{name, (String) payload});
        }
        return withActive(txId, s -> {
            for (String[] e : validated) {
                s.tx.afterCommit(e[0], e[1]);
            }
            return Map.of("queued", validated.size());
        });
    }

    Map<String, Object> tokens(String txId, Map<String, Object> req) {
        long tokens = Requests.longValue(req, "tokens", -1, 0, Long.MAX_VALUE);
        if (tokens < 0) {
            throw ApiError.badRequest("'tokens' is required");
        }
        return withActive(txId, s -> {
            s.tx.recordTokens(tokens);
            return Map.of("tokens", Long.toString(s.tx.tokens()));
        });
    }

    Map<String, Object> commit(String txId) {
        return withActive(txId, s -> {
            try {
                CommitResult r = s.tx.commit();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("txId", s.id);
                out.put("commitTs", Long.toString(r.commitTs()));
                out.put("readOnly", r.readOnly());
                out.put("applyPending", r.applyPending());
                out.put("pendingEffects", r.pendingEffects());
                return out;
            } finally {
                markFinishedIfDone(s);
            }
        });
    }

    Map<String, Object> abort(String txId) {
        Session s = require(txId);
        s.lock.lock();
        try {
            s.lastTouch = System.nanoTime();
            s.tx.abort(); // no-op when already finished
            markFinishedIfDone(s);
            return Map.of("txId", s.id, "status", s.tx.status().name());
        } finally {
            s.lock.unlock();
        }
    }

    Map<String, Object> status(String txId) {
        Session s = require(txId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("txId", s.id);
        out.put("status", s.tx.status().name());
        out.put("agent", s.tx.options().agentId());
        out.put("snapshotTs", Long.toString(s.tx.snapshotTs()));
        out.put("tokens", Long.toString(s.tx.tokens()));
        out.put("attempt", s.attempt);
        if (s.tx.status() == TxStatus.ABORTED) {
            out.put("reason", reasonOf(s));
        }
        return out;
    }

    /** Latest committed value outside any transaction (a one-shot read-only snapshot transaction). */
    Map<String, Object> get(String key) {
        var rk = KvStore.key(key);
        try {
            String value = isolate.run(TxOptions.snapshot("http-get"), tx -> tx.read(rk).orElse(null));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("key", key);
            out.put("value", value);
            return out;
        } catch (FencedException e) {
            throw fenced(e);
        }
    }

    Map<String, Object> stats() {
        IsolateMetrics.Snapshot m = isolate.metrics();
        Map<String, Object> aborts = new LinkedHashMap<>();
        m.abortsByReason().forEach((reason, n) -> aborts.put(reason.name(), n));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodeId", isolate.nodeId());
        out.put("epoch", Long.toString(isolate.epoch()));
        out.put("begun", m.begun());
        out.put("committed", m.committed());
        out.put("readOnlyCommits", m.readOnlyCommits());
        out.put("aborted", m.aborted());
        out.put("abortsByReason", aborts);
        out.put("retries", m.retries());
        out.put("usefulTokens", m.usefulTokens());
        out.put("wastedTokens", m.wastedTokens());
        out.put("wastedTokenRatio", m.wastedTokenRatio());
        out.put("effectsDelivered", m.effectsDelivered());
        out.put("compensations", m.compensations());
        out.put("fencings", m.fencings());
        out.put("commitP50Millis", m.commitP50Millis());
        out.put("commitP99Millis", m.commitP99Millis());
        out.put("activeTransactions", isolate.activeTransactions());
        out.put("inFlightCommits", isolate.inFlightCommits());
        out.put("pendingBackgroundWork", isolate.pendingBackgroundWork());
        out.put("lockWaiters", isolate.lockWaiters());
        return out;
    }

    Isolate isolate() {
        return isolate;
    }

    /** Aborts every open transaction (graceful shutdown) and stops the reaper. */
    @Override
    public void close() {
        reaper.shutdownNow();
        sessions.values().forEach(this::abortQuietly);
    }

    // ------------------------------------------------------------------ plumbing

    /** Runs {@code op} on an active session under its lock, mapping engine exceptions to API errors. */
    private <T> T withActive(String txId, Function<Session, T> op) {
        Session s = require(txId);
        s.lock.lock();
        try {
            s.lastTouch = System.nanoTime();
            if (!s.tx.isActive()) {
                throw inactive(s);
            }
            return op.apply(s);
        } catch (TxAbortedException e) {
            markFinishedIfDone(s);
            throw ApiError.aborted(s.id, e.reason().name(), e.retryable(), detail(e));
        } catch (FencedException e) {
            throw fenced(e);
        } catch (IsolateException e) {
            markFinishedIfDone(s);
            if (s.tx.status() == TxStatus.IN_DOUBT) {
                throw new ApiError(500, "in_doubt", e.getMessage(), null, false);
            }
            throw new ApiError(500, "internal_error", e.getMessage(), null, false);
        } finally {
            s.lastTouch = System.nanoTime();
            s.lock.unlock();
        }
    }

    private Session require(String txId) {
        Session s = txId == null ? null : sessions.get(txId);
        if (s == null) {
            throw ApiError.notFound(txId);
        }
        return s;
    }

    private ApiError inactive(Session s) {
        if (s.tx.status() == TxStatus.ABORTED) {
            String reason = reasonOf(s);
            boolean retryable = !s.expired && s.tx.abortReason() != null && s.tx.abortReason().retryable();
            return ApiError.aborted(s.id, reason, retryable, s.expired ? "no request for longer than the idle timeout" : null);
        }
        return ApiError.notActive(s.id, s.tx.status().name());
    }

    private static String reasonOf(Session s) {
        if (s.expired) {
            return IDLE_TIMEOUT;
        }
        AbortReason r = s.tx.abortReason();
        return r == null ? "UNKNOWN" : r.name();
    }

    private static String detail(TxAbortedException e) {
        String m = e.getMessage();
        int open = m.indexOf(" (");
        return open < 0 ? null : m.substring(open + 2, m.length() - 1);
    }

    private static ApiError fenced(FencedException e) {
        return new ApiError(503, "fenced", "this server was replaced by a newer coordinator: " + e.getMessage(),
                null, false);
    }

    private void markFinishedIfDone(Session s) {
        if (!s.tx.isActive() && s.finishedAt == 0) {
            s.finishedAt = System.nanoTime();
        }
    }

    private void abortQuietly(Session s) {
        s.lock.lock();
        try {
            if (s.tx.isActive()) {
                s.tx.abort();
            }
            markFinishedIfDone(s);
        } catch (RuntimeException ignored) {
            // shutting down or fenced: the next coordinator cleans up from the log
        } finally {
            s.lock.unlock();
        }
    }

    /** Aborts idle transactions and forgets finished ones after a grace period. */
    private void reap() {
        long now = System.nanoTime();
        for (Session s : sessions.values()) {
            try {
                if (s.finishedAt != 0) {
                    if (now - s.finishedAt > FINISHED_RETENTION_NANOS) {
                        sessions.remove(s.id, s);
                    }
                } else if (now - s.lastTouch > s.idleNanos && s.lock.tryLock()) { // busy = not idle
                    try {
                        if (s.tx.isActive() && System.nanoTime() - s.lastTouch > s.idleNanos) {
                            s.expired = true;
                            s.tx.abort();
                        }
                        markFinishedIfDone(s);
                    } finally {
                        s.lock.unlock();
                    }
                }
            } catch (RuntimeException e) {
                System.err.println("isolate: reaper could not clean up tx " + s.id + ": " + e);
            }
        }
    }

    private static IsolationLevel isolation(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "snapshot" -> IsolationLevel.SNAPSHOT;
            case "serializable" -> IsolationLevel.SERIALIZABLE;
            case "read_committed", "read-committed" -> IsolationLevel.READ_COMMITTED;
            default -> throw ApiError.badRequest("isolation must be read_committed, snapshot or serializable");
        };
    }

    private static ConcurrencyPolicy policy(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "optimistic" -> ConcurrencyPolicy.OPTIMISTIC;
            case "pessimistic" -> ConcurrencyPolicy.PESSIMISTIC;
            case "adaptive" -> ConcurrencyPolicy.ADAPTIVE;
            default -> throw ApiError.badRequest("policy must be optimistic, pessimistic or adaptive");
        };
    }
}
