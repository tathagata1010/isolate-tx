package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.log.LogRecord;
import dev.isolate.log.TxLog;

import java.util.List;

/**
 * Decorator over a {@link TxLog} that reports fencing and durability failures to the {@link EpochFence},
 * so fencing detection lives in exactly one place instead of every call site.
 */
final class FencedLog implements TxLog {
    private static final System.Logger LOG = System.getLogger(FencedLog.class.getName());

    private final TxLog delegate;
    private final EpochFence fence;

    FencedLog(TxLog delegate, EpochFence fence) {
        this.delegate = delegate;
        this.fence = fence;
    }

    @Override
    public long write(LogRecord record) {
        try {
            return delegate.write(record);
        } catch (FencedException e) {
            throw fence.fenced(e);
        }
    }

    /** A failed flush leaves durability unknown: halt the coordinator (fail-stop) and rethrow. */
    @Override
    public void awaitDurable(long lsn) {
        try {
            delegate.awaitDurable(lsn);
        } catch (RuntimeException e) {
            fence.failStop("log flush failed", e);
            throw e;
        }
    }

    @Override
    public void sync() {
        try {
            delegate.sync();
        } catch (RuntimeException e) {
            fence.failStop("log flush failed", e);
            throw e;
        }
    }

    /**
     * For bookkeeping records (Applied, EffectDelivered, Aborted) whose loss only causes harmless
     * idempotent replay during recovery: re-apply, re-deliver (same idempotency key), re-compensate.
     * The record is written but <b>not flushed</b>; it becomes durable with the next commit's flush.
     * This keeps durable commits at one disk flush each (shared by group commit). Never throws.
     *
     * @return true if the record was written
     */
    boolean appendBestEffort(LogRecord record) {
        try {
            write(record);
            return true;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "could not log {0} for tx {1}: {2}",
                    record.getClass().getSimpleName(), Long.toHexString(record.txId()), e.getMessage());
            return false;
        }
    }

    @Override
    public List<LogRecord> readAll() {
        return delegate.readAll();
    }

    @Override
    public long highestEpoch() {
        return delegate.highestEpoch();
    }
}
