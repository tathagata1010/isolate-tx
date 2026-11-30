package dev.isolate.engine;

import dev.isolate.api.FencedException;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Finishes work that could not complete in-line, in the background, until it succeeds.
 *
 * <p>Examples: applying a committed write to a resource that is briefly down, delivering an effect whose
 * handler is failing, compensating a saga step. Without this, such work waited for the next restart
 * while the commit stayed "in flight", freezing every new snapshot.
 *
 * <p>One daemon thread, exponential backoff per task. A task stops when it succeeds, when this
 * coordinator halts (fenced or failed: the next coordinator's recovery takes the work over from the
 * log), on close, or after {@code backgroundRetry.maxAttempts()}. A <b>critical</b> task (applying a
 * committed write) that runs out of attempts halts the coordinator instead of being dropped: a dropped
 * apply would hold every new snapshot back forever, while a restart finishes it from the log.
 */
final class Reconciler implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(Reconciler.class.getName());

    private final ScheduledExecutorService executor;
    private final EpochFence fence;
    private final RetryPolicy policy;
    private final AtomicInteger pending = new AtomicInteger();

    Reconciler(String nodeId, EpochFence fence, RetryPolicy policy) {
        this.fence = fence;
        this.policy = policy;
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "isolate-reconciler-" + nodeId);
            t.setDaemon(true);
            return t;
        });
    }

    /** Retries {@code task} with backoff until it succeeds; dropped (logged) if attempts run out. */
    void submit(String what, Retrier.Action task) {
        pending.incrementAndGet();
        schedule(what, task, false, 1, policy.initialBackoff().toNanos());
    }

    /** Like {@link #submit}, but running out of attempts halts the coordinator (see class comment). */
    void submitCritical(String what, Retrier.Action task) {
        pending.incrementAndGet();
        schedule(what, task, true, 1, policy.initialBackoff().toNanos());
    }

    /** Periodic maintenance, e.g. automatic vacuum. Failures are logged and the schedule continues. */
    void every(String what, Duration period, Runnable task) {
        executor.scheduleWithFixedDelay(() -> {
            try {
                if (!fence.isHalted()) {
                    task.run();
                }
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, what + " failed", e);
            }
        }, period.toNanos(), period.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Background tasks not finished yet. */
    int pending() {
        return pending.get();
    }

    /** Test and shutdown helper: waits until nothing is pending. */
    boolean awaitIdle(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (pending.get() > 0) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(2);
        }
        return true;
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void schedule(String what, Retrier.Action task, boolean critical, int attempt, long delayNanos) {
        try {
            executor.schedule(() -> runOnce(what, task, critical, attempt), delayNanos, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) { // closed: recovery after restart takes over
            pending.decrementAndGet();
        }
    }

    private void runOnce(String what, Retrier.Action task, boolean critical, int attempt) {
        try {
            fence.check(); // never act for a coordinator that was replaced
            task.run();
            pending.decrementAndGet();
            if (attempt > 1) {
                LOG.log(System.Logger.Level.INFO, "{0} succeeded after {1} attempts", what, attempt);
            }
        } catch (FencedException e) {
            fence.fenced(e); // a resource or handler saw a newer epoch: we were replaced
            pending.decrementAndGet(); // the new leader recovers this from the log
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.decrementAndGet(); // shutting down
        } catch (Exception e) {
            if (fence.isHalted()) {
                pending.decrementAndGet();
                return;
            }
            if (attempt == 1 || Integer.bitCount(attempt) == 1) { // log at 1, 2, 4, 8... to avoid noise
                LOG.log(System.Logger.Level.WARNING, "{0} still failing (attempt {1}): {2}", what, attempt,
                        e.getMessage());
            }
            if (attempt >= policy.maxAttempts()) {
                pending.decrementAndGet();
                if (critical) {
                    fence.failStop(what + " failed after " + attempt + " attempts; restart to finish it", e);
                } else {
                    LOG.log(System.Logger.Level.ERROR, what + " abandoned after " + attempt + " attempts", e);
                }
                return;
            }
            schedule(what, task, critical, attempt + 1, policy.backoffNanos(attempt));
        }
    }
}
