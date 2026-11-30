package dev.isolate.log;

import java.util.List;

/**
 * Durable, fenced, append-only write-ahead log.
 *
 * <p>Appending is split in two so that durability can be batched (<b>group commit</b>):
 * <ol>
 *   <li>{@link #write} places the record at the end of the log, in order, and returns its log sequence
 *       number (LSN). Cheap; the coordinator calls it while holding commit stripes to fix the order.</li>
 *   <li>{@link #awaitDurable} blocks until every record up to that LSN survives a crash. Called after the
 *       stripes are released, so many commits share one disk flush.</li>
 * </ol>
 * A record is not "logged" until {@code awaitDurable} returns. Because durability is a prefix property,
 * a record is never durable while an earlier one is not.
 *
 * <p>Every write is fenced: a record whose epoch is lower than the highest epoch already in the log is
 * rejected with {@link dev.isolate.api.FencedException}. Phase 2 adds a Raft-replicated implementation
 * behind this same interface (ADR-003).
 */
public interface TxLog extends AutoCloseable {

    /** Appends in log order; returns the record's LSN. May not be durable yet. */
    long write(LogRecord record);

    /** Blocks until all records up to {@code lsn} are durable. */
    void awaitDurable(long lsn);

    /** Write and wait: the record is durable on return. */
    default void append(LogRecord record) {
        awaitDurable(write(record));
    }

    /** Makes every record written so far durable (used before vacuum deletes old versions). */
    default void sync() {
    }

    /** Every record, in log order. */
    List<LogRecord> readAll();

    /** Highest epoch of any record in the log (0 if empty). Seeds the next coordinator's epoch. */
    long highestEpoch();

    @Override
    default void close() {
    }
}
