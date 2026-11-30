package dev.isolate.metrics;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Lock-free latency histogram with log-linear buckets (the idea behind HdrHistogram, in 40 lines).
 *
 * <p>Each power of two is split into {@value #SUB_BUCKETS} linear sub-buckets, so any recorded value is
 * reported within about 12.5%. Recording is one atomic increment, with no lock and no allocation, so it is
 * safe on the commit path. A percentile query walks ~500 counters instead of sorting samples.
 */
public final class LatencyHistogram {
    private static final int SUB_BITS = 3;
    private static final int SUB_BUCKETS = 1 << SUB_BITS;
    private static final int MAX_EXPONENT = 62;

    private final AtomicLongArray counts = new AtomicLongArray((MAX_EXPONENT + 1) * SUB_BUCKETS);

    public void record(long nanos) {
        counts.incrementAndGet(indexOf(Math.max(1, nanos)));
    }

    public long count() {
        long total = 0;
        for (int i = 0; i < counts.length(); i++) {
            total += counts.get(i);
        }
        return total;
    }

    /** @param p percentile in [0, 100]; returns 0 when empty */
    public double percentileMillis(double p) {
        long total = count();
        if (total == 0) {
            return 0;
        }
        long rank = Math.max(1, (long) Math.ceil(p / 100.0 * total));
        long seen = 0;
        for (int i = 0; i < counts.length(); i++) {
            seen += counts.get(i);
            if (seen >= rank) {
                return upperBound(i) / 1_000_000.0;
            }
        }
        return upperBound(counts.length() - 1) / 1_000_000.0;
    }

    /** Bucket = (exponent, top SUB_BITS bits below the leading one). */
    static int indexOf(long value) {
        int exponent = 63 - Long.numberOfLeadingZeros(value);
        if (exponent < SUB_BITS) {
            return (int) value; // small values get exact buckets
        }
        int sub = (int) ((value >>> (exponent - SUB_BITS)) & (SUB_BUCKETS - 1));
        return exponent * SUB_BUCKETS + sub;
    }

    /** Largest value that maps to bucket {@code index}. */
    static long upperBound(int index) {
        int exponent = index / SUB_BUCKETS;
        int sub = index % SUB_BUCKETS;
        if (exponent < SUB_BITS) {
            return index;
        }
        long base = 1L << exponent;
        long width = 1L << (exponent - SUB_BITS);
        return base + (sub + 1) * width - 1;
    }
}
