package dev.isolate.engine;

/**
 * Lifecycle of a transaction (State pattern, as a guarded enum).
 *
 * <pre>
 * ACTIVE ──commit()──▶ COMMITTING ──record durable──▶ COMMITTED
 *    │                     ├──conflict / fenced──────▶ ABORTED
 *    └──abort / wound─────▶ ABORTED                    IN_DOUBT (log flush failed; recovery decides)
 * </pre>
 * Only the transitions listed in {@link #canMoveTo} are legal; anything else is a bug and fails loudly.
 */
public enum TxStatus {
    ACTIVE,
    COMMITTING,
    COMMITTED,
    ABORTED,
    /** The commit record was written but its flush failed: the outcome is unknown until recovery. */
    IN_DOUBT;

    boolean canMoveTo(TxStatus next) {
        return switch (this) {
            case ACTIVE -> next == COMMITTING || next == ABORTED;
            case COMMITTING -> next == COMMITTED || next == ABORTED || next == IN_DOUBT;
            case COMMITTED, ABORTED, IN_DOUBT -> false;
        };
    }

    public boolean isTerminal() {
        return this == COMMITTED || this == ABORTED || this == IN_DOUBT;
    }
}
