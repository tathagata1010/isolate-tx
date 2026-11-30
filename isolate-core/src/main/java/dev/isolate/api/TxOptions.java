package dev.isolate.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable per-transaction settings. Start from a preset ({@link #snapshot}, {@link #serializable},
 * {@link #readCommitted}) and refine it with the {@code with*} methods.
 *
 * @param agentId        who runs the transaction (audit trail and metrics)
 * @param isolation      isolation level; default {@link IsolationLevel#SNAPSHOT}
 * @param policy         concurrency policy; default {@link ConcurrencyPolicy#OPTIMISTIC}
 * @param maxAttempts    attempts used by {@code Isolate.run}, including the first
 * @param expectedTokens caller's estimate of tokens per attempt; feeds the ADAPTIVE policy
 * @param lockTimeout    longest wait for one lock under PESSIMISTIC / ADAPTIVE
 */
public record TxOptions(String agentId, IsolationLevel isolation, ConcurrencyPolicy policy, int maxAttempts,
                        long expectedTokens, Duration lockTimeout) {

    private static final int DEFAULT_ATTEMPTS = 8;
    private static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofSeconds(5);

    public TxOptions {
        Objects.requireNonNull(agentId, "agentId");
        Objects.requireNonNull(isolation, "isolation");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(lockTimeout, "lockTimeout");
        if (agentId.isBlank()) {
            throw new IllegalArgumentException("agentId must not be blank");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (expectedTokens < 0) {
            throw new IllegalArgumentException("expectedTokens must be >= 0");
        }
        if (lockTimeout.isNegative() || lockTimeout.isZero()) {
            throw new IllegalArgumentException("lockTimeout must be positive");
        }
    }

    public static TxOptions snapshot(String agentId) {
        return new TxOptions(agentId, IsolationLevel.SNAPSHOT, ConcurrencyPolicy.OPTIMISTIC, DEFAULT_ATTEMPTS, 0,
                DEFAULT_LOCK_TIMEOUT);
    }

    public static TxOptions serializable(String agentId) {
        return snapshot(agentId).withIsolation(IsolationLevel.SERIALIZABLE);
    }

    public static TxOptions readCommitted(String agentId) {
        return snapshot(agentId).withIsolation(IsolationLevel.READ_COMMITTED);
    }

    public TxOptions withIsolation(IsolationLevel level) {
        return new TxOptions(agentId, level, policy, maxAttempts, expectedTokens, lockTimeout);
    }

    public TxOptions withPolicy(ConcurrencyPolicy p) {
        return new TxOptions(agentId, isolation, p, maxAttempts, expectedTokens, lockTimeout);
    }

    public TxOptions withMaxAttempts(int attempts) {
        return new TxOptions(agentId, isolation, policy, attempts, expectedTokens, lockTimeout);
    }

    public TxOptions withExpectedTokens(long tokens) {
        return new TxOptions(agentId, isolation, policy, maxAttempts, tokens, lockTimeout);
    }

    public TxOptions withLockTimeout(Duration timeout) {
        return new TxOptions(agentId, isolation, policy, maxAttempts, expectedTokens, timeout);
    }
}
