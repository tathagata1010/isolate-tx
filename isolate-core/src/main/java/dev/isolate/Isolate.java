package dev.isolate;

import dev.isolate.api.RecoveryReport;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.TransactionEngine;
import dev.isolate.metrics.IsolateMetrics;

import java.time.Duration;
import java.util.Objects;

/**
 * Entry point (Facade): the one class applications talk to. Build it with {@link #builder()}.
 *
 * <pre>{@code
 * try (Isolate isolate = Isolate.builder()
 *         .log(new FileTxLog(Path.of("data/isolate.log"), true))
 *         .adapter(ticketsAdapter)
 *         .build()) {
 *     isolate.run(TxOptions.serializable("triage-agent"), tx -> { ... });
 * }
 * }</pre>
 *
 * <p>Thread-safe. One instance per process acts as the coordinator for its epoch. Building a second
 * coordinator on the same log and lease manager fences this one.
 */
public final class Isolate implements AutoCloseable {
    private final TransactionEngine engine;
    private final TransactionRunner runner;
    private final RecoveryReport recovery;

    Isolate(TransactionEngine engine, RecoveryReport recovery) {
        this.engine = engine;
        this.recovery = recovery;
        this.runner = new TransactionRunner(engine);
    }

    public static IsolateBuilder builder() {
        return new IsolateBuilder();
    }

    /**
     * Starts a transaction you drive by hand. Prefer {@link #run}, which commits and retries for you.
     *
     * @throws dev.isolate.api.FencedException if this coordinator was replaced
     */
    public AgentTransaction begin(TxOptions options) {
        Objects.requireNonNull(options, "options");
        return new AgentTransaction(engine, engine.begin(options, engine.nextAge()));
    }

    /**
     * Starts a hand-driven retry of an aborted attempt. Keeps the previous attempt's wound-wait age, so a
     * transaction retried this way only gets older and cannot starve (this is what {@link #run} does
     * internally). Used by the HTTP server, whose clients drive their own retry loop.
     *
     * @param previous the attempt being retried; it must be finished
     * @param attempt  the number of the attempt being started (2 for the first retry); for metrics
     */
    public AgentTransaction beginRetry(TxOptions options, AgentTransaction previous, int attempt) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(previous, "previous");
        if (previous.isActive()) {
            throw new IllegalStateException("the previous attempt is still active; abort it first");
        }
        engine.recordRetry(options.agentId(), attempt - 1);
        return new AgentTransaction(engine, engine.begin(options, previous.age()));
    }

    /**
     * Runs {@code body} in a transaction and commits it, retrying retryable aborts (conflicts, wounds,
     * lock timeouts) up to {@link TxOptions#maxAttempts()} times with exponential backoff.
     *
     * @return the body's result
     * @throws dev.isolate.api.TxAbortedException if it could not commit
     */
    public <T> T run(TxOptions options, TxBody<T> body) {
        return runner.run(Objects.requireNonNull(options, "options"), Objects.requireNonNull(body, "body"));
    }

    /**
     * Garbage-collects versions no running or future transaction can read (FR-19). Also runs
     * automatically when the builder sets {@code autoVacuumEvery}.
     *
     * @return the horizon timestamp used
     */
    public long vacuum() {
        return engine.vacuum();
    }

    public IsolateMetrics.Snapshot metrics() {
        return engine.metrics();
    }

    /** What this coordinator recovered from the log when it started. */
    public RecoveryReport lastRecovery() {
        return recovery;
    }

    public long epoch() {
        return engine.epoch();
    }

    public String nodeId() {
        return engine.nodeId();
    }

    /** True once another coordinator replaced this one; every operation then fails fast. */
    public boolean isFenced() {
        return engine.isFenced();
    }

    /** Commits decided but not yet fully applied. Non-zero for long means a resource is unreachable. */
    public int inFlightCommits() {
        return engine.inFlightCommits();
    }

    /** Transactions begun and not yet finished. */
    public int activeTransactions() {
        return engine.activeTransactions();
    }

    /** Applies, deliveries and compensations still being retried in the background. */
    public int pendingBackgroundWork() {
        return engine.pendingBackgroundWork();
    }

    /** Waits until background work drains (tests, graceful shutdown). */
    public boolean awaitBackgroundIdle(Duration timeout) throws InterruptedException {
        return engine.awaitBackgroundIdle(timeout);
    }

    /** Transactions currently blocked waiting for a lock. */
    public int lockWaiters() {
        return engine.lockWaiters();
    }

    /**
     * Stops background work. Does not close the log or adapters (you own them). Anything unfinished is
     * picked up from the log by the next coordinator's recovery.
     */
    @Override
    public void close() {
        engine.close();
    }
}
