package dev.isolate.api;

/**
 * The transaction did not commit and none of its writes or irreversible effects will happen. Saga steps
 * it ran have been (or are being) compensated. Carries the reason and the tokens the attempt burned.
 */
public class TxAbortedException extends IsolateException {
    private static final long serialVersionUID = 1L;

    private final AbortReason reason;
    private final long txId;
    private final long tokensWasted;

    public TxAbortedException(AbortReason reason, long txId, String detail, long tokensWasted) {
        this(reason, txId, detail, tokensWasted, null);
    }

    public TxAbortedException(AbortReason reason, long txId, String detail, long tokensWasted, Throwable cause) {
        super("tx " + Long.toHexString(txId) + " aborted: " + reason + (detail == null ? "" : " (" + detail + ")"),
                cause);
        this.reason = reason;
        this.txId = txId;
        this.tokensWasted = tokensWasted;
    }

    public AbortReason reason() {
        return reason;
    }

    /** Whether running the same work again can succeed (conflicts, wounds, lock timeouts). */
    public boolean retryable() {
        return reason.retryable();
    }

    public long txId() {
        return txId;
    }

    public long tokensWasted() {
        return tokensWasted;
    }
}
