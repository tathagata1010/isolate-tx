package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.clock.CommitWatermark;
import dev.isolate.log.LogRecord;
import dev.isolate.metrics.TxEventListener;
import dev.isolate.resource.ResourceAdapter;
import dev.isolate.resource.WriteIntent;

import java.util.HashSet;
import java.util.Set;

/**
 * Everything after the commit point: apply writes, then deliver effects (shared by the commit path and
 * recovery, so the two can never drift apart).
 *
 * <p>Order matters: effects are delivered only after the writes are applied and visible, so an email
 * never announces a change readers cannot see yet. If a step fails beyond its in-line retries, the rest
 * moves to the {@link Reconciler}; the commit itself is final and is never reported as failed.
 *
 * <p>The commit's timestamp leaves the {@link CommitWatermark} only once every write is applied. That is
 * what keeps snapshot reads consistent, at the price that a long outage holds snapshots back.
 */
final class CommitFinalizer {
    private static final System.Logger LOG = System.getLogger(CommitFinalizer.class.getName());

    /**
     * @param applied        every write reached its resource
     * @param delivered      effects delivered in-line
     * @param pendingEffects effects handed to background delivery
     */
    record Outcome(boolean applied, int delivered, int pendingEffects) {
    }

    private final Registry<ResourceAdapter> adapters;
    private final FencedLog log;
    private final CommitWatermark watermark;
    private final OutboxDispatcher outbox;
    private final Reconciler reconciler;
    private final TxEventListener listener;
    private final long epoch;
    private final RetryPolicy retry;

    CommitFinalizer(Registry<ResourceAdapter> adapters, FencedLog log, CommitWatermark watermark,
                    OutboxDispatcher outbox, Reconciler reconciler, TxEventListener listener, long epoch,
                    RetryPolicy retry) {
        this.adapters = adapters;
        this.log = log;
        this.watermark = watermark;
        this.outbox = outbox;
        this.reconciler = reconciler;
        this.listener = listener;
        this.epoch = epoch;
        this.retry = retry;
    }

    /**
     * Finishes a durable commit as far as possible right now and schedules the rest.
     *
     * @param alreadyApplied true if the log already holds an {@code Applied} record (recovery)
     * @param delivered      sequence numbers already delivered (recovery); copied, not modified
     * @param afterApply     runs once the writes are applied (or handed to the background), before
     *                       effects are delivered; the commit path releases locks here so a slow email
     *                       handler never blocks other agents
     * @throws FencedException if this coordinator was replaced; the new leader finishes the work
     */
    Outcome finish(LogRecord.Committed record, boolean alreadyApplied, Set<Integer> delivered,
                   Runnable afterApply) {
        Set<Integer> done = new HashSet<>(delivered);
        if (!alreadyApplied && !tryApply(record)) {
            boolean[] applied = {false}; // only touched by the single reconciler thread
            reconciler.submitCritical("finish tx " + Long.toHexString(record.txId()), () -> {
                if (!applied[0]) {
                    applyOnce(record);
                    applied[0] = true;
                }
                deliverOrThrow(record, done);
            });
            afterApply.run();
            listener.onDeferred(record.txId(), "apply"); // after scheduling: a listener can't block it
            return new Outcome(false, 0, record.effects().size() - done.size());
        }
        afterApply.run(); // writes are visible: locks are no longer needed while effects are sent
        OutboxDispatcher.Result result = outbox.deliver(record, done);
        if (!result.pending().isEmpty()) {
            reconciler.submit("deliver effects of tx " + Long.toHexString(record.txId()),
                    () -> deliverOrThrow(record, done));
            listener.onDeferred(record.txId(), "effects");
        }
        return new Outcome(true, result.delivered(), result.pending().size());
    }

    private boolean tryApply(LogRecord.Committed record) {
        try {
            Retrier.run("apply tx " + Long.toHexString(record.txId()), retry, () -> applyOnce(record));
            return true;
        } catch (FencedException e) {
            throw e;
        } catch (IsolateException e) {
            LOG.log(System.Logger.Level.WARNING, "{0}; continuing in the background", e.getMessage());
            return false;
        }
    }

    /** Idempotent: re-applying a write with the same (commitTs, txId) is a no-op in every adapter. */
    private void applyOnce(LogRecord.Committed record) {
        for (WriteIntent w : record.writes()) {
            adapters.require(w.key().namespace())
                    .apply(w.key().id(), w.value(), record.commitTs(), record.txId(), epoch);
        }
        log.appendBestEffort(new LogRecord.Applied(record.txId(), epoch));
        watermark.complete(record.commitTs()); // snapshots may now include this commit
    }

    private void deliverOrThrow(LogRecord.Committed record, Set<Integer> done) {
        OutboxDispatcher.Result result = outbox.deliver(record, done);
        if (!result.pending().isEmpty()) {
            throw new IsolateException(result.pending().size() + " effect(s) still undelivered");
        }
    }
}
