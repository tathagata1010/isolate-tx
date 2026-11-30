package dev.isolate.engine;

import dev.isolate.cc.ContentionTracker;
import dev.isolate.cc.KeyVersionIndex;
import dev.isolate.resource.ResourceAdapter;

/**
 * Garbage collection (FR-19): drops versions no running or future transaction can read, prunes the
 * version index the same way, and cools the contention estimates. Keeps memory proportional to live
 * data instead of to history. Runs on demand or periodically (see {@code autoVacuumEvery}).
 *
 * <p><b>Flush before delete.</b> {@code Applied} records are written lazily. If one were lost in a crash
 * after its commit's old versions were vacuumed, recovery would treat the commit as unapplied, hold
 * snapshots just below it, and those snapshots would find nothing to read. So vacuum first makes the
 * log durable: every commit at or below the horizon then has its {@code Applied} record on disk.
 */
final class VacuumService {
    private final SnapshotRegistry snapshots;
    private final Registry<ResourceAdapter> adapters;
    private final KeyVersionIndex index;
    private final ContentionTracker contention;
    private final FencedLog log;

    VacuumService(SnapshotRegistry snapshots, Registry<ResourceAdapter> adapters, KeyVersionIndex index,
                  ContentionTracker contention, FencedLog log) {
        this.snapshots = snapshots;
        this.adapters = adapters;
        this.index = index;
        this.contention = contention;
        this.log = log;
    }

    /** @return the horizon used: nothing at or after it was removed */
    long run() {
        long horizon = snapshots.horizon();
        log.sync(); // one flush per vacuum; see class comment
        for (ResourceAdapter adapter : adapters.all()) {
            adapter.vacuum(horizon);
        }
        index.prune(horizon);
        contention.decayAll();
        return horizon;
    }
}
