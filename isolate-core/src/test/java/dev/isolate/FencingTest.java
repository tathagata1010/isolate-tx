package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.FencedException;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.lease.InMemoryLeaseManager;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.LogRecord;
import dev.isolate.resource.InMemoryResourceAdapter;
import org.junit.jupiter.api.Test;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FencingTest {
    private final InMemoryLeaseManager leases = new InMemoryLeaseManager();
    private final InMemoryTxLog log = new InMemoryTxLog();
    private final InMemoryResourceAdapter store = new InMemoryResourceAdapter(Fixtures.NS);
    private final Fixtures.Recorder steps = new Fixtures.Recorder();

    private Isolate coordinator(String node) {
        return Isolate.builder().nodeId(node).log(log).leases(leases).adapter(store)
                .saga("reserve", Fixtures.reserving(steps)).build();
    }

    @Test
    void zombieCoordinatorCannotCommitAfterTakeover() {
        Isolate a = coordinator("node-a");
        AgentTransaction zombieTx = a.begin(TxOptions.snapshot("agent"));
        zombieTx.write(key("config"), "from-zombie");

        Isolate b = coordinator("node-b"); // node-a paused; its lease expired; node-b took over

        TxAbortedException e = assertThrows(TxAbortedException.class, zombieTx::commit);
        assertEquals(AbortReason.FENCED, e.reason());
        assertTrue(a.isFenced());
        assertTrue(store.latest("config").isEmpty(), "zombie write never reached the resource");
        FencedException begin = assertThrows(FencedException.class, () -> a.begin(TxOptions.snapshot("agent")));
        assertEquals(2, begin.currentEpoch(), "reports the real current epoch");

        b.run(TxOptions.snapshot("agent"), tx -> {
            tx.write(key("config"), "from-leader");
            return null;
        });
        assertEquals("from-leader", store.latest("config").orElseThrow());
        a.close();
        b.close();
    }

    @Test
    void zombieCannotRunSagaStepsOrCommitReadOnlyWork() {
        Isolate a = coordinator("node-a");
        AgentTransaction stepTx = a.begin(TxOptions.snapshot("agent"));
        AgentTransaction readTx = a.begin(TxOptions.snapshot("agent"));
        readTx.read(key("anything"));

        Isolate b = coordinator("node-b");

        TxAbortedException step = assertThrows(TxAbortedException.class, () -> stepTx.eager("reserve", "room"));
        assertEquals(AbortReason.FENCED, step.reason());
        assertTrue(steps.calls.isEmpty(), "the step never ran");
        TxAbortedException read = assertThrows(TxAbortedException.class, readTx::commit);
        assertEquals(AbortReason.FENCED, read.reason(), "a zombie's snapshot is not reported as valid");
        a.close();
        b.close();
    }

    @Test
    void adaptersRejectStaleEpochs() {
        store.apply("k", "new", 100, 1, 2);
        FencedException e = assertThrows(FencedException.class, () -> store.apply("k", "old", 101, 2, 1));
        assertEquals(1, e.staleEpoch());
        assertEquals(2, e.currentEpoch());
    }

    @Test
    void logRejectsStaleEpochs() {
        coordinator("node-a").close();
        coordinator("node-b").close();
        assertThrows(FencedException.class, () -> log.append(new LogRecord.Applied(42, 1)));
    }
}
