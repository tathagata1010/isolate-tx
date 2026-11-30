package dev.isolate.engine;

import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.cc.ContentionTracker;
import dev.isolate.cc.LockManager;
import dev.isolate.cc.LockingStrategy;
import dev.isolate.resource.ResourceKey;

import java.util.EnumMap;
import java.util.Map;

/**
 * Applies a transaction's concurrency policy before it touches a key: asks the matching
 * {@link LockingStrategy} whether to lock, then takes the lock from the {@link LockManager}.
 */
final class AccessController {

    /** Result of trying to access a key. */
    enum Access { UNLOCKED, LOCKED, WOUNDED, TIMED_OUT, INTERRUPTED }

    private final LockManager locks = new LockManager();
    private final Map<ConcurrencyPolicy, LockingStrategy> strategies = new EnumMap<>(ConcurrencyPolicy.class);

    AccessController(ContentionTracker contention) {
        for (ConcurrencyPolicy p : ConcurrencyPolicy.values()) {
            strategies.put(p, LockingStrategy.forPolicy(p, contention));
        }
    }

    Access acquire(TxState tx, ResourceKey key) {
        long tokensAtStake = Math.max(tx.tokens(), tx.options().expectedTokens());
        if (!strategies.get(tx.options().policy()).shouldLock(key, tokensAtStake)) {
            return Access.UNLOCKED;
        }
        try {
            return switch (locks.acquire(tx, key, tx.options().lockTimeout())) {
                case ACQUIRED -> Access.LOCKED;
                case WOUNDED -> Access.WOUNDED;
                case TIMEOUT -> Access.TIMED_OUT;
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Access.INTERRUPTED;
        }
    }

    void releaseAll(TxState tx) {
        locks.releaseAll(tx);
    }

    int waitingCount() {
        return locks.waitingCount();
    }
}
