package dev.isolate;

import dev.isolate.clock.CommitWatermark;
import dev.isolate.clock.HybridLogicalClock;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HybridLogicalClockTest {

    @Test
    void staysMonotonicWhenWallClockJumpsBackwards() {
        AtomicLong wall = new AtomicLong(10_000);
        HybridLogicalClock clock = new HybridLogicalClock(wall::get);
        long a = clock.now();
        wall.set(5_000); // NTP step backwards
        long b = clock.now();
        long c = clock.now();
        assertTrue(b > a && c > b);
        assertEquals(10_000, HybridLogicalClock.physicalMillis(c));
        assertEquals(2, HybridLogicalClock.logical(c));
    }

    @Test
    void observeMovesPastRemoteTimestamps() {
        HybridLogicalClock clock = new HybridLogicalClock(() -> 1_000);
        long remote = (5_000L << HybridLogicalClock.LOGICAL_BITS) + 7;
        clock.observe(remote);
        assertTrue(clock.now() > remote);
    }

    @Test
    void safeSnapshotStaysBelowInFlightCommits() {
        CommitWatermark watermark = new CommitWatermark(new HybridLogicalClock(() -> 1));
        long first = watermark.allocate();
        long second = watermark.allocate();
        assertEquals(first - 1, watermark.safeSnapshot());
        watermark.complete(first);
        assertEquals(second - 1, watermark.safeSnapshot());
        watermark.complete(second);
        assertTrue(watermark.safeSnapshot() > second);
    }
}
