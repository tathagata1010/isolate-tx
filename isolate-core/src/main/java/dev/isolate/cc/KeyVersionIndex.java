package dev.isolate.cc;

import dev.isolate.resource.ResourceKey;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code key -> commit timestamp of its latest committed version}, maintained by the coordinator
 * inside the commit critical section.
 *
 * <p>Validation reads this index rather than the adapters because adapters learn about a write only
 * after the commit locks are released (see HLD section 4). Rebuilt from the log during recovery.
 */
public final class KeyVersionIndex {
    private final Map<ResourceKey, Long> latest = new ConcurrentHashMap<>();

    public long latest(ResourceKey key) {
        return latest.getOrDefault(key, 0L);
    }

    public void advance(ResourceKey key, long commitTs) {
        latest.merge(key, commitTs, Math::max);
    }

    /**
     * Forget entries no active transaction can conflict with. Validation asks "is latest > snapshot?";
     * if latest <= horizon <= every active snapshot, the answer is "no" with or without the entry.
     */
    public void prune(long horizonTs) {
        latest.values().removeIf(ts -> ts <= horizonTs);
    }

    public int size() {
        return latest.size();
    }
}
