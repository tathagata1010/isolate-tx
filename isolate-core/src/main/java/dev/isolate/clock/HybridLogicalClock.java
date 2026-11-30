package dev.isolate.clock;

import java.util.function.LongSupplier;

/**
 * Hybrid logical clock (Kulkarni et al., 2014). A timestamp is a {@code long}: the upper 48 bits are
 * wall-clock milliseconds, the lower 16 bits a logical counter.
 *
 * <p>Guarantees: {@link #now()} is strictly increasing even if the wall clock jumps backwards, and it
 * never falls behind any timestamp passed to {@link #observe(long)}. See ADR-004.
 */
public final class HybridLogicalClock {
    public static final int LOGICAL_BITS = 16;

    private final LongSupplier wallClockMillis;
    private long last;

    public HybridLogicalClock() {
        this(System::currentTimeMillis);
    }

    public HybridLogicalClock(LongSupplier wallClockMillis) {
        this.wallClockMillis = wallClockMillis;
    }

    /** A new timestamp, greater than every timestamp issued or observed before. */
    public synchronized long now() {
        last = Math.max(last + 1, wallClockMillis.getAsLong() << LOGICAL_BITS);
        return last;
    }

    /** Merge a timestamp seen elsewhere (another node, or the log during recovery). */
    public synchronized long observe(long remote) {
        last = Math.max(Math.max(last, remote) + 1, wallClockMillis.getAsLong() << LOGICAL_BITS);
        return last;
    }

    public static long physicalMillis(long ts) {
        return ts >>> LOGICAL_BITS;
    }

    public static int logical(long ts) {
        return (int) (ts & ((1L << LOGICAL_BITS) - 1));
    }

    public static String format(long ts) {
        return physicalMillis(ts) + "." + logical(ts);
    }
}
