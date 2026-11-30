package dev.isolate.cc;

import dev.isolate.resource.ResourceKey;

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Serializes "validate + take timestamp + write the commit record" for commits that touch the same
 * keys, while commits on disjoint keys proceed in parallel.
 *
 * <p>Keys hash onto a power-of-two number of stripes. A commit locks its stripes in <b>ascending index
 * order</b>, so two commits can never wait on each other in a cycle. Uses {@link ReentrantLock} rather
 * than {@code synchronized} so virtual threads do not pin their carrier thread (JDK 21).
 */
public final class StripedCommitLocks {
    private final ReentrantLock[] stripes;
    private final int mask;

    /** @param stripeCount rounded up to the next power of two */
    public StripedCommitLocks(int stripeCount) {
        if (stripeCount < 1) {
            throw new IllegalArgumentException("stripeCount must be >= 1");
        }
        int size = Integer.highestOneBit(Math.max(1, stripeCount - 1)) << 1;
        size = stripeCount == 1 ? 1 : size;
        stripes = new ReentrantLock[size];
        for (int i = 0; i < size; i++) {
            stripes[i] = new ReentrantLock();
        }
        mask = size - 1;
    }

    /** Locks every stripe the keys map to; release with try-with-resources. */
    public Held lockAll(Collection<ResourceKey> keys) {
        int[] idx = distinctSortedStripes(keys);
        int locked = 0;
        try {
            for (int i : idx) {
                stripes[i].lock();
                locked++;
            }
        } catch (Throwable t) { // never leak a partially acquired set
            unlock(idx, locked);
            throw t;
        }
        return () -> unlock(idx, idx.length);
    }

    public int stripeCount() {
        return stripes.length;
    }

    int stripeOf(ResourceKey key) {
        int h = key.hashCode() * 0x9E3779B9; // Fibonacci hashing spreads clustered hash codes
        return (h ^ (h >>> 16)) & mask;
    }

    /** Array-based instead of streams: this runs on every commit. */
    private int[] distinctSortedStripes(Collection<ResourceKey> keys) {
        int[] idx = new int[keys.size()];
        int n = 0;
        for (ResourceKey k : keys) {
            idx[n++] = stripeOf(k);
        }
        Arrays.sort(idx, 0, n);
        int distinct = 0;
        for (int i = 0; i < n; i++) {
            if (distinct == 0 || idx[distinct - 1] != idx[i]) {
                idx[distinct++] = idx[i];
            }
        }
        return Arrays.copyOf(idx, distinct);
    }

    private void unlock(int[] idx, int count) {
        for (int j = count - 1; j >= 0; j--) {
            stripes[idx[j]].unlock();
        }
    }

    /** Releases the stripes. */
    @FunctionalInterface
    public interface Held extends AutoCloseable {
        @Override
        void close();
    }
}
