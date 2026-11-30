package dev.isolate.resource;

import dev.isolate.api.FencedException;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Multi-version in-memory store. Stands in for an external system in tests and the benchmark, and is
 * the reference implementation of the {@link ResourceAdapter} contract.
 *
 * <p>Reads are lock-free ({@code floorEntry} on a skip list). Writes are serialized per adapter so that
 * the epoch check and the write are one atomic step, the way a real store uses a conditional update.
 */
public class InMemoryResourceAdapter implements ResourceAdapter {
    private final String namespace;
    private final Map<String, ConcurrentSkipListMap<Long, Versioned>> data = new ConcurrentHashMap<>();
    private final LongAdder appliedWrites = new LongAdder();
    private long highestEpoch;

    public InMemoryResourceAdapter(String namespace) {
        this.namespace = ResourceKey.of(namespace, "_").namespace(); // reuse namespace validation
    }

    @Override
    public String namespace() {
        return namespace;
    }

    @Override
    public Optional<Versioned> readAt(String id, long snapshotTs) {
        ConcurrentSkipListMap<Long, Versioned> versions = data.get(id);
        if (versions == null) {
            return Optional.empty();
        }
        Map.Entry<Long, Versioned> e = versions.floorEntry(snapshotTs);
        return e == null ? Optional.empty() : Optional.of(e.getValue()); // tombstones included
    }

    @Override
    public synchronized void apply(String id, String value, long commitTs, long txId, long epoch) {
        if (epoch < highestEpoch) {
            throw new FencedException("adapter " + namespace, epoch, highestEpoch);
        }
        highestEpoch = epoch;
        ConcurrentSkipListMap<Long, Versioned> versions = data.computeIfAbsent(id, k -> new ConcurrentSkipListMap<>());
        Versioned existing = versions.putIfAbsent(commitTs, new Versioned(value, commitTs, txId));
        if (existing == null) {
            appliedWrites.increment();
        } else if (existing.writerTxId() != txId) {
            throw new IllegalStateException("two transactions wrote " + namespace + "/" + id + " at one timestamp");
        }
        // else: the same transaction replayed after a crash, nothing to do (idempotent)
    }

    @Override
    public void vacuum(long horizonTs) {
        for (ConcurrentSkipListMap<Long, Versioned> versions : data.values()) {
            Long keep = versions.floorKey(horizonTs); // the version a snapshot at the horizon reads
            if (keep != null) {
                versions.headMap(keep, false).clear();
            }
        }
    }

    /** Latest committed value regardless of snapshot (tests and benchmark only). */
    public Optional<String> latest(String id) {
        ConcurrentSkipListMap<Long, Versioned> versions = data.get(id);
        if (versions == null || versions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(versions.lastEntry().getValue().value());
    }

    public int versionCount(String id) {
        ConcurrentSkipListMap<Long, Versioned> versions = data.get(id);
        return versions == null ? 0 : versions.size();
    }

    public long appliedWrites() {
        return appliedWrites.sum();
    }
}
