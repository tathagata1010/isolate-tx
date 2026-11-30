package dev.isolate.resource;

import java.util.Optional;

/**
 * Plug-in that lets Isolate read and write versions in one external system (Adapter pattern).
 * Implementations must be thread-safe.
 *
 * <p>Contract (LLD section 10):
 * <ul>
 *   <li>{@link #readAt} returns the newest version with {@code commitTs <= snapshotTs}, <b>including
 *       deletions</b> (a {@link Versioned} whose value is {@code null}), or empty if the resource never
 *       existed at that point. The coordinator needs a deletion's timestamp to validate correctly; agents
 *       only ever see "absent".</li>
 *   <li>{@link #apply} is <b>idempotent</b> per {@code (id, commitTs, txId)} and <b>fenced</b>: it must
 *       throw {@link dev.isolate.api.FencedException} if {@code epoch} is lower than an epoch it already
 *       saw. In a real store that is a conditional write, e.g.
 *       {@code UPDATE ... WHERE last_epoch <= :epoch}.</li>
 *   <li>Any other exception from {@code apply} is treated as transient: retried in-line, then in the
 *       background up to {@code backgroundRetry.maxAttempts()} (unbounded by default). If those run
 *       out, the coordinator halts and the next one re-applies the write from the log.</li>
 * </ul>
 */
public interface ResourceAdapter {

    /** The namespace this adapter serves; keys look like {@code namespace/id}. */
    String namespace();

    Optional<Versioned> readAt(String id, long snapshotTs);

    /** @param value new value, or {@code null} to delete */
    void apply(String id, String value, long commitTs, long txId, long epoch);

    /** Drop versions that no snapshot at or after {@code horizonTs} can read. Optional. */
    default void vacuum(long horizonTs) {
    }
}
