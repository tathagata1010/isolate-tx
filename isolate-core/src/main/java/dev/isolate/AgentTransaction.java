package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.TransactionEngine;
import dev.isolate.engine.TxState;
import dev.isolate.engine.TxStatus;
import dev.isolate.resource.ResourceKey;

import java.util.Objects;
import java.util.Optional;

/**
 * One unit of agent work: a thin handle that delegates every operation to the engine.
 *
 * <pre>{@code
 * try (AgentTransaction tx = isolate.begin(TxOptions.snapshot("triage-agent"))) {
 *     String status = tx.read(ticket).orElse("new");
 *     tx.write(ticket, "triaged");
 *     tx.commit();
 * }   // closing without commit aborts
 * }</pre>
 *
 * <p>Nothing written here leaves the process before {@link #commit()} succeeds, except saga steps run
 * with {@link #eager}, which are compensated if the transaction aborts.
 *
 * <p><b>Threading:</b> use a transaction from one thread at a time (typically one virtual thread per
 * agent). Different transactions may run concurrently.
 */
public final class AgentTransaction implements AutoCloseable {
    private final TransactionEngine engine;
    private final TxState state;

    AgentTransaction(TransactionEngine engine, TxState state) {
        this.engine = engine;
        this.state = state;
    }

    /**
     * Reads a resource. Returns your own buffered write if there is one; otherwise the value this
     * transaction already read (reads are repeatable); otherwise, while holding a lock (PESSIMISTIC, or
     * ADAPTIVE on a hot key), the latest committed version; otherwise the version visible at your
     * snapshot. Under {@code READ_COMMITTED} that last case is the latest safely committed version at
     * the time of this first read, and it is not validated at commit.
     *
     * @return empty if the resource does not exist (or was deleted)
     */
    public Optional<String> read(ResourceKey key) {
        return engine.read(state, Objects.requireNonNull(key, "key"));
    }

    /** Buffers a write; it reaches the external system only after a successful commit. */
    public void write(ResourceKey key, String value) {
        Objects.requireNonNull(value, "value (use delete() to remove a resource)");
        engine.write(state, Objects.requireNonNull(key, "key"), value);
    }

    /** Buffers a deletion. */
    public void delete(ResourceKey key) {
        engine.write(state, Objects.requireNonNull(key, "key"), null);
    }

    /**
     * Runs a reversible side effect now (saga step). Its intent is logged first; if the transaction later
     * aborts, or the coordinator crashes before commit, the step is compensated.
     *
     * @return the handler's result
     */
    public String eager(String step, String payload) {
        return engine.executeStep(state, Objects.requireNonNull(step, "step"), payload);
    }

    /** Queues an irreversible effect. Delivered only after a successful commit, never on abort. */
    public void afterCommit(String effect, String payload) {
        engine.afterCommit(state, Objects.requireNonNull(effect, "effect"), payload);
    }

    /** Adds tokens the agent spent in this attempt: useful if it commits, wasted if it aborts. */
    public void recordTokens(long tokens) {
        state.addTokens(tokens);
    }

    /**
     * Commits. On return the commit is durable; check {@link CommitResult#isComplete()} if you need to
     * know whether every write is already visible and every effect delivered.
     *
     * @throws dev.isolate.api.TxAbortedException if the transaction did not commit
     */
    public CommitResult commit() {
        return engine.commit(state);
    }

    /** Aborts and compensates saga steps. A no-op if the transaction already finished. */
    public void abort() {
        if (state.isActive()) {
            engine.abort(state, AbortReason.USER_ABORT, "aborted by agent", null);
        }
    }

    /** Aborts the transaction if it was neither committed nor aborted. */
    @Override
    public void close() {
        if (state.isActive()) {
            engine.abort(state, AbortReason.USER_ABORT, "closed without commit", null);
        }
    }

    public long txId() {
        return state.txId();
    }

    public long snapshotTs() {
        return state.snapshotTs();
    }

    public long tokens() {
        return state.tokens();
    }

    public TxOptions options() {
        return state.options();
    }

    public TxStatus status() {
        return state.status();
    }

    public boolean isActive() {
        return state.isActive();
    }

    /** Why the transaction aborted, or {@code null} if it did not abort. */
    public AbortReason abortReason() {
        return state.abortReason();
    }

    /** Wound-wait priority: lower is older. Kept across retries by {@link Isolate#run}. */
    public long age() {
        return state.age();
    }

    /** True if an older transaction wounded this one; it aborts at its next call. */
    public boolean isWounded() {
        return state.isWounded();
    }

    TxState state() {
        return state;
    }

    @Override
    public String toString() {
        return state.toString();
    }
}
