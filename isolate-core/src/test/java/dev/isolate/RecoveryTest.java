package dev.isolate;

import dev.isolate.api.CommitResult;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.RetryPolicy;
import dev.isolate.lease.InMemoryLeaseManager;
import dev.isolate.lease.LeaseManager;
import dev.isolate.log.FileTxLog;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.TxLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A crash is simulated by closing a coordinator (its background threads stop, as they would in a dead
 * process) and building a new one on the same log, lease manager and adapters.
 */
class RecoveryTest {
    private final InMemoryLeaseManager leases = new InMemoryLeaseManager();
    private final Fixtures.FlakyAdapter store = new Fixtures.FlakyAdapter();
    private final Fixtures.Recorder calls = new Fixtures.Recorder();

    private Isolate coordinator(TxLog log) {
        return coordinator(log, leases);
    }

    private Isolate coordinator(TxLog log, LeaseManager leaseManager) {
        return Isolate.builder()
                .log(log)
                .leases(leaseManager)
                .adapter(store)
                .saga("draft", Fixtures.reserving(calls))
                .effect("email", (k, p) -> {
                    if (calls.failing) {
                        throw new IllegalStateException("smtp down");
                    }
                    calls.add("email " + k);
                })
                .backgroundRetry(new RetryPolicy(Integer.MAX_VALUE, Duration.ofMillis(1), Duration.ofMillis(5)))
                .build();
    }

    @Test
    void anUnreachableResourceDoesNotFailTheCommitAndCatchesUpInTheBackground() throws Exception {
        Isolate isolate = coordinator(new InMemoryTxLog());
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("agent"));
        tx.write(key("invoice"), "approved");
        store.down = true;
        CommitResult result = tx.commit(); // durable: never reported as a failure
        assertTrue(result.applyPending());
        assertEquals(1, isolate.inFlightCommits(), "snapshots stay below the unapplied commit");

        store.down = false;
        Fixtures.awaitIdle(isolate);
        assertEquals("approved", store.latest("invoice").orElseThrow());
        assertEquals(0, isolate.inFlightCommits());
        AgentTransaction reader = isolate.begin(TxOptions.snapshot("reader"));
        assertEquals("approved", reader.read(key("invoice")).orElseThrow());
        reader.commit();
        isolate.close();
    }

    @Test
    void committedButUnappliedWritesAreReappliedByTheNextCoordinator() {
        InMemoryTxLog log = new InMemoryTxLog();
        Isolate first = coordinator(log);
        AgentTransaction tx = first.begin(TxOptions.snapshot("agent"));
        tx.write(key("invoice"), "approved");
        store.down = true;
        assertTrue(tx.commit().applyPending());
        first.close(); // the process dies before the resource comes back

        store.down = false;
        Isolate second = coordinator(log);
        assertEquals(1, second.lastRecovery().reappliedTransactions());
        assertEquals("approved", store.latest("invoice").orElseThrow());
        assertEquals(2, second.epoch());
        second.close();
    }

    @Test
    void recoveryWithTheResourceStillDownFinishesInTheBackground() throws Exception {
        InMemoryTxLog log = new InMemoryTxLog();
        Isolate first = coordinator(log);
        AgentTransaction tx = first.begin(TxOptions.snapshot("agent"));
        tx.write(key("k"), "v");
        store.down = true;
        tx.commit();
        first.close();

        Isolate second = coordinator(log); // startup must not fail just because a resource is down
        assertEquals(1, second.lastRecovery().stillPending());
        store.down = false;
        Fixtures.awaitIdle(second);
        assertEquals("v", store.latest("k").orElseThrow());
        second.close();
    }

    @Test
    void inDoubtSagaStepsAreCompensated() {
        InMemoryTxLog log = new InMemoryTxLog();
        Isolate first = coordinator(log);
        AgentTransaction tx = first.begin(TxOptions.snapshot("agent"));
        tx.eager("draft", "D-1");
        first.close(); // crash: no commit, no abort

        Isolate second = coordinator(log);
        assertEquals(1, second.lastRecovery().compensatedTransactions());
        assertEquals(List.of("reserve D-1", "release D-1 (null)"), calls.calls);
        second.close();

        Isolate third = coordinator(log);
        assertEquals(0, third.lastRecovery().compensatedTransactions(), "the Aborted record makes it final");
        third.close();
    }

    @Test
    void committedTransactionsWithSagaStepsAreNotCompensated() {
        InMemoryTxLog log = new InMemoryTxLog();
        Isolate first = coordinator(log);
        AgentTransaction tx = first.begin(TxOptions.snapshot("agent"));
        tx.eager("draft", "D-2");
        tx.commit(); // steps only, no writes: still a real commit
        first.close();

        Isolate second = coordinator(log);
        assertEquals(0, second.lastRecovery().compensatedTransactions());
        assertEquals(List.of("reserve D-2"), calls.calls);
        second.close();
    }

    @Test
    void undeliveredEffectsAreRedeliveredWithTheSameKey() {
        InMemoryTxLog log = new InMemoryTxLog();
        Isolate first = coordinator(log);
        calls.failing = true;
        AgentTransaction tx = first.begin(TxOptions.snapshot("agent"));
        tx.write(key("ticket"), "closed");
        tx.afterCommit("email", "closed");
        assertEquals(1, tx.commit().pendingEffects());
        first.close(); // dies before the email could be sent

        calls.failing = false;
        Isolate second = coordinator(log);
        assertEquals(1, second.lastRecovery().redeliveredEffects());
        assertEquals(List.of("email " + Long.toHexString(tx.txId()) + ":0"), calls.calls);
        second.close();

        Isolate third = coordinator(log);
        assertEquals(0, third.lastRecovery().redeliveredEffects(), "delivered exactly once per key");
        third.close();
    }

    @Test
    void fileLogSurvivesARestartAndEpochsNeverRepeat(@TempDir Path dir) {
        Path file = dir.resolve("isolate.log");
        long firstTxId;
        try (FileTxLog log = new FileTxLog(file, true)) {
            Isolate first = coordinator(log, new InMemoryLeaseManager()); // lease state dies with the process
            first.run(TxOptions.snapshot("agent"), t -> {
                t.write(key("a"), "1");
                return null;
            });
            AgentTransaction tx = first.begin(TxOptions.snapshot("agent"));
            firstTxId = tx.txId();
            tx.write(key("b"), "2");
            store.down = true;
            assertTrue(tx.commit().applyPending());
            first.close();
        }
        store.down = false;
        try (FileTxLog reopened = new FileTxLog(file, true)) {
            Isolate second = coordinator(reopened, new InMemoryLeaseManager()); // fresh lease manager
            assertEquals(2, second.epoch(), "the epoch comes from the log, not from the lost lease state");
            assertEquals(1, second.lastRecovery().reappliedTransactions());
            assertEquals("2", store.latest("b").orElseThrow());
            AgentTransaction next = second.begin(TxOptions.snapshot("agent"));
            assertFalse(next.txId() == firstTxId, "transaction ids never repeat across restarts");
            assertTrue(next.snapshotTs() > 0);
            assertEquals("2", next.read(key("b")).orElseThrow(), "timestamps continue above recovered commits");
            next.write(key("b"), "3");
            next.commit();
            assertEquals("3", store.latest("b").orElseThrow());
            second.close();
        }
    }
}
