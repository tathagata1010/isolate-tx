package dev.isolate.cc;

import dev.isolate.api.IsolationLevel;
import dev.isolate.resource.ResourceKey;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * What a committing transaction must prove, and which keys it must lock to prove it (Strategy).
 *
 * <p>Every touched key carries a <b>bound</b>: the newest commit timestamp the transaction already took
 * into account for that key (its snapshot, or the version it read under a lock). A conflict is any
 * committed version newer than the bound. This is backward optimistic validation (Kung and Robinson,
 * 1981) adapted to snapshot isolation.
 *
 * <ul>
 *   <li>{@link #NONE} ({@code READ_COMMITTED}): last writer wins. Write keys are still locked so that,
 *       per key, timestamp order, log order and index order agree.</li>
 *   <li>{@link #WRITES} ({@code SNAPSHOT}): first committer wins on written keys, so lost updates are
 *       impossible.</li>
 *   <li>{@link #READS_AND_WRITES} ({@code SERIALIZABLE}): every read must also still be current at
 *       commit, so the transaction behaves as if it ran instantly at its commit timestamp and commit
 *       order is a valid serial order. Write skew is impossible.</li>
 * </ul>
 * Validation must run while holding the commit stripes of {@link #keysToLock}.
 */
public enum ValidationPolicy {
    NONE {
        @Override
        public Collection<ResourceKey> keysToLock(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds) {
            return writeBounds.keySet();
        }

        @Override
        public Optional<Conflict> validate(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds,
                                           KeyVersionIndex index) {
            return Optional.empty();
        }
    },
    WRITES {
        @Override
        public Collection<ResourceKey> keysToLock(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds) {
            return writeBounds.keySet(); // unvalidated reads need no stripes
        }

        @Override
        public Optional<Conflict> validate(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds,
                                           KeyVersionIndex index) {
            return firstNewer(writeBounds, null, index, Conflict.Type.WRITE_WRITE);
        }
    },
    READS_AND_WRITES {
        @Override
        public Collection<ResourceKey> keysToLock(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds) {
            TreeSet<ResourceKey> keys = new TreeSet<>(readBounds.keySet());
            keys.addAll(writeBounds.keySet());
            return keys;
        }

        @Override
        public Optional<Conflict> validate(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds,
                                           KeyVersionIndex index) {
            Optional<Conflict> ww = firstNewer(writeBounds, null, index, Conflict.Type.WRITE_WRITE);
            return ww.isPresent() ? ww : firstNewer(readBounds, writeBounds, index, Conflict.Type.READ_WRITE);
        }
    };

    /**
     * Picks the policy for a transaction.
     *
     * @param tookCurrentReads true if any read bypassed the snapshot (a current read under a lock). Such
     *                         a transaction has no single snapshot to fall back on, so its reads are
     *                         validated even under {@code SNAPSHOT}; otherwise it could observe a state
     *                         that never existed (half of a concurrent commit).
     */
    public static ValidationPolicy of(IsolationLevel level, boolean tookCurrentReads) {
        return switch (level) {
            case READ_COMMITTED -> NONE;
            case SNAPSHOT -> tookCurrentReads ? READS_AND_WRITES : WRITES;
            case SERIALIZABLE -> READS_AND_WRITES;
        };
    }

    /** Keys whose commit stripes must be held while validating and deciding. */
    public abstract Collection<ResourceKey> keysToLock(Map<ResourceKey, Long> readBounds,
                                                       Map<ResourceKey, Long> writeBounds);

    /** First conflict found, if any. */
    public abstract Optional<Conflict> validate(Map<ResourceKey, Long> readBounds, Map<ResourceKey, Long> writeBounds,
                                                KeyVersionIndex index);

    private static Optional<Conflict> firstNewer(Map<ResourceKey, Long> bounds, Map<ResourceKey, Long> skip,
                                                 KeyVersionIndex index, Conflict.Type type) {
        for (Map.Entry<ResourceKey, Long> e : bounds.entrySet()) {
            if (skip != null && skip.containsKey(e.getKey())) {
                continue; // already checked as a write
            }
            long latest = index.latest(e.getKey());
            if (latest > e.getValue()) {
                return Optional.of(new Conflict(e.getKey(), type, latest));
            }
        }
        return Optional.empty();
    }
}
