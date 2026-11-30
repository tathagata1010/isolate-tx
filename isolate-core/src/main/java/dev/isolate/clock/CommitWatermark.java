package dev.isolate.clock;

import java.util.TreeSet;

/**
 * Tracks commits that are decided but not yet applied, and answers "which snapshot is safe to read?".
 *
 * <p>A snapshot at timestamp {@code s} is safe when every commit with timestamp {@code <= s} is already
 * visible in the resource adapters. That is {@code lowest in-flight commit - 1}, or "now" when nothing
 * is in flight. The same idea as closed timestamps in Spanner and CockroachDB.
 *
 * <p>{@link #allocate()} and {@link #safeSnapshot()} share one lock so a reader can never take a
 * snapshot above a commit timestamp that was issued but not yet registered as in flight.
 */
public final class CommitWatermark {
    private final HybridLogicalClock clock;
    private final TreeSet<Long> inFlight = new TreeSet<>();

    public CommitWatermark(HybridLogicalClock clock) {
        this.clock = clock;
    }

    /** Issue a commit timestamp and mark it in flight, atomically. */
    public synchronized long allocate() {
        long ts = clock.now();
        inFlight.add(ts);
        return ts;
    }

    /**
     * Mark an already-decided commit (found in the log during recovery) as in flight, so no snapshot
     * passes it before its writes are re-applied. The clock must already be past {@code commitTs}.
     */
    public synchronized void registerInFlight(long commitTs) {
        inFlight.add(commitTs);
    }

    /** The commit is fully applied; snapshots may now include it. */
    public synchronized void complete(long commitTs) {
        inFlight.remove(commitTs);
    }

    public synchronized long safeSnapshot() {
        return inFlight.isEmpty() ? clock.now() : inFlight.first() - 1;
    }

    public synchronized int inFlightCount() {
        return inFlight.size();
    }
}
