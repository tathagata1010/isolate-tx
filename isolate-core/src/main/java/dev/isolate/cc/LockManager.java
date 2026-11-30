package dev.isolate.cc;

import dev.isolate.resource.ResourceKey;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exclusive per-key locks with <b>lazy wound-wait</b>: wound-wait (Rosenkrantz et al., 1978) adapted to
 * transactions whose work is expensive.
 *
 * <p>Classic wound-wait aborts a younger holder as soon as an older transaction asks for its lock. For
 * agents that is the worst possible moment: the holder has usually just paid for an LLM call. The
 * benchmark measured 89% of tokens wasted that way under contention. So:
 * <ul>
 *   <li>Older requester, younger holder that is <b>busy</b> (not waiting for a lock): the requester waits.
 *       The holder is making progress and will release soon.</li>
 *   <li>Older requester, younger holder that is <b>blocked</b> on another lock: the holder is wounded.
 *       Only blocked transactions can be part of a deadlock cycle.</li>
 *   <li>Younger requester, older holder: the requester waits.</li>
 * </ul>
 *
 * <p><b>Why it is still deadlock-free.</b> Any waits-for cycle must contain an edge from an older
 * transaction to a younger one (ages cannot decrease all the way around a cycle). Every member of a
 * cycle is blocked, so that younger transaction is blocked, and the older one re-checks on every poll
 * and wounds it within one poll interval. Ages are kept across retries by {@code Isolate.run}, so a
 * transaction only gets older and cannot starve.
 */
public final class LockManager {

    /** What the lock manager needs to know about a transaction. */
    public interface Owner {
        /** Lower = older = higher priority. */
        long age();

        void wound();

        boolean isWounded();
    }

    public enum Outcome {
        ACQUIRED,
        WOUNDED,
        TIMEOUT
    }

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private final ReentrantLock mutex = new ReentrantLock();
    private final Condition released = mutex.newCondition();
    private final Map<ResourceKey, Owner> owners = new HashMap<>();
    private final Map<Owner, Set<ResourceKey>> held = new IdentityHashMap<>();
    private final Set<Owner> blocked = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private long wounds;

    public Outcome acquire(Owner tx, ResourceKey key, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        mutex.lock();
        try {
            while (true) {
                if (tx.isWounded()) {
                    return Outcome.WOUNDED;
                }
                Owner holder = owners.get(key);
                if (holder == null || holder == tx) {
                    owners.put(key, tx);
                    held.computeIfAbsent(tx, t -> new HashSet<>()).add(key);
                    return Outcome.ACQUIRED;
                }
                if (tx.age() < holder.age() && blocked.contains(holder) && !holder.isWounded()) {
                    holder.wound(); // a blocked younger holder may be closing a cycle: break it
                    wounds++;
                    released.signalAll(); // wake it so it notices right away
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return Outcome.TIMEOUT;
                }
                blocked.add(tx);
                try {
                    // short slices: re-check the holder's state (it may block later and need wounding)
                    released.awaitNanos(Math.min(remaining, POLL_NANOS));
                } finally {
                    blocked.remove(tx);
                }
            }
        } finally {
            mutex.unlock();
        }
    }

    /** How many transactions were wounded to break potential deadlocks. */
    public long wounds() {
        mutex.lock();
        try {
            return wounds;
        } finally {
            mutex.unlock();
        }
    }

    public void releaseAll(Owner tx) {
        mutex.lock();
        try {
            Set<ResourceKey> keys = held.remove(tx);
            if (keys != null) {
                for (ResourceKey k : keys) {
                    owners.remove(k, tx);
                }
                released.signalAll();
            }
        } finally {
            mutex.unlock();
        }
    }

    /** Transactions currently blocked waiting for a lock (observability and deterministic tests). */
    public int waitingCount() {
        mutex.lock();
        try {
            return blocked.size();
        } finally {
            mutex.unlock();
        }
    }

    public int lockedKeys() {
        mutex.lock();
        try {
            return owners.size();
        } finally {
            mutex.unlock();
        }
    }
}
