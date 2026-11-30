package dev.isolate.engine;

import dev.isolate.api.AbortReason;
import dev.isolate.api.TxOptions;
import dev.isolate.cc.LockManager;
import dev.isolate.log.EffectIntent;
import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.WriteIntent;
import dev.isolate.saga.StepRecord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything the engine knows about one transaction: identity, lifecycle and footprint (reads,
 * writes, saga steps, outbox). The public {@code AgentTransaction} is a thin handle over this object.
 *
 * <p>Not thread-safe: a transaction is driven by one thread at a time. The single exception is the
 * {@code wounded} flag, which the lock manager sets from other threads (volatile).
 */
public final class TxState implements LockManager.Owner {
    private final long txId;
    private final long age;
    private final long snapshotTs;
    private final TxOptions options;

    private TxStatus status = TxStatus.ACTIVE;
    private AbortReason abortReason;
    private String abortDetail;
    private long tokens;
    private volatile boolean wounded;
    private boolean released;

    /** Buffered writes in first-write order; a {@code null} value is a delete. */
    final Map<ResourceKey, String> writes = new LinkedHashMap<>();
    /** First value read per key ({@code null} = absent): reads are repeatable within a transaction. */
    final Map<ResourceKey, String> readCache = new HashMap<>();
    /** key -> newest commit timestamp already accounted for when the key was read (validation bound). */
    final Map<ResourceKey, Long> readBounds = new HashMap<>();
    /** key -> newest commit timestamp when the key was locked for a blind write. */
    final Map<ResourceKey, Long> lockBounds = new HashMap<>();
    /** True once any read bypassed the snapshot (a current read under a lock). */
    boolean tookCurrentReads;
    final List<StepRecord> steps = new ArrayList<>();
    final List<EffectIntent> effects = new ArrayList<>();

    TxState(long txId, long age, long snapshotTs, TxOptions options) {
        this.txId = txId;
        this.age = age;
        this.snapshotTs = snapshotTs;
        this.options = options;
    }

    // ------------------------------------------------------------------ lifecycle

    void moveTo(TxStatus next) {
        if (!status.canMoveTo(next)) {
            throw new IllegalStateException("transaction " + Long.toHexString(txId) + ": " + status + " -> " + next);
        }
        status = next;
    }

    void markAborted(AbortReason reason, String detail) {
        moveTo(TxStatus.ABORTED);
        this.abortReason = reason;
        this.abortDetail = detail;
    }

    /** Returns true exactly once: the caller then releases locks and the snapshot. */
    boolean claimRelease() {
        if (released) {
            return false;
        }
        released = true;
        return true;
    }

    // ------------------------------------------------------------------ footprint

    /** Nothing to log or apply: commits for free at its snapshot. */
    boolean isReadOnly() {
        return writes.isEmpty() && effects.isEmpty() && steps.isEmpty();
    }

    /**
     * The newest commit already accounted for before writing {@code key}: what was read (read-modify-
     * write), else what was current when it was locked, else the snapshot (a blind optimistic write).
     */
    long writeBound(ResourceKey key) {
        Long read = readBounds.get(key);
        if (read != null) {
            return read;
        }
        return lockBounds.getOrDefault(key, snapshotTs);
    }

    Map<ResourceKey, Long> writeBounds() {
        Map<ResourceKey, Long> bounds = new LinkedHashMap<>(writes.size() * 2);
        for (ResourceKey k : writes.keySet()) {
            bounds.put(k, writeBound(k));
        }
        return bounds;
    }

    List<WriteIntent> writeIntents() {
        List<WriteIntent> list = new ArrayList<>(writes.size());
        writes.forEach((k, v) -> list.add(new WriteIntent(k, v)));
        return list;
    }

    // ------------------------------------------------------------------ public view

    public long txId() {
        return txId;
    }

    public long snapshotTs() {
        return snapshotTs;
    }

    public TxOptions options() {
        return options;
    }

    public TxStatus status() {
        return status;
    }

    public boolean isActive() {
        return status == TxStatus.ACTIVE;
    }

    public AbortReason abortReason() {
        return abortReason;
    }

    public String abortDetail() {
        return abortDetail;
    }

    public long tokens() {
        return tokens;
    }

    public void addTokens(long n) {
        if (n < 0) {
            throw new IllegalArgumentException("tokens must be >= 0");
        }
        tokens = Math.addExact(tokens, n);
    }

    @Override
    public long age() {
        return age;
    }

    @Override
    public void wound() {
        wounded = true;
    }

    @Override
    public boolean isWounded() {
        return wounded;
    }

    @Override
    public String toString() {
        return "Tx[" + Long.toHexString(txId) + ", " + options.agentId() + ", " + status + "]";
    }
}
