package dev.isolate.metrics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LatencyHistogramTest {

    @Test
    void percentilesAreWithinTheBucketPrecision() {
        LatencyHistogram h = new LatencyHistogram();
        for (int i = 1; i <= 1_000; i++) {
            h.record(i * 1_000_000L); // 1 ms .. 1000 ms
        }
        assertEquals(1_000, h.count());
        assertWithin(500, h.percentileMillis(50), 0.13);
        assertWithin(990, h.percentileMillis(99), 0.13);
        assertTrue(h.percentileMillis(100) >= 1_000);
    }

    @Test
    void emptyAndTinyValuesAreHandled() {
        LatencyHistogram h = new LatencyHistogram();
        assertEquals(0, h.percentileMillis(99));
        h.record(0);
        h.record(3);
        assertEquals(2, h.count());
        assertTrue(h.percentileMillis(100) < 0.001);
    }

    @Test
    void bucketsAreMonotonicAndPrecise() {
        int previous = -1;
        for (long v = 1; v < 100_000; v += (v < 64 ? 1 : v / 7)) {
            int idx = LatencyHistogram.indexOf(v);
            assertTrue(idx >= previous, "bucket index never decreases as values grow: " + v);
            long bound = LatencyHistogram.upperBound(idx);
            assertTrue(bound >= v, "value fits under its bucket's bound: " + v);
            assertTrue(bound - v <= Math.max(0, v / 8), "within 12.5% of the value: " + v);
            previous = idx;
        }
        assertTrue(LatencyHistogram.upperBound(LatencyHistogram.indexOf(Long.MAX_VALUE)) >= Long.MAX_VALUE - 1);
    }

    private static void assertWithin(double expected, double actual, double relative) {
        assertTrue(Math.abs(actual - expected) <= expected * relative,
                "expected ~" + expected + " but was " + actual);
    }
}
