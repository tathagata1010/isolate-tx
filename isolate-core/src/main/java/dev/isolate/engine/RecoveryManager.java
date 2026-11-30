package dev.isolate.engine;

import dev.isolate.api.RecoveryReport;
import dev.isolate.cc.KeyVersionIndex;
import dev.isolate.clock.CommitWatermark;
import dev.isolate.clock.HybridLogicalClock;
import dev.isolate.log.LogRecord;
import dev.isolate.log.TxLog;
import dev.isolate.resource.WriteIntent;
import dev.isolate.saga.StepRecord;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Brings a new coordinator up to date from the log (LLD §9). Runs once, before any transaction begins.
 *
 * <ol>
 *   <li>Rebuild the version index and move the clock past every recovered commit, so no new timestamp
 *       can ever land at or below one already in the log.</li>
 *   <li>Mark committed-but-unapplied transactions as in flight, so no snapshot passes them before their
 *       writes are visible again.</li>
 *   <li>Finish every committed transaction (apply, deliver) through the same {@link CommitFinalizer} the
 *       commit path uses.</li>
 *   <li>Compensate in-doubt transactions (saga steps started, never committed).</li>
 * </ol>
 * Work that cannot finish now (a resource still down) continues in the background instead of failing
 * startup.
 */
final class RecoveryManager {
    private final TxLog log;
    private final KeyVersionIndex index;
    private final HybridLogicalClock clock;
    private final CommitWatermark watermark;
    private final CommitFinalizer finalizer;
    private final SagaCoordinator sagas;
    private final long epoch;

    RecoveryManager(TxLog log, KeyVersionIndex index, HybridLogicalClock clock, CommitWatermark watermark,
                    CommitFinalizer finalizer, SagaCoordinator sagas, long epoch) {
        this.log = log;
        this.index = index;
        this.clock = clock;
        this.watermark = watermark;
        this.finalizer = finalizer;
        this.sagas = sagas;
        this.epoch = epoch;
    }

    RecoveryReport recover() {
        List<LogRecord> records = log.readAll();
        Collection<LogReplay.TxHistory> histories = LogReplay.group(records).values();

        // Order matters: hold snapshots back BEFORE anything else becomes visible, so no snapshot or
        // vacuum horizon computed meanwhile can pass an unapplied commit.
        long maxTs = 0;
        for (LogReplay.TxHistory h : histories) {
            if (h.committed != null) {
                maxTs = Math.max(maxTs, h.committed.commitTs());
                if (!h.applied) {
                    watermark.registerInFlight(h.committed.commitTs());
                }
            }
        }
        clock.observe(maxTs);
        for (LogReplay.TxHistory h : histories) {
            if (h.committed != null) {
                for (WriteIntent w : h.committed.writes()) {
                    index.advance(w.key(), h.committed.commitTs());
                }
            }
        }

        int reapplied = 0;
        int redelivered = 0;
        int compensated = 0;
        int pending = 0;
        for (LogReplay.TxHistory h : histories) {
            if (h.committed != null) {
                CommitFinalizer.Outcome o = finalizer.finish(h.committed, h.applied, h.delivered, () -> { });
                reapplied += h.applied ? 0 : 1;
                redelivered += o.delivered();
                pending += (o.applied() ? 0 : 1) + o.pendingEffects();
            } else if (h.inDoubt()) {
                if (sagas.compensateAndClose(h.txId, toStepRecords(h), "RECOVERED_IN_DOUBT")) {
                    compensated++;
                } else {
                    pending++;
                }
            }
        }
        return new RecoveryReport(epoch, records.size(), reapplied, redelivered, compensated, pending);
    }

    /** The result of a step that was in flight during the crash is unknown: compensate with null. */
    private static List<StepRecord> toStepRecords(LogReplay.TxHistory h) {
        List<StepRecord> steps = new ArrayList<>(h.steps.size());
        for (LogRecord.StepIntent s : h.steps) {
            steps.add(new StepRecord(s.seq(), s.step(), s.payload(), null));
        }
        return steps;
    }
}
