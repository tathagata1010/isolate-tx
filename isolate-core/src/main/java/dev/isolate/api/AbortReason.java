package dev.isolate.api;

/** Why a transaction aborted, and whether trying again can help. */
public enum AbortReason {
    /** Someone committed a newer version of a key this transaction wrote (lost update prevented). */
    WRITE_WRITE_CONFLICT(true),
    /** Someone committed a newer version of a key this transaction read (write skew prevented). */
    READ_WRITE_CONFLICT(true),
    /** Wounded by an older transaction to break a potential deadlock. */
    WOUNDED(true),
    /** Waited longer than {@link TxOptions#lockTimeout()} for a lock. */
    LOCK_TIMEOUT(true),
    /** This coordinator lost leadership; another one now decides commits. */
    FENCED(false),
    /** A saga step failed; the earlier steps were compensated. */
    STEP_FAILED(false),
    /** The agent called {@code abort()}, closed the transaction without committing, or its body threw. */
    USER_ABORT(false),
    /** The agent's thread was interrupted while waiting (e.g. for a lock). */
    INTERRUPTED(false),
    /** An unexpected failure inside Isolate before the commit point; nothing was committed. */
    INTERNAL_ERROR(false);

    private final boolean retryable;

    AbortReason(boolean retryable) {
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
