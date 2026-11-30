package dev.isolate.cc;

import dev.isolate.api.IsolationLevel;
import dev.isolate.resource.ResourceKey;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrencyControlTest {
    private static final ResourceKey A = ResourceKey.of("t", "a");
    private static final ResourceKey B = ResourceKey.of("t", "b");

    @Test
    void validationPolicyFollowsTheIsolationLevel() {
        assertEquals(ValidationPolicy.NONE, ValidationPolicy.of(IsolationLevel.READ_COMMITTED, true));
        assertEquals(ValidationPolicy.WRITES, ValidationPolicy.of(IsolationLevel.SNAPSHOT, false));
        assertEquals(ValidationPolicy.READS_AND_WRITES, ValidationPolicy.of(IsolationLevel.SNAPSHOT, true),
                "current reads have no snapshot behind them, so they are validated");
        assertEquals(ValidationPolicy.READS_AND_WRITES, ValidationPolicy.of(IsolationLevel.SERIALIZABLE, false));
    }

    @Test
    void onlyValidatedKeysAreStriped() {
        Map<ResourceKey, Long> reads = Map.of(A, 10L);
        Map<ResourceKey, Long> writes = Map.of(B, 10L);
        assertEquals(1, ValidationPolicy.WRITES.keysToLock(reads, writes).size(), "unvalidated reads skip stripes");
        assertEquals(2, ValidationPolicy.READS_AND_WRITES.keysToLock(reads, writes).size());
    }

    @Test
    void validationDetectsNewerVersionsAgainstEachBound() {
        KeyVersionIndex index = new KeyVersionIndex();
        index.advance(A, 20);
        assertTrue(ValidationPolicy.WRITES.validate(Map.of(), Map.of(A, 10L), index).isPresent());
        assertFalse(ValidationPolicy.WRITES.validate(Map.of(), Map.of(A, 20L), index).isPresent(),
                "a bound at the latest version (a current read) is not a conflict");
        Conflict c = ValidationPolicy.READS_AND_WRITES.validate(Map.of(A, 10L), Map.of(), index).orElseThrow();
        assertEquals(Conflict.Type.READ_WRITE, c.type());
        assertFalse(ValidationPolicy.WRITES.validate(Map.of(A, 10L), Map.of(), index).isPresent(),
                "SNAPSHOT does not validate plain snapshot reads");
    }

    @Test
    void indexPruningKeepsEntriesThatCanStillConflict() {
        KeyVersionIndex index = new KeyVersionIndex();
        index.advance(A, 5);
        index.advance(B, 50);
        index.prune(10);
        assertEquals(0, index.latest(A));
        assertEquals(50, index.latest(B));
    }

    @Test
    void stripesRoundToAPowerOfTwoAndDeduplicate() {
        StripedCommitLocks locks = new StripedCommitLocks(100);
        assertEquals(128, locks.stripeCount());
        assertEquals(1, new StripedCommitLocks(1).stripeCount());
        try (StripedCommitLocks.Held held = locks.lockAll(List.of(A, A, B))) {
            assertTrue(locks.stripeOf(A) < 128);
        } // reentrant locks would throw on unlock if a stripe had been locked twice and released once
        assertThrows(IllegalArgumentException.class, () -> new StripedCommitLocks(0));
    }

    @Test
    void contentionCoolsDownAndIsForgotten() {
        ContentionTracker tracker = new ContentionTracker(0.5, 100);
        tracker.recordConflict(A);
        tracker.recordConflict(A);
        assertTrue(tracker.shouldLock(A, 1_000));
        assertFalse(tracker.shouldLock(A, 10), "hot but cheap: just retry");
        for (int i = 0; i < 20; i++) {
            tracker.decayAll();
        }
        assertEquals(0, tracker.trackedKeys(), "cold keys are dropped, so memory stays bounded");
    }

    @Test
    void lockingStrategiesMatchTheirPolicy() {
        ContentionTracker tracker = new ContentionTracker(0.2, 300);
        assertFalse(new LockingStrategy.Optimistic().shouldLock(A, Long.MAX_VALUE));
        assertTrue(new LockingStrategy.Pessimistic().shouldLock(A, 0));
        assertFalse(new LockingStrategy.Adaptive(tracker).shouldLock(A, 1_000_000), "cold key");
    }
}
