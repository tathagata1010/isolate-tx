package dev.isolate.metrics;

import dev.isolate.api.AbortReason;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Built-in metrics (FR-20), fed by the engine as a {@link TxEventListener}. Thread-safe and
 * allocation-free on the hot path: counters are {@link LongAdder}s, latency is a lock-free histogram.
 */
public final class IsolateMetrics implements TxEventListener {
    private final LongAdder begun = new LongAdder();
    private final LongAdder committed = new LongAdder();
    private final LongAdder readOnlyCommits = new LongAdder();
    private final LongAdder retries = new LongAdder();
    private final LongAdder usefulTokens = new LongAdder();
    private final LongAdder wastedTokens = new LongAdder();
    private final LongAdder compensations = new LongAdder();
    private final LongAdder compensationFailures = new LongAdder();
    private final LongAdder effectsDelivered = new LongAdder();
    private final LongAdder deferred = new LongAdder();
    private final LongAdder fencings = new LongAdder();
    private final EnumMap<AbortReason, LongAdder> aborts = new EnumMap<>(AbortReason.class);
    private final LatencyHistogram commitLatency = new LatencyHistogram();

    public IsolateMetrics() {
        for (AbortReason r : AbortReason.values()) {
            aborts.put(r, new LongAdder());
        }
    }

    @Override
    public void onBegin(long txId) {
        begun.increment();
    }

    @Override
    public void onCommit(long txId, long tokens, long latencyNanos, boolean readOnly) {
        committed.increment();
        if (readOnly) {
            readOnlyCommits.increment();
        }
        usefulTokens.add(tokens);
        commitLatency.record(latencyNanos);
    }

    @Override
    public void onAbort(long txId, AbortReason reason, long tokens) {
        aborts.get(reason).increment();
        wastedTokens.add(tokens);
    }

    @Override
    public void onRetry(String agentId, int attempt) {
        retries.increment();
    }

    @Override
    public void onCompensation(long txId, String step, boolean ok) {
        (ok ? compensations : compensationFailures).increment();
    }

    @Override
    public void onEffectDelivered(long txId, String effect) {
        effectsDelivered.increment();
    }

    @Override
    public void onDeferred(long txId, String what) {
        deferred.increment();
    }

    @Override
    public void onFenced(long epoch, long currentEpoch) {
        fencings.increment();
    }

    public Snapshot snapshot() {
        Map<AbortReason, Long> abortCounts = new EnumMap<>(AbortReason.class);
        long totalAborts = 0;
        for (var e : aborts.entrySet()) {
            long v = e.getValue().sum();
            abortCounts.put(e.getKey(), v);
            totalAborts += v;
        }
        return new Snapshot(begun.sum(), committed.sum(), readOnlyCommits.sum(), totalAborts, Map.copyOf(abortCounts),
                retries.sum(), usefulTokens.sum(), wastedTokens.sum(), compensations.sum(),
                compensationFailures.sum(), effectsDelivered.sum(), deferred.sum(), fencings.sum(),
                commitLatency.percentileMillis(50), commitLatency.percentileMillis(99));
    }

    /**
     * Point-in-time copy of every metric.
     *
     * @param deferred work handed to background reconciliation (apply, effects, compensation)
     */
    public record Snapshot(long begun, long committed, long readOnlyCommits, long aborted,
                           Map<AbortReason, Long> abortsByReason, long retries, long usefulTokens,
                           long wastedTokens, long compensations, long compensationFailures,
                           long effectsDelivered, long deferred, long fencings,
                           double commitP50Millis, double commitP99Millis) {

        /** Share of all tokens that went into attempts that were thrown away. */
        public double wastedTokenRatio() {
            long total = usefulTokens + wastedTokens;
            return total == 0 ? 0 : (double) wastedTokens / total;
        }
    }
}
