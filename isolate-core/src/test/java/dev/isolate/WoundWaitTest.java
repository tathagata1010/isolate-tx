package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.resource.InMemoryResourceAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static dev.isolate.Fixtures.key;
import static dev.isolate.Fixtures.waitUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ordering is driven by observable lock-manager state ({@code lockWaiters}), never by fixed sleeps. */
class WoundWaitTest {
    private InMemoryResourceAdapter store;
    private Isolate isolate;

    @BeforeEach
    void setUp() {
        store = new InMemoryResourceAdapter(Fixtures.NS);
        isolate = Isolate.builder().adapter(store).build();
    }

    @AfterEach
    void tearDown() {
        isolate.close();
    }

    private TxOptions pessimistic(String agent) {
        return TxOptions.snapshot(agent).withPolicy(ConcurrencyPolicy.PESSIMISTIC)
                .withLockTimeout(Duration.ofSeconds(5));
    }

    private static CompletableFuture<CommitResult> inBackground(java.util.function.Supplier<CommitResult> work) {
        return CompletableFuture.supplyAsync(work, r -> Thread.ofVirtual().start(r));
    }

    @Test
    void olderWaitsForABusyYoungerHolderInsteadOfWastingItsWork() throws Exception {
        AgentTransaction older = isolate.begin(pessimistic("older"));
        AgentTransaction younger = isolate.begin(pessimistic("younger"));
        younger.write(key("hot"), "younger"); // younger holds the lock and is busy "thinking"

        CompletableFuture<CommitResult> olderDone = inBackground(() -> {
            older.write(key("hot"), "older"); // waits: wounding a busy agent would burn its tokens
            return older.commit();
        });

        assertTrue(waitUntil(() -> isolate.lockWaiters() == 1), "older is waiting");
        assertFalse(younger.isWounded(), "busy holders are not wounded");
        younger.commit();

        olderDone.get(5, TimeUnit.SECONDS);
        assertEquals("older", store.latest("hot").orElseThrow(), "older committed after younger");
    }

    @Test
    void deadlockIsBrokenByWoundingTheBlockedYoungerTransaction() throws Exception {
        AgentTransaction older = isolate.begin(pessimistic("older"));
        AgentTransaction younger = isolate.begin(pessimistic("younger"));
        younger.write(key("k1"), "younger");
        older.write(key("k2"), "older");

        CompletableFuture<CommitResult> olderDone = inBackground(() -> {
            older.write(key("k1"), "older"); // older -> younger
            return older.commit();
        });
        assertTrue(waitUntil(() -> isolate.lockWaiters() == 1), "older is blocked on k1");

        // younger -> older closes the cycle; younger is now blocked, so older wounds it
        TxAbortedException e = assertThrows(TxAbortedException.class, () -> younger.write(key("k2"), "younger"));
        assertEquals(AbortReason.WOUNDED, e.reason());

        olderDone.get(5, TimeUnit.SECONDS);
        assertEquals("older", store.latest("k1").orElseThrow());
        assertEquals("older", store.latest("k2").orElseThrow());
    }

    @Test
    void youngerWaitsForOlderAndTimesOut() {
        AgentTransaction older = isolate.begin(pessimistic("older"));
        older.write(key("hot"), "older");
        AgentTransaction younger = isolate.begin(pessimistic("younger").withLockTimeout(Duration.ofMillis(50)));
        TxAbortedException e = assertThrows(TxAbortedException.class, () -> younger.write(key("hot"), "younger"));
        assertEquals(AbortReason.LOCK_TIMEOUT, e.reason());
        assertFalse(older.isWounded(), "a younger transaction never wounds an older one");
        older.commit();
    }

    @Test
    void retriesKeepTheirAgeSoTheyCannotStarve() {
        List<Long> ages = new ArrayList<>();
        isolate.run(pessimistic("retrier").withMaxAttempts(3), tx -> {
            ages.add(tx.age());
            if (ages.size() < 3) {
                throw new TxAbortedException(AbortReason.WOUNDED, tx.txId(), "simulated", 0);
            }
            return null;
        });
        assertEquals(3, ages.size());
        assertEquals(1, ages.stream().distinct().count());
    }
}
