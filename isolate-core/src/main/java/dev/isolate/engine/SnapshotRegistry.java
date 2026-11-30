package dev.isolate.engine;

import dev.isolate.clock.CommitWatermark;

import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Tracks the snapshots of running transactions so vacuum never removes a version someone can still
 * read.
 *
 * <p>Taking a snapshot and registering it happen under one lock, and the vacuum horizon is computed
 * under the same lock. Because the safe watermark never moves backwards, a transaction that registers
 * after a horizon was computed always gets a snapshot at or above it. A counted multiset ({@code
 * snapshot -> count}) keeps register, release and horizon at O(log n).
 */
final class SnapshotRegistry {
    private final CommitWatermark watermark;
    private final ReentrantLock lock = new ReentrantLock();
    private final TreeMap<Long, Integer> active = new TreeMap<>();

    SnapshotRegistry(CommitWatermark watermark) {
        this.watermark = watermark;
    }

    /** Takes a safe snapshot timestamp and registers it as in use. */
    long register() {
        lock.lock();
        try {
            long snapshot = watermark.safeSnapshot();
            active.merge(snapshot, 1, Integer::sum);
            return snapshot;
        } finally {
            lock.unlock();
        }
    }

    void release(long snapshot) {
        lock.lock();
        try {
            active.computeIfPresent(snapshot, (k, n) -> n == 1 ? null : n - 1);
        } finally {
            lock.unlock();
        }
    }

    /** Oldest timestamp any running or future transaction may read. */
    long horizon() {
        lock.lock();
        try {
            long safe = watermark.safeSnapshot();
            return active.isEmpty() ? safe : Math.min(active.firstKey(), safe);
        } finally {
            lock.unlock();
        }
    }

    int activeCount() {
        lock.lock();
        try {
            return active.values().stream().mapToInt(Integer::intValue).sum();
        } finally {
            lock.unlock();
        }
    }
}
