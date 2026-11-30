package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.clock.CommitWatermark;
import dev.isolate.clock.HybridLogicalClock;
import dev.isolate.log.LogRecord;
import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.WriteIntent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the small engine building blocks, without a running coordinator. */
class EngineComponentsTest {

    @Test
    void txIdsCarryTheEpochAndRefuseToWrap() {
        TxIdAllocator ids = new TxIdAllocator(3, TxIdAllocator.MAX_PER_EPOCH - 1);
        long last = ids.next();
        assertEquals(3, last >>> 32);
        assertEquals(TxIdAllocator.MAX_PER_EPOCH, last & 0xFFFF_FFFFL);
        assertThrows(IllegalStateException.class, ids::next, "never reuses an id within an epoch");
        assertThrows(IllegalArgumentException.class, () -> new TxIdAllocator(0));
    }

    @Test
    void retryPolicyBacksOffExponentiallyUpToTheCap() {
        RetryPolicy p = new RetryPolicy(10, Duration.ofMillis(1), Duration.ofMillis(5));
        assertEquals(Duration.ofMillis(1).toNanos(), p.backoffNanos(1));
        assertEquals(Duration.ofMillis(2).toNanos(), p.backoffNanos(2));
        assertEquals(Duration.ofMillis(4).toNanos(), p.backoffNanos(3));
        assertEquals(Duration.ofMillis(5).toNanos(), p.backoffNanos(4));
        assertEquals(Duration.ofMillis(5).toNanos(), p.backoffNanos(60));
        assertThrows(IllegalArgumentException.class, () -> new RetryPolicy(0, Duration.ZERO, Duration.ZERO));
    }

    @Test
    void retrierRetriesTransientFailuresButNeverFencing() {
        RetryPolicy fast = new RetryPolicy(3, Duration.ZERO, Duration.ZERO);
        AtomicInteger calls = new AtomicInteger();
        Retrier.run("flaky", fast, () -> {
            if (calls.incrementAndGet() < 3) {
                throw new IllegalStateException("transient");
            }
        });
        assertEquals(3, calls.get());

        calls.set(0);
        assertThrows(FencedException.class, () -> Retrier.run("fenced", fast, () -> {
            calls.incrementAndGet();
            throw new FencedException("x", 1, 2);
        }));
        assertEquals(1, calls.get(), "fencing is final");

        IsolateException e = assertThrows(IsolateException.class,
                () -> Retrier.run("down", fast, () -> { throw new IllegalStateException("still down"); }));
        assertTrue(e.getMessage().contains("3 attempt"));
    }

    @Test
    void logReplayGroupsRecordsIntoHistories() {
        ResourceKey k = ResourceKey.of("t", "k");
        List<LogRecord> records = List.of(
                new LogRecord.EpochStarted(1, "n"),
                new LogRecord.StepIntent(10, 1, 0, "s", "p"),                    // in doubt
                new LogRecord.StepIntent(11, 1, 0, "s", "p"),
                new LogRecord.Aborted(11, 1, "USER_ABORT"),                      // finished aborting
                new LogRecord.Committed(12, 1, 100, "a", List.of(new WriteIntent(k, "v")), List.of()),
                new LogRecord.EffectDelivered(12, 1, 0));                        // committed, not applied
        Map<Long, LogReplay.TxHistory> h = LogReplay.group(records);
        assertTrue(h.get(10L).inDoubt());
        assertFalse(h.get(11L).inDoubt());
        assertFalse(h.get(12L).applied);
        assertEquals(1, h.get(12L).delivered.size());
        assertFalse(h.containsKey(0L), "epoch markers are not transactions");
    }

    @Test
    void snapshotRegistryHorizonFollowsTheOldestRunningSnapshot() {
        CommitWatermark watermark = new CommitWatermark(new HybridLogicalClock());
        SnapshotRegistry registry = new SnapshotRegistry(watermark);
        long a = registry.register();
        long b = registry.register();
        assertTrue(b > a);
        assertEquals(a, registry.horizon());
        registry.release(a);
        assertEquals(b, registry.horizon());
        registry.release(b);
        assertTrue(registry.horizon() > b, "no running transaction: the horizon is the safe watermark");
        assertEquals(0, registry.activeCount());
    }

    @Test
    void transactionStatusOnlyAllowsLegalTransitions() {
        assertTrue(TxStatus.ACTIVE.canMoveTo(TxStatus.COMMITTING));
        assertTrue(TxStatus.COMMITTING.canMoveTo(TxStatus.IN_DOUBT));
        assertFalse(TxStatus.COMMITTED.canMoveTo(TxStatus.ABORTED), "a commit can never be undone");
        assertFalse(TxStatus.ACTIVE.canMoveTo(TxStatus.COMMITTED), "commits go through COMMITTING");
    }

    @Test
    void engineSettingsRejectNonsense() {
        assertThrows(IllegalArgumentException.class, () -> new EngineSettings(0, 0.2, 300,
                RetryPolicy.INLINE, RetryPolicy.BACKGROUND, null));
        assertThrows(IllegalArgumentException.class, () -> new EngineSettings(16, 0.2, Double.NaN,
                RetryPolicy.INLINE, RetryPolicy.BACKGROUND, null));
        assertThrows(IllegalArgumentException.class, () -> new EngineSettings(16, 0.2, 300,
                RetryPolicy.INLINE, RetryPolicy.BACKGROUND, Duration.ZERO));
    }
}
