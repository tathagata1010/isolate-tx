package dev.isolate.engine;

import dev.isolate.cc.Conflict;
import dev.isolate.cc.KeyVersionIndex;
import dev.isolate.cc.StripedCommitLocks;
import dev.isolate.cc.ValidationPolicy;
import dev.isolate.clock.CommitWatermark;
import dev.isolate.log.LogRecord;
import dev.isolate.resource.ResourceKey;

import java.util.Map;
import java.util.Optional;

/**
 * The critical section of a commit: validate, take a timestamp, write the commit record (LLD §5).
 *
 * <p>Stripes are held only for these steps; durability ({@code awaitDurable}), applying writes and
 * delivering effects all happen after they are released. Per key, the stripes make timestamp order,
 * log order and version-index order agree.
 *
 * <p><b>Failure guarantee:</b> if {@link #decide} throws, no commit record was written and no timestamp
 * was left in flight, so the caller can simply abort.
 */
final class CommitProtocol {
    private final StripedCommitLocks stripes;
    private final KeyVersionIndex index;
    private final CommitWatermark watermark;
    private final FencedLog log;
    private final long epoch;

    CommitProtocol(StripedCommitLocks stripes, KeyVersionIndex index, CommitWatermark watermark, FencedLog log,
                   long epoch) {
        this.stripes = stripes;
        this.index = index;
        this.watermark = watermark;
        this.log = log;
        this.epoch = epoch;
    }

    CommitDecision decide(TxState tx, ValidationPolicy policy) {
        Map<ResourceKey, Long> writeBounds = tx.writeBounds();
        try (StripedCommitLocks.Held held = stripes.lockAll(policy.keysToLock(tx.readBounds, writeBounds))) {
            Optional<Conflict> conflict = policy.validate(tx.readBounds, writeBounds, index);
            if (conflict.isPresent()) {
                return new CommitDecision.Conflicted(conflict.get());
            }
            long commitTs = watermark.allocate();
            LogRecord.Committed record = new LogRecord.Committed(tx.txId(), epoch, commitTs,
                    tx.options().agentId(), tx.writeIntents(), tx.effects);
            long lsn;
            try {
                lsn = log.write(record); // ◀── the commit point, once durable
            } catch (Throwable t) {      // incl. FencedException: nothing was written
                watermark.complete(commitTs);
                throw t;
            }
            for (ResourceKey k : writeBounds.keySet()) {
                index.advance(k, commitTs);
            }
            return new CommitDecision.Committed(record, lsn);
        }
    }

    /**
     * A read-only transaction that took current reads has no single snapshot behind it, so its reads
     * must still be current. No timestamp and no log record are needed.
     */
    Optional<Conflict> validateReadOnly(TxState tx, ValidationPolicy policy) {
        Map<ResourceKey, Long> none = Map.of();
        try (StripedCommitLocks.Held held = stripes.lockAll(policy.keysToLock(tx.readBounds, none))) {
            return policy.validate(tx.readBounds, none, index);
        }
    }
}
