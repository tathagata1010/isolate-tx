package dev.isolate.engine;

import java.time.Duration;
import java.util.Objects;

/**
 * How often and how patiently to retry an operation on an external system.
 *
 * @param maxAttempts    attempts including the first; {@link Integer#MAX_VALUE} means "until it works"
 * @param initialBackoff wait after the first failure; doubles after each later one
 * @param maxBackoff     cap for the doubling
 */
public record RetryPolicy(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {

    /** Short, in-line retries on the commit path: the caller is waiting. */
    public static final RetryPolicy INLINE = new RetryPolicy(3, Duration.ofMillis(2), Duration.ofMillis(20));

    /** Patient background retries for work that must eventually finish. */
    public static final RetryPolicy BACKGROUND =
            new RetryPolicy(Integer.MAX_VALUE, Duration.ofMillis(10), Duration.ofSeconds(5));

    public RetryPolicy {
        Objects.requireNonNull(initialBackoff, "initialBackoff");
        Objects.requireNonNull(maxBackoff, "maxBackoff");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (initialBackoff.isNegative() || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("need 0 <= initialBackoff <= maxBackoff");
        }
    }

    /** Backoff before attempt {@code attempt + 1}, after {@code attempt} failures (1-based). */
    public long backoffNanos(int attempt) {
        long base = initialBackoff.toNanos();
        int shift = Math.min(attempt - 1, 30);
        long grown = base > (Long.MAX_VALUE >> shift) ? Long.MAX_VALUE : base << shift;
        return Math.min(grown, maxBackoff.toNanos());
    }
}
