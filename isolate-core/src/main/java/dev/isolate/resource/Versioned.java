package dev.isolate.resource;

/**
 * One committed version of a resource.
 *
 * @param value      the value, or {@code null} for a deletion (tombstone)
 * @param commitTs   commit timestamp of the writing transaction
 * @param writerTxId id of the writing transaction (makes {@code apply} idempotent)
 */
public record Versioned(String value, long commitTs, long writerTxId) {
    public boolean isTombstone() {
        return value == null;
    }
}
