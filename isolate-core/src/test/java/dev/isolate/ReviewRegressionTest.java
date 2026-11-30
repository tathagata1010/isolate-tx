package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.RetryPolicy;
import dev.isolate.log.FileTxLog;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.LogRecord;
import dev.isolate.log.TxLog;
import dev.isolate.metrics.TxEventListener;
import dev.isolate.resource.InMemoryResourceAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One test per finding of the adversarial review of the refactor, so none can come back. */
class ReviewRegressionTest {

    @Test
    void anInterruptedAgentCannotBreakTheLogForEveryone(@TempDir Path dir) throws Exception {
        try (FileTxLog log = new FileTxLog(dir.resolve("log"), true);
             Isolate isolate = Isolate.builder().log(log).adapter(new InMemoryResourceAdapter(Fixtures.NS)).build()) {
            CompletableFuture<Boolean> interruptedCommit = new CompletableFuture<>();
            Thread agent = Thread.ofVirtual().start(() -> {
                Thread.currentThread().interrupt(); // e.g. a cancelled future
                isolate.run(TxOptions.snapshot("interrupted"), tx -> {
                    tx.write(key("a"), "1");
                    return null;
                });
                interruptedCommit.complete(Thread.currentThread().isInterrupted());
            });
            assertTrue(interruptedCommit.get(5, TimeUnit.SECONDS), "the agent's interrupt flag is preserved");
            agent.join();
            isolate.run(TxOptions.snapshot("next"), tx -> { // the log still works for everyone else
                tx.write(key("b"), "2");
                return null;
            });
            assertFalse(isolate.isFenced());
        }
    }

    @Test
    void vacuumMakesTheLogDurableBeforeDeletingVersions() {
        AtomicInteger syncs = new AtomicInteger();
        TxLog counting = new DelegatingLog(new InMemoryTxLog()) {
            @Override
            public void sync() {
                syncs.incrementAndGet();
            }
        };
        try (Isolate isolate = Isolate.builder().log(counting).adapter(new InMemoryResourceAdapter(Fixtures.NS)).build()) {
            isolate.vacuum();
            assertEquals(1, syncs.get());
        }
    }

    @Test
    void aResourceReportingANewerEpochHaltsTheCoordinator() {
        InMemoryResourceAdapter fencing = new InMemoryResourceAdapter(Fixtures.NS) {
            @Override
            public synchronized void apply(String id, String value, long commitTs, long txId, long epoch) {
                throw new FencedException("adapter", epoch, epoch + 1);
            }
        };
        try (Isolate isolate = Isolate.builder().adapter(fencing).build()) {
            AgentTransaction tx = isolate.begin(TxOptions.snapshot("agent"));
            tx.write(key("k"), "v");
            CommitResult result = tx.commit(); // durable; the new leader will apply it
            assertTrue(result.applyPending());
            assertTrue(isolate.isFenced());
            assertThrows(FencedException.class, () -> isolate.begin(TxOptions.snapshot("agent")));
        }
    }

    @Test
    void anApplyThatRunsOutOfBackgroundAttemptsHaltsInsteadOfFreezingSnapshots() throws Exception {
        Fixtures.FlakyAdapter down = new Fixtures.FlakyAdapter();
        down.down = true;
        try (Isolate isolate = Isolate.builder().adapter(down)
                .backgroundRetry(new RetryPolicy(2, Duration.ofMillis(1), Duration.ofMillis(1))).build()) {
            AgentTransaction tx = isolate.begin(TxOptions.snapshot("agent"));
            tx.write(key("k"), "v");
            assertTrue(tx.commit().applyPending());
            Fixtures.awaitIdle(isolate);
            assertThrows(IsolateException.class, () -> isolate.begin(TxOptions.snapshot("agent")),
                    "halted: a restart re-applies the write from the log");
        }
    }

    @Test
    void anInterruptedLockWaitIsNotMistakenForADeliberateAbort() throws Exception {
        try (Isolate isolate = Isolate.builder().adapter(new InMemoryResourceAdapter(Fixtures.NS)).build()) {
            AgentTransaction holder = isolate.begin(TxOptions.snapshot("holder").withPolicy(ConcurrencyPolicy.PESSIMISTIC));
            holder.write(key("k"), "h");
            CompletableFuture<Throwable> outcome = new CompletableFuture<>();
            Thread waiter = Thread.ofVirtual().start(() -> {
                try {
                    isolate.run(TxOptions.snapshot("waiter").withPolicy(ConcurrencyPolicy.PESSIMISTIC), tx -> {
                        try {
                            tx.write(key("k"), "w");
                        } catch (TxAbortedException swallowed) {
                            // a sloppy body swallows it
                        }
                        return null;
                    });
                    outcome.complete(null);
                } catch (Throwable t) {
                    outcome.complete(t);
                }
            });
            assertTrue(Fixtures.waitUntil(() -> isolate.lockWaiters() == 1));
            waiter.interrupt();
            Throwable t = outcome.get(5, TimeUnit.SECONDS);
            assertTrue(t instanceof TxAbortedException, "surfaced, not reported as success");
            assertEquals(AbortReason.INTERRUPTED, ((TxAbortedException) t).reason());
            holder.commit();
        }
    }

    @Test
    void aSlowEffectHandlerDoesNotHoldLocksAfterTheWriteIsVisible() throws Exception {
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Isolate isolate = Isolate.builder().adapter(new InMemoryResourceAdapter(Fixtures.NS))
                .effect("email", (k, p) -> {
                    handlerEntered.countDown();
                    release.await(); // a slow SMTP server
                }).build()) {
            TxOptions pessimistic = TxOptions.snapshot("a").withPolicy(ConcurrencyPolicy.PESSIMISTIC)
                    .withLockTimeout(Duration.ofMillis(200));
            CompletableFuture<CommitResult> sender = CompletableFuture.supplyAsync(() -> {
                AgentTransaction tx = isolate.begin(pessimistic);
                tx.write(key("ticket"), "closed");
                tx.afterCommit("email", "bye");
                return tx.commit();
            }, r -> Thread.ofVirtual().start(r));
            assertTrue(handlerEntered.await(5, TimeUnit.SECONDS));
            AgentTransaction other = isolate.begin(pessimistic);
            other.write(key("ticket"), "reopened"); // would time out if the sender still held the lock
            other.commit();
            release.countDown();
            assertTrue(sender.get(5, TimeUnit.SECONDS).isComplete());
        }
    }

    @Test
    void aThrowingListenerCannotBreakACommit() {
        TxEventListener broken = new TxEventListener() {
            @Override
            public void onCommit(long txId, long tokens, long latencyNanos, boolean readOnly) {
                throw new IllegalStateException("tracing backend down");
            }
        };
        try (Isolate isolate = Isolate.builder().adapter(new InMemoryResourceAdapter(Fixtures.NS))
                .listener(broken).build()) {
            AgentTransaction tx = isolate.begin(TxOptions.snapshot("agent"));
            tx.write(key("k"), "v");
            assertTrue(tx.commit().isComplete());
            assertEquals(1, isolate.metrics().committed(), "built-in metrics still counted it");
        }
    }

    /** Forwards everything; tests override what they want to observe. */
    private static class DelegatingLog implements TxLog {
        private final TxLog delegate;

        DelegatingLog(TxLog delegate) {
            this.delegate = delegate;
        }

        @Override
        public long write(LogRecord record) {
            return delegate.write(record);
        }

        @Override
        public void awaitDurable(long lsn) {
            delegate.awaitDurable(lsn);
        }

        @Override
        public List<LogRecord> readAll() {
            return delegate.readAll();
        }

        @Override
        public long highestEpoch() {
            return delegate.highestEpoch();
        }
    }
}
