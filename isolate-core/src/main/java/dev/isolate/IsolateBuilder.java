package dev.isolate;

import dev.isolate.api.RecoveryReport;
import dev.isolate.clock.HybridLogicalClock;
import dev.isolate.engine.EngineSettings;
import dev.isolate.engine.RetryPolicy;
import dev.isolate.engine.TransactionEngine;
import dev.isolate.lease.InMemoryLeaseManager;
import dev.isolate.lease.Lease;
import dev.isolate.lease.LeaseManager;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.LogRecord;
import dev.isolate.log.TxLog;
import dev.isolate.metrics.TxEventListener;
import dev.isolate.resource.ResourceAdapter;
import dev.isolate.saga.EffectHandler;
import dev.isolate.saga.SagaHandler;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Validates configuration and bootstraps a coordinator (Builder). Every setter checks its input, so a
 * bad configuration fails at startup, not at the first commit.
 *
 * <p>{@link #build()} runs the takeover sequence (ADR-003):
 * <ol>
 *   <li>acquire a lease whose epoch is above every epoch already in the log;</li>
 *   <li>append {@code EpochStarted} <b>before</b> reading the log, fencing any previous coordinator;</li>
 *   <li>wire the engine and recover unfinished work from the log.</li>
 * </ol>
 * A builder can build only once.
 */
public final class IsolateBuilder {
    private String nodeId = "isolate-1";
    private TxLog log = new InMemoryTxLog();
    private LeaseManager leases = new InMemoryLeaseManager();
    private HybridLogicalClock clock = new HybridLogicalClock();
    private final Map<String, ResourceAdapter> adapters = new HashMap<>();
    private final Map<String, SagaHandler> sagas = new HashMap<>();
    private final Map<String, EffectHandler> effects = new HashMap<>();
    private TxEventListener listener;
    private int commitStripes = 256;
    private double contentionAlpha = 0.2;
    private double adaptiveThresholdTokens = 300;
    private RetryPolicy inlineRetry = RetryPolicy.INLINE;
    private RetryPolicy backgroundRetry = RetryPolicy.BACKGROUND;
    private Duration autoVacuumEvery;
    private boolean built;

    IsolateBuilder() {
    }

    public IsolateBuilder nodeId(String id) {
        Objects.requireNonNull(id, "nodeId");
        if (id.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be blank");
        }
        this.nodeId = id;
        return this;
    }

    /** The write-ahead log. Default: in memory (no durability; tests and demos only). */
    public IsolateBuilder log(TxLog txLog) {
        this.log = Objects.requireNonNull(txLog, "log");
        return this;
    }

    /** Leader election. Default: in-process (safe for one coordinator per JVM). */
    public IsolateBuilder leases(LeaseManager manager) {
        this.leases = Objects.requireNonNull(manager, "leases");
        return this;
    }

    public IsolateBuilder clock(HybridLogicalClock hlc) {
        this.clock = Objects.requireNonNull(hlc, "clock");
        return this;
    }

    /** Registers the adapter for its namespace; each namespace may be registered once. */
    public IsolateBuilder adapter(ResourceAdapter adapter) {
        Objects.requireNonNull(adapter, "adapter");
        putOnce(adapters, adapter.namespace(), adapter, "resource adapter");
        return this;
    }

    public IsolateBuilder saga(String step, SagaHandler handler) {
        putOnce(sagas, requireName(step), Objects.requireNonNull(handler, "handler"), "saga handler");
        return this;
    }

    public IsolateBuilder effect(String name, EffectHandler handler) {
        putOnce(effects, requireName(name), Objects.requireNonNull(handler, "handler"), "effect handler");
        return this;
    }

    /** Extra observer for lifecycle events (tracing, audit). Built-in metrics are always on. */
    public IsolateBuilder listener(TxEventListener l) {
        this.listener = Objects.requireNonNull(l, "listener");
        return this;
    }

    public IsolateBuilder commitStripes(int n) {
        this.commitStripes = n;
        return this;
    }

    /** ADAPTIVE policy: lock a key when contention(key) x tokens at stake >= this. Default 300. */
    public IsolateBuilder adaptiveThresholdTokens(double tokens) {
        this.adaptiveThresholdTokens = tokens;
        return this;
    }

    public IsolateBuilder contentionAlpha(double alpha) {
        this.contentionAlpha = alpha;
        return this;
    }

    public IsolateBuilder inlineRetry(RetryPolicy policy) {
        this.inlineRetry = Objects.requireNonNull(policy, "inlineRetry");
        return this;
    }

    /**
     * Retries for work finished in the background (apply, effects, compensation). Default: unbounded with
     * capped backoff. With a finite {@code maxAttempts}, an effect or compensation that runs out is
     * dropped (logged), and an apply that runs out halts the coordinator so a restart can finish it,
     * because an unfinished apply would hold every new snapshot back.
     */
    public IsolateBuilder backgroundRetry(RetryPolicy policy) {
        this.backgroundRetry = Objects.requireNonNull(policy, "backgroundRetry");
        return this;
    }

    /** Vacuum automatically at this period. Default: only when {@link Isolate#vacuum()} is called. */
    public IsolateBuilder autoVacuumEvery(Duration period) {
        this.autoVacuumEvery = Objects.requireNonNull(period, "period");
        return this;
    }

    /**
     * Acquires the lease, fences the log, recovers, and returns a running coordinator.
     *
     * @throws IllegalStateException if called twice, if no adapter is registered, or if the lease manager
     *                               returned an epoch not above the log's (it would break fencing)
     */
    public synchronized Isolate build() {
        if (built) {
            throw new IllegalStateException("this builder was already used");
        }
        if (adapters.isEmpty()) {
            throw new IllegalStateException("register at least one resource adapter");
        }
        EngineSettings settings = new EngineSettings(commitStripes, contentionAlpha, adaptiveThresholdTokens,
                inlineRetry, backgroundRetry, autoVacuumEvery); // validates the numbers
        built = true;

        long logged = log.highestEpoch();
        Lease lease = leases.acquire(nodeId, logged);
        if (lease.epoch() <= logged) {
            throw new IllegalStateException("lease manager issued epoch " + lease.epoch()
                    + " but the log already contains epoch " + logged);
        }
        log.append(new LogRecord.EpochStarted(lease.epoch(), nodeId)); // fence zombies before reading

        TransactionEngine engine = new TransactionEngine(nodeId, lease.epoch(), leases, log, clock, adapters, sagas,
                effects, settings, listener);
        try {
            RecoveryReport report = engine.start();
            return new Isolate(engine, report);
        } catch (RuntimeException | Error e) {
            engine.close();
            throw e;
        }
    }

    private static String requireName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        return name;
    }

    private static <T> void putOnce(Map<String, T> map, String name, T value, String kind) {
        if (map.putIfAbsent(name, value) != null) {
            throw new IllegalArgumentException(kind + " '" + name + "' is already registered");
        }
    }
}
