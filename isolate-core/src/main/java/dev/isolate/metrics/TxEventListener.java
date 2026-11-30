package dev.isolate.metrics;

import dev.isolate.api.AbortReason;

/**
 * Receives transaction lifecycle events (Observer pattern). The engine publishes events; metrics,
 * tracing or audit plug in without the engine knowing about them.
 *
 * <p>Called synchronously on hot paths: implementations must be fast, thread-safe and must not throw.
 * Every method has a no-op default so listeners implement only what they need.
 */
public interface TxEventListener {

    default void onBegin(long txId) {
    }

    default void onCommit(long txId, long tokens, long latencyNanos, boolean readOnly) {
    }

    default void onAbort(long txId, AbortReason reason, long tokens) {
    }

    default void onRetry(String agentId, int attempt) {
    }

    default void onCompensation(long txId, String step, boolean ok) {
    }

    default void onEffectDelivered(long txId, String effect) {
    }

    /** Work that could not finish in-line and was handed to background reconciliation. */
    default void onDeferred(long txId, String what) {
    }

    default void onFenced(long epoch, long currentEpoch) {
    }

    /**
     * Fan-out to several listeners. Each call is isolated: a listener that throws is logged and skipped,
     * so observability code can never break a commit, an abort or background work.
     */
    static TxEventListener composite(TxEventListener... listeners) {
        return new TxEventListener() {
            @Override
            public void onBegin(long txId) {
                for (TxEventListener l : listeners) safely(l, () -> l.onBegin(txId));
            }

            @Override
            public void onCommit(long txId, long tokens, long latencyNanos, boolean readOnly) {
                for (TxEventListener l : listeners) safely(l, () -> l.onCommit(txId, tokens, latencyNanos, readOnly));
            }

            @Override
            public void onAbort(long txId, AbortReason reason, long tokens) {
                for (TxEventListener l : listeners) safely(l, () -> l.onAbort(txId, reason, tokens));
            }

            @Override
            public void onRetry(String agentId, int attempt) {
                for (TxEventListener l : listeners) safely(l, () -> l.onRetry(agentId, attempt));
            }

            @Override
            public void onCompensation(long txId, String step, boolean ok) {
                for (TxEventListener l : listeners) safely(l, () -> l.onCompensation(txId, step, ok));
            }

            @Override
            public void onEffectDelivered(long txId, String effect) {
                for (TxEventListener l : listeners) safely(l, () -> l.onEffectDelivered(txId, effect));
            }

            @Override
            public void onDeferred(long txId, String what) {
                for (TxEventListener l : listeners) safely(l, () -> l.onDeferred(txId, what));
            }

            @Override
            public void onFenced(long epoch, long currentEpoch) {
                for (TxEventListener l : listeners) safely(l, () -> l.onFenced(epoch, currentEpoch));
            }
        };
    }

    private static void safely(TxEventListener l, Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            System.getLogger(TxEventListener.class.getName()).log(System.Logger.Level.WARNING,
                    "listener " + l.getClass().getName() + " threw; ignored", e);
        }
    }
}
