package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.IsolateException;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.TransactionEngine;
import dev.isolate.engine.TxState;

import java.util.concurrent.ThreadLocalRandom;

/**
 * The managed retry loop behind {@link Isolate#run} (FR-8).
 *
 * <ul>
 *   <li>Retries only retryable aborts, with exponential backoff and full jitter.</li>
 *   <li>Keeps one wound-wait age across attempts, so a retried transaction only gets older and cannot
 *       starve.</li>
 *   <li>Never lets an attempt leak: whatever happens in the body, an unfinished transaction is aborted
 *       (locks and snapshot released) before the next attempt or before returning.</li>
 *   <li>Detects a body that swallowed an abort and returned normally: that is surfaced (and retried if
 *       retryable) instead of being reported as success.</li>
 * </ul>
 */
final class TransactionRunner {
    private static final long BASE_BACKOFF_MILLIS = 2;
    private static final long MAX_BACKOFF_MILLIS = 200;

    private final TransactionEngine engine;

    TransactionRunner(TransactionEngine engine) {
        this.engine = engine;
    }

    <T> T run(TxOptions options, TxBody<T> body) {
        long age = engine.nextAge();
        for (int attempt = 1; ; attempt++) {
            AgentTransaction tx = new AgentTransaction(engine, engine.begin(options, age));
            try {
                T result = body.run(tx);
                switch (tx.status()) { // exhaustive: a new status forces a decision here
                    case ACTIVE -> tx.commit();
                    case COMMITTED -> { } // the body committed itself
                    case ABORTED -> rethrowSwallowedAbort(tx.state());
                    case IN_DOUBT -> throw new IsolateException("commit outcome of tx " + Long.toHexString(tx.txId())
                            + " is unknown (log flush failed) and the body swallowed the error; not retried");
                    case COMMITTING -> throw new IllegalStateException("body returned while tx was committing");
                }
                return result;
            } catch (TxAbortedException e) {
                if (!e.retryable() || attempt >= options.maxAttempts()) {
                    throw e;
                }
                engine.recordRetry(options.agentId(), attempt);
                backoff(attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IsolateException("interrupted", e);
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new IsolateException("transaction body failed", e);
            } finally {
                if (tx.isActive()) { // the body threw, or the loop is unwinding: never leak locks/snapshots
                    engine.abort(tx.state(), AbortReason.USER_ABORT, "transaction body did not complete", null);
                }
            }
        }
    }

    /** A deliberate {@code tx.abort()} is the body's choice; anything else it swallowed is surfaced. */
    private static void rethrowSwallowedAbort(TxState state) {
        if (state.abortReason() != AbortReason.USER_ABORT) {
            throw new TxAbortedException(state.abortReason(), state.txId(),
                    "the transaction body caught this abort and returned normally", 0);
        }
    }

    private static void backoff(int attempt) {
        long cap = Math.min(MAX_BACKOFF_MILLIS, BASE_BACKOFF_MILLIS << Math.min(attempt, 16));
        long millis = ThreadLocalRandom.current().nextLong(cap + 1); // full jitter
        try {
            // Thread.sleep, not LockSupport.parkNanos: park returns at once if the thread holds a leftover
            // unpark permit (common after lock hand-offs), which silently skipped the backoff and made
            // retrying agents collide again. Measured: ~10 points more wasted tokens under contention.
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IsolateException("interrupted while backing off", e);
        }
    }
}
