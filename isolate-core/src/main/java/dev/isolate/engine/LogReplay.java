package dev.isolate.engine;

import dev.isolate.log.LogRecord;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Folds the log into one history per transaction. A pure function, with no I/O and no side effects,
 * so recovery decisions can be unit-tested from a list of records.
 */
final class LogReplay {

    /** What the log says about one transaction. */
    static final class TxHistory {
        final long txId;
        final List<LogRecord.StepIntent> steps = new ArrayList<>();
        final Set<Integer> delivered = new HashSet<>();
        LogRecord.Committed committed;
        boolean applied;
        boolean aborted;

        TxHistory(long txId) {
            this.txId = txId;
        }

        /** Started saga steps but neither committed nor finished aborting: must be compensated. */
        boolean inDoubt() {
            return committed == null && !aborted && !steps.isEmpty();
        }
    }

    private LogReplay() {
    }

    /** @return histories in log order of each transaction's first record */
    static Map<Long, TxHistory> group(List<LogRecord> records) {
        Map<Long, TxHistory> txs = new LinkedHashMap<>();
        for (LogRecord r : records) {
            if (r instanceof LogRecord.EpochStarted) {
                continue;
            }
            TxHistory h = txs.computeIfAbsent(r.txId(), TxHistory::new);
            switch (r) {
                case LogRecord.StepIntent s -> h.steps.add(s);
                case LogRecord.Committed c -> h.committed = c;
                case LogRecord.Applied a -> h.applied = true;
                case LogRecord.EffectDelivered d -> h.delivered.add(d.seq());
                case LogRecord.Aborted a -> h.aborted = true;
                case LogRecord.EpochStarted e -> { } // skipped above
            }
        }
        return txs;
    }
}
