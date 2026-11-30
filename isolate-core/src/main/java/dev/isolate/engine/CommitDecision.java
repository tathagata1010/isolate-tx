package dev.isolate.engine;

import dev.isolate.cc.Conflict;
import dev.isolate.log.LogRecord;

/** What {@link CommitProtocol#decide} concluded. Exhaustive: callers switch over it. */
sealed interface CommitDecision {

    /** Validation passed and the commit record was written at {@code lsn} (durability still pending). */
    record Committed(LogRecord.Committed record, long lsn) implements CommitDecision {
    }

    /** A concurrent commit invalidated something this transaction read or wrote. */
    record Conflicted(Conflict conflict) implements CommitDecision {
    }
}
