package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.log.LogRecord;
import dev.isolate.metrics.TxEventListener;
import dev.isolate.saga.SagaHandler;
import dev.isolate.saga.StepContext;
import dev.isolate.saga.StepRecord;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs saga steps and undoes them (FR-9, FR-10).
 *
 * <ul>
 *   <li><b>Intent before effect:</b> a step is logged before it runs, so a crash between "do it" and
 *       "write it down" can never leave an effect nobody knows to undo.</li>
 *   <li><b>Reverse compensation:</b> on abort, steps are undone last-first. A failing compensation does
 *       not stop the others; it is retried in the background, and the {@code Aborted} record (which tells
 *       recovery "nothing left to undo") is written only once every step is compensated.</li>
 *   <li><b>Fencing token:</b> handlers receive the epoch in {@link StepContext} to forward downstream.</li>
 * </ul>
 */
final class SagaCoordinator {

    /** A step's handler failed; the step was recorded so it gets compensated with the others. */
    static final class StepFailedException extends IsolateException {
        private static final long serialVersionUID = 1L;

        StepFailedException(String step, Throwable cause) {
            super("saga step '" + step + "' failed: " + cause.getMessage(), cause);
        }
    }

    private final Registry<SagaHandler> handlers;
    private final FencedLog log;
    private final EpochFence fence;
    private final Reconciler reconciler;
    private final TxEventListener listener;
    private final RetryPolicy retry;

    SagaCoordinator(Registry<SagaHandler> handlers, FencedLog log, EpochFence fence, Reconciler reconciler,
                    TxEventListener listener, RetryPolicy retry) {
        this.handlers = handlers;
        this.log = log;
        this.fence = fence;
        this.reconciler = reconciler;
        this.listener = listener;
        this.retry = retry;
    }

    /**
     * Logs the step's intent, then runs it.
     *
     * @throws IllegalArgumentException if no handler is registered (nothing logged, transaction intact)
     * @throws dev.isolate.api.FencedException if this coordinator was replaced (step not run)
     * @throws StepFailedException if the handler failed (step recorded for compensation)
     */
    String execute(TxState tx, String step, String payload) {
        SagaHandler handler = handlers.require(step);
        fence.check(); // narrows the zombie window; the epoch in StepContext closes it downstream
        int seq = tx.steps.size();
        log.append(new LogRecord.StepIntent(tx.txId(), fence.epoch(), seq, step, payload));
        StepContext ctx = new StepContext(tx.txId(), seq, fence.epoch());
        try {
            String result = handler.execute(payload, ctx);
            tx.steps.add(new StepRecord(seq, step, payload, result));
            return result;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            tx.steps.add(new StepRecord(seq, step, payload, null)); // may have half-run: undo it too
            throw new StepFailedException(step, e);
        }
    }

    /**
     * Compensates {@code steps} in reverse and, once all are undone, logs {@code Aborted}.
     *
     * @return true if everything was compensated in-line; false if some work continues in the background
     */
    boolean compensateAndClose(long txId, List<StepRecord> steps, String reason) {
        if (steps.isEmpty()) {
            return true;
        }
        List<StepRecord> failed = compensate(txId, steps);
        if (failed.isEmpty()) {
            log.appendBestEffort(new LogRecord.Aborted(txId, fence.epoch(), reason));
            return true;
        }
        List<StepRecord> remaining = new ArrayList<>(failed); // only touched by the reconciler thread
        reconciler.submit("compensate tx " + Long.toHexString(txId), () -> {
            List<StepRecord> still = compensate(txId, remaining);
            remaining.retainAll(still);
            if (!remaining.isEmpty()) {
                throw new IsolateException(remaining.size() + " compensation(s) still failing");
            }
            log.appendBestEffort(new LogRecord.Aborted(txId, fence.epoch(), reason));
        });
        listener.onDeferred(txId, "compensation"); // after scheduling: a listener can't block it
        return false;
    }

    /** @return the steps whose compensation failed, in forward order (the next round again runs last-first) */
    private List<StepRecord> compensate(long txId, List<StepRecord> steps) {
        List<StepRecord> failed = new ArrayList<>();
        for (int i = steps.size() - 1; i >= 0; i--) {
            StepRecord s = steps.get(i);
            StepContext ctx = new StepContext(txId, s.seq(), fence.epoch());
            try {
                SagaHandler handler = handlers.require(s.step());
                Retrier.run("compensate " + s.step(), retry, () -> handler.compensate(s.payload(), s.result(), ctx));
                listener.onCompensation(txId, s.step(), true);
            } catch (FencedException e) {
                fence.fenced(e); // downstream saw a newer epoch: the new leader compensates from the log
                listener.onCompensation(txId, s.step(), false);
                failed.add(0, s);
            } catch (IsolateException | IllegalArgumentException e) {
                listener.onCompensation(txId, s.step(), false);
                failed.add(0, s);
            }
        }
        return failed;
    }
}
