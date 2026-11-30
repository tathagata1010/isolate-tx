package dev.isolate.engine;

import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.api.IsolationLevel;
import dev.isolate.api.RecoveryReport;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.cc.Conflict;
import dev.isolate.cc.ContentionTracker;
import dev.isolate.cc.KeyVersionIndex;
import dev.isolate.cc.StripedCommitLocks;
import dev.isolate.cc.ValidationPolicy;
import dev.isolate.clock.CommitWatermark;
import dev.isolate.clock.HybridLogicalClock;
import dev.isolate.log.EffectIntent;
import dev.isolate.log.TxLog;
import dev.isolate.lease.LeaseManager;
import dev.isolate.metrics.IsolateMetrics;
import dev.isolate.metrics.TxEventListener;
import dev.isolate.resource.ResourceAdapter;
import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.Versioned;
import dev.isolate.saga.EffectHandler;
import dev.isolate.saga.SagaHandler;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The transaction coordinator: composition root and orchestrator. <b>Internal API</b>: applications use
 * {@code dev.isolate.Isolate}.
 *
 * <p>Each public method is a short recipe over focused collaborators, which hold the algorithms:
 * <pre>
 *  AccessController   locking strategy + lazy wound-wait locks      (before each access)
 *  CommitProtocol     validate, timestamp, write commit record      (critical section)
 *  CommitFinalizer    apply writes, deliver outbox                  (after the commit point)
 *  SagaCoordinator    intent-logged steps, reverse compensation
 *  RecoveryManager    rebuild state from the log at startup
 *  VacuumService      garbage-collect versions
 *  Reconciler         background completion of anything that failed in-line
 *  EpochFence         "am I still the leader?", one place
 * </pre>
 */
public final class TransactionEngine implements AutoCloseable {
    private final String nodeId;
    private final EpochFence fence;
    private final FencedLog log;
    private final Registry<ResourceAdapter> adapters;
    private final Registry<EffectHandler> effects;
    private final HybridLogicalClock clock;
    private final CommitWatermark watermark;
    private final KeyVersionIndex index = new KeyVersionIndex();
    private final ContentionTracker contention;
    private final SnapshotRegistry snapshots;
    private final TxIdAllocator ids;
    private final AtomicLong ages = new AtomicLong();
    private final AccessController access;
    private final CommitProtocol protocol;
    private final CommitFinalizer finalizer;
    private final SagaCoordinator sagas;
    private final RecoveryManager recovery;
    private final VacuumService vacuum;
    private final Reconciler reconciler;
    private final IsolateMetrics metrics = new IsolateMetrics();
    private final TxEventListener listener;
    private final Duration autoVacuumEvery;

    /**
     * Wires the engine for an epoch that the caller already acquired and fenced the log with.
     * Call {@link #recover()} once before the first {@link #begin}.
     */
    public TransactionEngine(String nodeId, long epoch, LeaseManager leases, TxLog txLog,
                             HybridLogicalClock clock, Map<String, ResourceAdapter> adapterMap,
                             Map<String, SagaHandler> sagaMap, Map<String, EffectHandler> effectMap,
                             EngineSettings settings, TxEventListener extraListener) {
        this.nodeId = nodeId;
        this.listener = extraListener == null ? metrics : TxEventListener.composite(metrics, extraListener);
        // composite() isolates listeners: a throwing listener is logged and can never break a commit
        this.fence = new EpochFence(nodeId, epoch, leases, listener);
        this.log = new FencedLog(txLog, fence);
        this.clock = clock;
        this.watermark = new CommitWatermark(clock);
        this.adapters = new Registry<>("resource adapter", adapterMap);
        this.effects = new Registry<>("effect handler", effectMap);
        Registry<SagaHandler> sagaRegistry = new Registry<>("saga handler", sagaMap);
        this.contention = new ContentionTracker(settings.contentionAlpha(), settings.adaptiveThresholdTokens());
        this.snapshots = new SnapshotRegistry(watermark);
        this.ids = new TxIdAllocator(epoch);
        this.access = new AccessController(contention);
        this.reconciler = new Reconciler(nodeId, fence, settings.backgroundRetry());
        this.protocol = new CommitProtocol(new StripedCommitLocks(settings.commitStripes()), index, watermark, log,
                epoch);
        OutboxDispatcher outbox = new OutboxDispatcher(effects, log, epoch, listener, settings.inlineRetry());
        this.finalizer = new CommitFinalizer(adapters, log, watermark, outbox, reconciler, listener, epoch,
                settings.inlineRetry());
        this.sagas = new SagaCoordinator(sagaRegistry, log, fence, reconciler, listener, settings.inlineRetry());
        this.recovery = new RecoveryManager(log, index, clock, watermark, finalizer, sagas, epoch);
        this.vacuum = new VacuumService(snapshots, adapters, index, contention, log);
        this.autoVacuumEvery = settings.autoVacuumEvery();
    }

    /**
     * Recovers from the log, then starts periodic work. Call exactly once, before the first
     * {@link #begin}. Background maintenance starts only after recovery, so it can never see a
     * half-rebuilt state.
     */
    public RecoveryReport start() {
        RecoveryReport report = recovery.recover();
        if (autoVacuumEvery != null) {
            reconciler.every("auto-vacuum", autoVacuumEvery, vacuum::run);
        }
        return report;
    }

    // ------------------------------------------------------------------ lifecycle

    /** Monotonic priority source for wound-wait; lower = older. Assign once per logical transaction. */
    public long nextAge() {
        return ages.incrementAndGet();
    }

    /**
     * @throws FencedException if this coordinator was replaced
     */
    public TxState begin(TxOptions options, long age) {
        fence.check();
        long snapshot = snapshots.register();
        try {
            TxState tx = new TxState(ids.next(), age, snapshot, options);
            listener.onBegin(tx.txId());
            return tx;
        } catch (RuntimeException e) {
            snapshots.release(snapshot);
            throw e;
        }
    }

    // ------------------------------------------------------------------ reads and writes

    /**
     * Your own write, else the value cached from an earlier read (reads are repeatable), else a fresh
     * read: the <b>latest</b> version under a lock (a current read), otherwise the snapshot version.
     */
    public Optional<String> read(TxState tx, ResourceKey key) {
        ensureActive(tx);
        if (tx.writes.containsKey(key)) {
            return Optional.ofNullable(tx.writes.get(key));
        }
        if (tx.readCache.containsKey(key)) {
            return Optional.ofNullable(tx.readCache.get(key));
        }
        ResourceAdapter adapter = adapters.require(key.namespace());
        Optional<Versioned> version;
        if (lock(tx, key)) {
            version = adapter.readAt(key.id(), Long.MAX_VALUE);
            long bound = Math.max(tx.snapshotTs(), version.map(Versioned::commitTs).orElse(tx.snapshotTs()));
            tx.readBounds.merge(key, bound, Math::min);
            tx.tookCurrentReads = true;
        } else if (tx.options().isolation() == IsolationLevel.READ_COMMITTED) {
            version = adapter.readAt(key.id(), watermark.safeSnapshot()); // latest safe, never validated
        } else {
            version = adapter.readAt(key.id(), tx.snapshotTs());
            tx.readBounds.merge(key, tx.snapshotTs(), Math::min);
        }
        String value = version.map(Versioned::value).orElse(null); // tombstone or absent -> null
        tx.readCache.put(key, value);
        return Optional.ofNullable(value);
    }

    /** Buffers a write ({@code value == null} deletes). Nothing leaves the process before commit. */
    public void write(TxState tx, ResourceKey key, String value) {
        ensureActive(tx);
        adapters.require(key.namespace());
        if (lock(tx, key)) {
            tx.lockBounds.putIfAbsent(key, Math.max(tx.snapshotTs(), index.latest(key)));
        }
        tx.writes.put(key, value);
    }

    // ------------------------------------------------------------------ side effects

    public String executeStep(TxState tx, String step, String payload) {
        ensureActive(tx);
        try {
            return sagas.execute(tx, step, payload);
        } catch (FencedException e) {
            throw abort(tx, AbortReason.FENCED, e.getMessage(), e);
        } catch (SagaCoordinator.StepFailedException e) {
            throw abort(tx, AbortReason.STEP_FAILED, e.getMessage(), e.getCause());
        }
    }

    public void afterCommit(TxState tx, String effect, String payload) {
        ensureActive(tx);
        effects.require(effect); // fail now, not after commit
        tx.effects.add(new EffectIntent(tx.effects.size(), effect, payload));
    }

    // ------------------------------------------------------------------ commit and abort

    /**
     * Validates and commits. Never throws after the commit point: follow-up work that cannot finish now
     * is reported through {@link CommitResult#applyPending()} / {@link CommitResult#pendingEffects()}.
     *
     * @throws TxAbortedException if the transaction did not commit
     * @throws IsolateException if the outcome is unknown (log flush failed; recovery decides)
     */
    public CommitResult commit(TxState tx) {
        ensureActive(tx);
        long start = System.nanoTime();
        ValidationPolicy policy = ValidationPolicy.of(tx.options().isolation(), tx.tookCurrentReads);
        if (tx.isReadOnly()) {
            return commitReadOnly(tx, policy, start);
        }
        tx.moveTo(TxStatus.COMMITTING);
        CommitDecision decision;
        try {
            fence.check();
            decision = protocol.decide(tx, policy);
        } catch (FencedException e) { // from the lease check or the log: nothing was written
            throw abort(tx, AbortReason.FENCED, e.getMessage(), e);
        } catch (RuntimeException | Error e) { // decide() guarantees nothing was written
            abort(tx, AbortReason.INTERNAL_ERROR, "commit failed: " + e, e);
            throw e;
        }
        return switch (decision) {
            case CommitDecision.Conflicted c -> throw conflict(tx, c.conflict());
            case CommitDecision.Committed c -> complete(tx, c, start);
        };
    }

    /** Aborts, compensates saga steps and releases everything. Returns (does not throw) the exception. */
    public TxAbortedException abort(TxState tx, AbortReason reason, String detail, Throwable cause) {
        if (tx.status() == TxStatus.ABORTED) {
            return new TxAbortedException(tx.abortReason(), tx.txId(), tx.abortDetail(), 0, cause);
        }
        tx.markAborted(reason, detail); // throws if already committed: aborting that is a bug
        if (!fence.isHalted()) { // a replaced coordinator leaves compensation to the new leader's recovery
            sagas.compensateAndClose(tx.txId(), tx.steps, reason.name());
        }
        release(tx);
        listener.onAbort(tx.txId(), reason, tx.tokens());
        return new TxAbortedException(reason, tx.txId(), detail, tx.tokens(), cause);
    }

    private CommitResult commitReadOnly(TxState tx, ValidationPolicy policy, long start) {
        try {
            fence.check(); // a zombie's snapshot may miss the new leader's commits: never report it valid
        } catch (FencedException e) {
            throw abort(tx, AbortReason.FENCED, e.getMessage(), e);
        }
        if (tx.tookCurrentReads && policy == ValidationPolicy.READS_AND_WRITES) {
            Optional<Conflict> c = protocol.validateReadOnly(tx, policy);
            if (c.isPresent()) {
                throw conflict(tx, c.get());
            }
        }
        tx.moveTo(TxStatus.COMMITTING);
        tx.moveTo(TxStatus.COMMITTED);
        release(tx);
        listener.onCommit(tx.txId(), tx.tokens(), System.nanoTime() - start, true);
        return CommitResult.readOnly(tx.txId(), tx.snapshotTs());
    }

    private CommitResult complete(TxState tx, CommitDecision.Committed c, long start) {
        try {
            log.awaitDurable(c.lsn());
        } catch (RuntimeException e) { // the coordinator has halted (FencedLog); recovery will decide
            tx.moveTo(TxStatus.IN_DOUBT);
            release(tx);
            throw new IsolateException("commit outcome unknown for tx " + Long.toHexString(tx.txId())
                    + ": the log flush failed and this coordinator stopped; recovery decides", e);
        }
        tx.moveTo(TxStatus.COMMITTED); // durable: from here on we only finish, never fail
        CommitFinalizer.Outcome outcome;
        try {
            outcome = finalizer.finish(c.record(), false, new HashSet<>(), () -> release(tx));
        } catch (FencedException e) { // committed; the new leader finishes it from the log
            fence.fenced(e);
            outcome = new CommitFinalizer.Outcome(false, 0, c.record().effects().size());
        } finally {
            release(tx); // no-op if already released after the apply
        }
        contention.recordSuccess(tx.writes.keySet());
        contention.recordSuccess(tx.readBounds.keySet());
        listener.onCommit(tx.txId(), tx.tokens(), System.nanoTime() - start, false);
        return new CommitResult(tx.txId(), c.record().commitTs(), false, !outcome.applied(), outcome.pendingEffects());
    }

    private TxAbortedException conflict(TxState tx, Conflict c) {
        contention.recordConflict(c.key());
        AbortReason reason = c.type() == Conflict.Type.WRITE_WRITE
                ? AbortReason.WRITE_WRITE_CONFLICT : AbortReason.READ_WRITE_CONFLICT;
        return abort(tx, reason, c.key() + " was committed at " + HybridLogicalClock.format(c.conflictingTs())
                + ", after snapshot " + HybridLogicalClock.format(tx.snapshotTs()), null);
    }

    // ------------------------------------------------------------------ helpers

    private void ensureActive(TxState tx) {
        if (!tx.isActive()) {
            throw new IllegalStateException("transaction " + Long.toHexString(tx.txId()) + " is " + tx.status());
        }
        if (tx.isWounded()) {
            throw abort(tx, AbortReason.WOUNDED, "wounded to break a potential deadlock", null);
        }
    }

    /** @return true if {@code tx} now holds an exclusive lock on {@code key} */
    private boolean lock(TxState tx, ResourceKey key) {
        return switch (access.acquire(tx, key)) {
            case UNLOCKED -> false;
            case LOCKED -> true;
            case WOUNDED -> throw abort(tx, AbortReason.WOUNDED, "wounded to break a potential deadlock", null);
            case TIMED_OUT -> throw abort(tx, AbortReason.LOCK_TIMEOUT,
                    "waited " + tx.options().lockTimeout() + " for " + key, null);
            case INTERRUPTED -> throw abort(tx, AbortReason.INTERRUPTED, "interrupted while waiting for " + key, null);
        };
    }

    private void release(TxState tx) {
        if (tx.claimRelease()) {
            access.releaseAll(tx);
            snapshots.release(tx.snapshotTs());
        }
    }

    // ------------------------------------------------------------------ operations

    /** Reports a retry by the managed retry loop to metrics and listeners. */
    public void recordRetry(String agentId, int attempt) {
        listener.onRetry(agentId, attempt);
    }

    public long vacuum() {
        return vacuum.run();
    }

    public IsolateMetrics.Snapshot metrics() {
        return metrics.snapshot();
    }

    public long epoch() {
        return fence.epoch();
    }

    public String nodeId() {
        return nodeId;
    }

    public boolean isFenced() {
        return fence.isFenced();
    }

    public int inFlightCommits() {
        return watermark.inFlightCount();
    }

    public int activeTransactions() {
        return snapshots.activeCount();
    }

    /** Work handed to the background reconciler and not finished yet. */
    public int pendingBackgroundWork() {
        return reconciler.pending();
    }

    public boolean awaitBackgroundIdle(Duration timeout) throws InterruptedException {
        return reconciler.awaitIdle(timeout);
    }

    public int lockWaiters() {
        return access.waitingCount();
    }

    /** Stops background work. Running transactions are not aborted; their locks die with the process. */
    @Override
    public void close() {
        reconciler.close();
    }
}
