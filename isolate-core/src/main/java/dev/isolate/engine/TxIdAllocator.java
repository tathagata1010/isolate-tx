package dev.isolate.engine;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Issues transaction ids {@code epoch << 32 | counter}: unique across failovers without reading the
 * log, and readable in hex ({@code 3_0000002a} = epoch 3, 42nd transaction).
 *
 * <p>Uniqueness matters: idempotency keys, recovery grouping and snapshot bookkeeping all rely on it.
 * So instead of silently wrapping after 2^32 transactions, the allocator refuses to continue and the
 * coordinator must be rebuilt (which acquires a new epoch).
 */
final class TxIdAllocator {
    static final long MAX_PER_EPOCH = 0xFFFF_FFFFL;
    static final long MAX_EPOCH = 0x7FFF_FFFFL; // keeps ids positive

    private final long epoch;
    private final AtomicLong counter;

    TxIdAllocator(long epoch) {
        this(epoch, 0);
    }

    /** @param start counter value before the first id (tests use it to probe the limit) */
    TxIdAllocator(long epoch, long start) {
        if (epoch < 1 || epoch > MAX_EPOCH) {
            throw new IllegalArgumentException("epoch out of range: " + epoch);
        }
        this.epoch = epoch;
        this.counter = new AtomicLong(start);
    }

    long next() {
        long n = counter.incrementAndGet();
        if (n > MAX_PER_EPOCH) {
            counter.decrementAndGet();
            throw new IllegalStateException("transaction id space of epoch " + epoch
                    + " is exhausted; rebuild the coordinator to acquire a new epoch");
        }
        return (epoch << 32) | n;
    }
}
