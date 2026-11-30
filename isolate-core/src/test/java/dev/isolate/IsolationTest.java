package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.resource.InMemoryResourceAdapter;
import dev.isolate.resource.ResourceKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IsolationTest {
    private InMemoryResourceAdapter store;
    private InMemoryTxLog log;
    private Isolate isolate;

    @BeforeEach
    void setUp() {
        store = new InMemoryResourceAdapter(Fixtures.NS);
        log = new InMemoryTxLog();
        isolate = Isolate.builder().log(log).adapter(store).build();
    }

    @AfterEach
    void tearDown() {
        isolate.close();
    }

    private void put(String id, String value) {
        isolate.run(TxOptions.snapshot("setup"), tx -> {
            if (value == null) {
                tx.delete(key(id));
            } else {
                tx.write(key(id), value);
            }
            return null;
        });
    }

    @Test
    void snapshotReadsIgnoreLaterCommits() {
        put("x", "1");
        AgentTransaction reader = isolate.begin(TxOptions.snapshot("reader"));
        put("x", "2");
        assertEquals("1", reader.read(key("x")).orElseThrow());
        reader.commit();
        assertEquals("2", store.latest("x").orElseThrow());
    }

    @Test
    void readsYourOwnWritesAndBuffersUntilCommit() {
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("a"));
        tx.write(key("y"), "mine");
        assertEquals("mine", tx.read(key("y")).orElseThrow());
        assertTrue(store.latest("y").isEmpty(), "nothing leaves the process before commit");
        tx.delete(key("y"));
        assertTrue(tx.read(key("y")).isEmpty());
        tx.abort();
        assertTrue(store.latest("y").isEmpty());
        assertEquals(0, isolate.activeTransactions());
    }

    @Test
    void committedDeletesAreInvisibleToLaterSnapshotsButNotEarlierOnes() {
        put("d", "alive");
        AgentTransaction before = isolate.begin(TxOptions.snapshot("before"));
        put("d", null);
        assertEquals("alive", before.read(key("d")).orElseThrow(), "older snapshot still sees it");
        before.commit();
        AgentTransaction after = isolate.begin(TxOptions.snapshot("after"));
        assertTrue(after.read(key("d")).isEmpty());
        after.commit();
    }

    @Test
    void readsAreRepeatableWithinATransaction() {
        put("r", "1");
        AgentTransaction tx = isolate.begin(TxOptions.readCommitted("reader"));
        assertEquals("1", tx.read(key("r")).orElseThrow());
        put("r", "2");
        assertEquals("1", tx.read(key("r")).orElseThrow(), "second read returns what the agent already saw");
        tx.commit();
        AgentTransaction fresh = isolate.begin(TxOptions.readCommitted("reader"));
        assertEquals("2", fresh.read(key("r")).orElseThrow(), "READ_COMMITTED sees the latest commit");
        fresh.commit();
    }

    @Test
    void lostUpdateIsPreventedUnderSnapshot() {
        put("count", "7");
        AgentTransaction a = isolate.begin(TxOptions.snapshot("agent-a"));
        AgentTransaction b = isolate.begin(TxOptions.snapshot("agent-b"));
        int va = Integer.parseInt(a.read(key("count")).orElseThrow());
        int vb = Integer.parseInt(b.read(key("count")).orElseThrow());
        a.write(key("count"), String.valueOf(va + 1));
        b.write(key("count"), String.valueOf(vb + 1));
        a.commit();
        TxAbortedException e = assertThrows(TxAbortedException.class, b::commit);
        assertEquals(AbortReason.WRITE_WRITE_CONFLICT, e.reason());
        assertTrue(e.retryable());
        assertEquals("8", store.latest("count").orElseThrow());
    }

    @Test
    void lostUpdateHappensUnderReadCommitted() {
        put("count", "7");
        AgentTransaction a = isolate.begin(TxOptions.readCommitted("agent-a"));
        AgentTransaction b = isolate.begin(TxOptions.readCommitted("agent-b"));
        int va = Integer.parseInt(a.read(key("count")).orElseThrow());
        int vb = Integer.parseInt(b.read(key("count")).orElseThrow());
        a.write(key("count"), String.valueOf(va + 1));
        b.write(key("count"), String.valueOf(vb + 1));
        a.commit();
        b.commit();
        assertEquals("8", store.latest("count").orElseThrow(), "the baseline loses one increment");
    }

    @Test
    void writeSkewIsAllowedUnderSnapshotButNotSerializable() {
        assertEquals(0, onCallAfterBothLeave(TxOptions.snapshot("x")), "SNAPSHOT: nobody left on call");
        assertEquals(1, onCallAfterBothLeave(TxOptions.serializable("x")), "SERIALIZABLE: invariant holds");
    }

    private int onCallAfterBothLeave(TxOptions options) {
        String round = options.isolation().name();
        ResourceKey alice = key(round + "/alice");
        ResourceKey bob = key(round + "/bob");
        put(alice.id(), "on");
        put(bob.id(), "on");
        AgentTransaction a = isolate.begin(options);
        AgentTransaction b = isolate.begin(options);
        if (a.read(alice).orElseThrow().equals("on") && a.read(bob).orElseThrow().equals("on")) {
            a.write(alice, "off");
        }
        if (b.read(alice).orElseThrow().equals("on") && b.read(bob).orElseThrow().equals("on")) {
            b.write(bob, "off");
        }
        a.commit();
        try {
            b.commit();
        } catch (TxAbortedException e) {
            assertEquals(AbortReason.READ_WRITE_CONFLICT, e.reason());
        }
        int onCall = 0;
        for (ResourceKey k : List.of(alice, bob)) {
            if (store.latest(k.id()).orElseThrow().equals("on")) {
                onCall++;
            }
        }
        return onCall;
    }

    @Test
    void readOnlyTransactionsCommitWithoutLogIo() {
        put("z", "1");
        int before = log.size();
        AgentTransaction tx = isolate.begin(TxOptions.serializable("reporter"));
        tx.read(key("z"));
        CommitResult result = tx.commit();
        assertTrue(result.readOnly());
        assertTrue(result.isComplete());
        assertEquals(before, log.size());
    }

    @Test
    void readOnlyTransactionWithCurrentReadsIsStillValidated() {
        // a locked (current) read is not covered by a snapshot, so it must still hold at commit
        put("x", "1");
        AgentTransaction locked = isolate.begin(TxOptions.snapshot("locker").withPolicy(ConcurrencyPolicy.PESSIMISTIC));
        assertEquals("1", locked.read(key("x")).orElseThrow());
        put("x", "2"); // an optimistic writer takes no lock, so it can still slip in
        TxAbortedException e = assertThrows(TxAbortedException.class, locked::commit);
        assertEquals(AbortReason.READ_WRITE_CONFLICT, e.reason());
    }

    @Test
    void currentReadOfADeletedKeyDoesNotCauseAFalseConflict() {
        put("gone", "1");
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("recreator").withPolicy(ConcurrencyPolicy.PESSIMISTIC));
        put("gone", null); // deleted after tx's snapshot, before it locks the key
        assertTrue(tx.read(key("gone")).isEmpty(), "current read sees the deletion");
        tx.write(key("gone"), "recreated");
        tx.commit(); // bound = the tombstone's timestamp, so no WRITE_WRITE conflict
        assertEquals("recreated", store.latest("gone").orElseThrow());
    }

    @Test
    void concurrentIncrementsAreNeverLost() throws Exception {
        incrementConcurrently(32, 40, i -> ConcurrencyPolicy.OPTIMISTIC);
        assertEquals("1280", store.latest("counter").orElseThrow());
        var m = isolate.metrics();
        assertEquals(m.aborted(), m.retries(), "every abort was retried");
        assertEquals(0, isolate.inFlightCommits());
        assertEquals(0, isolate.activeTransactions());
    }

    @Test
    void pessimisticAgentsNeverAbort() throws Exception {
        incrementConcurrently(16, 20, i -> ConcurrencyPolicy.PESSIMISTIC);
        assertEquals("320", store.latest("counter").orElseThrow());
        assertEquals(0, isolate.metrics().aborted(), "waiting for the lock replaces aborting");
    }

    @Test
    void mixedPoliciesOnTheSameKeyStayCorrect() throws Exception {
        // an optimistic agent takes no locks, so it can still race a lock holder; validation catches it
        incrementConcurrently(16, 20, i -> i % 4 == 0 ? ConcurrencyPolicy.OPTIMISTIC : ConcurrencyPolicy.PESSIMISTIC);
        assertEquals("320", store.latest("counter").orElseThrow());
    }

    @Test
    void adaptivePolicyLocksAKeyOnceItIsHot() {
        put("hot", "0");
        for (int i = 0; i < 5; i++) { // make "hot" contended: five write-write conflicts
            AgentTransaction loser = isolate.begin(TxOptions.snapshot("loser"));
            loser.read(key("hot"));
            loser.write(key("hot"), "loser");
            put("hot", "winner-" + i);
            assertThrows(TxAbortedException.class, loser::commit);
        }
        AgentTransaction adaptive = isolate.begin(TxOptions.snapshot("adaptive")
                .withPolicy(ConcurrencyPolicy.ADAPTIVE).withExpectedTokens(5_000));
        adaptive.read(key("hot")); // hot and expensive: takes the lock
        AgentTransaction other = isolate.begin(TxOptions.snapshot("other")
                .withPolicy(ConcurrencyPolicy.PESSIMISTIC).withLockTimeout(Duration.ofMillis(30)));
        TxAbortedException e = assertThrows(TxAbortedException.class, () -> other.write(key("hot"), "x"));
        assertEquals(AbortReason.LOCK_TIMEOUT, e.reason());
        adaptive.commit();
    }

    @Test
    void vacuumDropsVersionsNoSnapshotCanSee() {
        for (int i = 0; i < 5; i++) {
            put("v", String.valueOf(i));
        }
        assertEquals(5, store.versionCount("v"));
        AgentTransaction pinned = isolate.begin(TxOptions.snapshot("long-running"));
        put("v", "5");
        isolate.vacuum();
        assertEquals(2, store.versionCount("v"), "keeps the version the open snapshot needs + the newest");
        assertEquals("4", pinned.read(key("v")).orElseThrow());
        pinned.commit();
        isolate.vacuum();
        assertEquals(1, store.versionCount("v"));
    }

    @Test
    void vacuumUnderConcurrentWorkNeverBreaksASnapshot() throws Exception {
        put("vv", "0");
        List<Future<?>> futures = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            futures.add(pool.submit(() -> {
                for (int i = 0; i < 200; i++) {
                    isolate.vacuum();
                }
                return null;
            }));
            for (int r = 0; r < 4; r++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < 100; i++) {
                        isolate.run(TxOptions.snapshot("rw").withMaxAttempts(1_000), tx -> {
                            String first = tx.read(key("vv")).orElseThrow();
                            tx.write(key("vv"), String.valueOf(Integer.parseInt(first) + 1));
                            return null;
                        });
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertEquals("400", store.latest("vv").orElseThrow());
    }

    private void incrementConcurrently(int agents, int perAgent, IntFunction<ConcurrencyPolicy> policyFor)
            throws Exception {
        put("counter", "0");
        List<Future<?>> futures = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < agents; i++) {
                TxOptions options = TxOptions.snapshot("agent-" + i).withPolicy(policyFor.apply(i))
                        .withMaxAttempts(1_000).withLockTimeout(Duration.ofSeconds(30));
                futures.add(pool.submit(() -> {
                    for (int n = 0; n < perAgent; n++) {
                        isolate.run(options, tx -> {
                            int v = Integer.parseInt(tx.read(key("counter")).orElseThrow());
                            tx.recordTokens(100);
                            Thread.onSpinWait();
                            tx.write(key("counter"), String.valueOf(v + 1));
                            return null;
                        });
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
    }
}
