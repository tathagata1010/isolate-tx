package dev.isolate.engine;

import java.time.Duration;
import java.util.Objects;

/**
 * Tuning knobs, validated once. Built by {@code IsolateBuilder}.
 *
 * @param commitStripes           commit lock stripes (rounded up to a power of two)
 * @param contentionAlpha         smoothing factor of the per-key contention estimate, in (0, 1]
 * @param adaptiveThresholdTokens ADAPTIVE locks a key when contention x tokens at stake reaches this
 * @param inlineRetry             retries on the caller's thread (apply, deliver, compensate)
 * @param backgroundRetry         retries in the background reconciler
 * @param autoVacuumEvery         period of automatic vacuum, or {@code null} to vacuum only on demand
 */
public record EngineSettings(int commitStripes, double contentionAlpha, double adaptiveThresholdTokens,
                             RetryPolicy inlineRetry, RetryPolicy backgroundRetry, Duration autoVacuumEvery) {

    public EngineSettings {
        Objects.requireNonNull(inlineRetry, "inlineRetry");
        Objects.requireNonNull(backgroundRetry, "backgroundRetry");
        if (commitStripes < 1 || commitStripes > (1 << 20)) {
            throw new IllegalArgumentException("commitStripes must be in [1, 2^20]");
        }
        if (!(contentionAlpha > 0 && contentionAlpha <= 1)) {
            throw new IllegalArgumentException("contentionAlpha must be in (0, 1]");
        }
        if (!(adaptiveThresholdTokens >= 0)) {
            throw new IllegalArgumentException("adaptiveThresholdTokens must be >= 0");
        }
        if (autoVacuumEvery != null && (autoVacuumEvery.isNegative() || autoVacuumEvery.isZero())) {
            throw new IllegalArgumentException("autoVacuumEvery must be positive");
        }
    }

    public static EngineSettings defaults() {
        return new EngineSettings(256, 0.2, 300, RetryPolicy.INLINE, RetryPolicy.BACKGROUND, null);
    }
}
