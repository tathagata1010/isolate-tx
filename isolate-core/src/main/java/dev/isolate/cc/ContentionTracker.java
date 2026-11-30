package dev.isolate.cc;

import dev.isolate.resource.ResourceKey;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-key contention estimate for the ADAPTIVE policy (ADR-005).
 *
 * <pre>
 * conflict on key: ewma = (1 - a) * ewma + a
 * success on key:  ewma = (1 - a) * ewma
 * lock key  iff    ewma * tokensAtStake >= threshold
 * </pre>
 * Reads as: lock when the tokens expected to be lost to an abort on this key exceed what waiting costs.
 * Only keys that have conflicted are tracked, and they are dropped once they cool down, so memory is
 * bounded by the set of recently hot keys.
 */
public final class ContentionTracker {
    private static final double COLD = 1e-3;

    private final double alpha;
    private final double thresholdTokens;
    private final Map<ResourceKey, Double> ewma = new ConcurrentHashMap<>();

    public ContentionTracker(double alpha, double thresholdTokens) {
        if (!(alpha > 0 && alpha <= 1)) {
            throw new IllegalArgumentException("alpha must be in (0, 1]");
        }
        if (thresholdTokens < 0) {
            throw new IllegalArgumentException("thresholdTokens must be >= 0");
        }
        this.alpha = alpha;
        this.thresholdTokens = thresholdTokens;
    }

    public void recordConflict(ResourceKey key) {
        ewma.merge(key, alpha, (old, a) -> (1 - alpha) * old + alpha);
    }

    public void recordSuccess(Collection<ResourceKey> keys) {
        for (ResourceKey key : keys) {
            ewma.computeIfPresent(key, (k, old) -> cool(old));
        }
    }

    /** Ages every entry one step and forgets cold keys. Called by vacuum. */
    public void decayAll() {
        ewma.replaceAll((k, v) -> (1 - alpha) * v);
        ewma.values().removeIf(v -> v < COLD);
    }

    public double contention(ResourceKey key) {
        return ewma.getOrDefault(key, 0.0);
    }

    public boolean shouldLock(ResourceKey key, long tokensAtStake) {
        return contention(key) * tokensAtStake >= thresholdTokens;
    }

    public int trackedKeys() {
        return ewma.size();
    }

    private Double cool(double old) {
        double next = (1 - alpha) * old;
        return next < COLD ? null : next; // null removes the entry
    }
}
