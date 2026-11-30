package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.IsolateException;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.lease.Lease;
import dev.isolate.lease.LeaseManager;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.LogRecord;
import dev.isolate.resource.InMemoryResourceAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunnerAndBuilderTest {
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

    @Test
    void aSwallowedAbortIsSurfacedAndRetriedNotReportedAsSuccess() {
        isolate.run(TxOptions.snapshot("setup"), tx -> {
            tx.write(key("c"), "0");
            return null;
        });
        AtomicInteger attempts = new AtomicInteger();
        isolate.run(TxOptions.snapshot("sloppy"), tx -> {
            int n = attempts.incrementAndGet();
            tx.read(key("c"));
            if (n == 1) { // a concurrent winner makes the first attempt conflict
                isolate.run(TxOptions.snapshot("winner"), w -> {
                    w.write(key("c"), "winner");
                    return null;
                });
                tx.write(key("c"), "sloppy");
                try {
                    tx.commit();
                } catch (TxAbortedException ignored) {
                    // the body swallows the conflict and returns normally
                }
                return null;
            }
            tx.write(key("c"), "sloppy");
            return null;
        });
        assertEquals(2, attempts.get(), "the swallowed conflict was retried");
        assertEquals("sloppy", store.latest("c").orElseThrow());
    }

    @Test
    void aDeliberateAbortInsideTheBodyIsRespected() {
        String result = isolate.run(TxOptions.snapshot("chooser"), tx -> {
            tx.write(key("d"), "never");
            tx.abort();
            return "gave up";
        });
        assertEquals("gave up", result);
        assertTrue(store.latest("d").isEmpty());
    }

    @Test
    void bodyExceptionsAbortAndReleaseEverything() {
        IOException cause = new IOException("tool failed");
        IsolateException e = assertThrows(IsolateException.class, () -> isolate.run(TxOptions.snapshot("x"), tx -> {
            tx.write(key("e"), "v");
            throw cause;
        }));
        assertEquals(cause, e.getCause());
        assertEquals(0, isolate.activeTransactions());
        assertTrue(store.latest("e").isEmpty());
    }

    @Test
    void errorsAlsoReleaseTheTransaction() {
        assertThrows(AssertionError.class, () -> isolate.run(TxOptions.snapshot("x"), tx -> {
            tx.read(key("f"));
            throw new AssertionError("boom");
        }));
        assertEquals(0, isolate.activeTransactions());
    }

    @Test
    void retriesStopAtMaxAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        TxAbortedException e = assertThrows(TxAbortedException.class,
                () -> isolate.run(TxOptions.snapshot("x").withMaxAttempts(3), tx -> {
                    attempts.incrementAndGet();
                    throw new TxAbortedException(AbortReason.LOCK_TIMEOUT, tx.txId(), "simulated", 0);
                }));
        assertEquals(AbortReason.LOCK_TIMEOUT, e.reason());
        assertEquals(3, attempts.get());
        assertEquals(2, isolate.metrics().retries());
    }

    @Test
    void nonRetryableAbortsAreNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        assertThrows(TxAbortedException.class, () -> isolate.run(TxOptions.snapshot("x"), tx -> {
            attempts.incrementAndGet();
            throw new TxAbortedException(AbortReason.STEP_FAILED, tx.txId(), "simulated", 0);
        }));
        assertEquals(1, attempts.get());
    }

    @Test
    void builderRejectsBadConfiguration() {
        assertThrows(IllegalStateException.class, () -> Isolate.builder().build(), "no adapter");
        assertThrows(IllegalArgumentException.class, () -> Isolate.builder()
                .adapter(new InMemoryResourceAdapter("a")).adapter(new InMemoryResourceAdapter("a")));
        assertThrows(IllegalArgumentException.class, () -> Isolate.builder().nodeId(" "));
        assertThrows(IllegalArgumentException.class, () -> Isolate.builder()
                .adapter(new InMemoryResourceAdapter("a")).contentionAlpha(0).build());
        IsolateBuilder once = Isolate.builder().adapter(new InMemoryResourceAdapter("a"));
        once.build().close();
        assertThrows(IllegalStateException.class, once::build, "a builder builds once");
    }

    @Test
    void builderRefusesALeaseManagerThatWouldReuseAnEpoch() {
        InMemoryTxLog log = new InMemoryTxLog();
        log.append(new LogRecord.EpochStarted(7, "old"));
        LeaseManager broken = new LeaseManager() {
            @Override
            public Lease acquire(String nodeId, long minEpoch) {
                return new Lease(nodeId, 3); // ignores the floor
            }

            @Override
            public long currentEpoch() {
                return 3;
            }
        };
        assertThrows(IllegalStateException.class, () -> Isolate.builder().log(log).leases(broken)
                .adapter(new InMemoryResourceAdapter("a")).build());
    }

    @Test
    void txOptionsValidateTheirInput() {
        assertThrows(IllegalArgumentException.class, () -> TxOptions.snapshot(" "));
        assertThrows(IllegalArgumentException.class, () -> TxOptions.snapshot("a").withMaxAttempts(0));
        assertThrows(IllegalArgumentException.class,
                () -> TxOptions.snapshot("a").withLockTimeout(java.time.Duration.ZERO));
    }
}
