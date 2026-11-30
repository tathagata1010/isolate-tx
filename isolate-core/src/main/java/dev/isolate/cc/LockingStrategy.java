package dev.isolate.cc;

import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.resource.ResourceKey;

/**
 * Decides whether a transaction should take an exclusive lock before touching a key (Strategy).
 * See ADR-005: aborts cost tokens, so locking is an economic decision. Commit-time validation always
 * runs, so a wrong decision costs performance, never correctness.
 */
public sealed interface LockingStrategy {

    /**
     * @param key           the key about to be read or written
     * @param tokensAtStake tokens this attempt would lose if it aborted on this key
     */
    boolean shouldLock(ResourceKey key, long tokensAtStake);

    /** Never lock; rely on validation at commit. Best when contention is low. */
    record Optimistic() implements LockingStrategy {
        @Override
        public boolean shouldLock(ResourceKey key, long tokensAtStake) {
            return false;
        }
    }

    /** Always lock on first access. Waiting replaces aborting; best when contention is high. */
    record Pessimistic() implements LockingStrategy {
        @Override
        public boolean shouldLock(ResourceKey key, long tokensAtStake) {
            return true;
        }
    }

    /** Lock only keys that are hot and where an abort would be expensive. */
    record Adaptive(ContentionTracker contention) implements LockingStrategy {
        @Override
        public boolean shouldLock(ResourceKey key, long tokensAtStake) {
            return contention.shouldLock(key, tokensAtStake);
        }
    }

    static LockingStrategy forPolicy(ConcurrencyPolicy policy, ContentionTracker contention) {
        return switch (policy) {
            case OPTIMISTIC -> new Optimistic();
            case PESSIMISTIC -> new Pessimistic();
            case ADAPTIVE -> new Adaptive(contention);
        };
    }
}
