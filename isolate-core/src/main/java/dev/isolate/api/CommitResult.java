package dev.isolate.api;

/**
 * Outcome of a successful commit. A commit is final once this object exists: the decision is durable
 * and will survive crashes, even if some follow-up work is still pending.
 *
 * @param txId           transaction id
 * @param commitTs       hybrid-logical timestamp at which the transaction took effect
 * @param readOnly       true if nothing was written (committed for free at its snapshot)
 * @param applyPending   true if at least one write has not reached its resource yet. Isolate keeps
 *                       retrying in the background; readers will not see a snapshot that includes
 *                       this commit until it is fully applied.
 * @param pendingEffects number of irreversible effects not yet delivered; retried in the background
 */
public record CommitResult(long txId, long commitTs, boolean readOnly, boolean applyPending, int pendingEffects) {

    public static CommitResult readOnly(long txId, long snapshotTs) {
        return new CommitResult(txId, snapshotTs, true, false, 0);
    }

    /** True when every write is visible and every effect was delivered. */
    public boolean isComplete() {
        return !applyPending && pendingEffects == 0;
    }
}
