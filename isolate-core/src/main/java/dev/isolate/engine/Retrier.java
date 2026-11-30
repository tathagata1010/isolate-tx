package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;


/**
 * The single retry loop for calls to external systems (adapters, saga and effect handlers).
 *
 * <p>Classifies failures instead of retrying blindly:
 * <ul>
 *   <li>{@link FencedException}: we were replaced, retrying cannot help, rethrow at once;</li>
 *   <li>{@link InterruptedException}: restore the interrupt flag and stop;</li>
 *   <li>{@link Error}: never swallowed;</li>
 *   <li>anything else: transient, retry with exponential backoff.</li>
 * </ul>
 */
final class Retrier {

    /** An operation that may fail. */
    @FunctionalInterface
    interface Action {
        void run() throws Exception;
    }

    /** All attempts failed; the cause is the last failure. */
    static final class RetriesExhaustedException extends IsolateException {
        private static final long serialVersionUID = 1L;

        RetriesExhaustedException(String what, int attempts, Throwable last) {
            super(what + " failed after " + attempts + " attempt(s): " + last.getMessage(), last);
        }
    }

    private Retrier() {
    }

    static void run(String what, RetryPolicy policy, Action action) {
        Exception last = null;
        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            try {
                action.run();
                return;
            } catch (FencedException e) {
                throw e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IsolateException(what + " interrupted", e);
            } catch (Exception e) {
                last = e;
            }
            if (attempt < policy.maxAttempts()) {
                pause(what, policy.backoffNanos(attempt));
            }
        }
        throw new RetriesExhaustedException(what, policy.maxAttempts(), last);
    }

    /** Thread.sleep rather than parkNanos: a stale unpark permit must not cut the backoff short. */
    private static void pause(String what, long nanos) {
        try {
            Thread.sleep(nanos / 1_000_000, (int) (nanos % 1_000_000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IsolateException(what + " interrupted while backing off", e);
        }
    }
}
