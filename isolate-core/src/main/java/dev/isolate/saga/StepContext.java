package dev.isolate.saga;

/**
 * Identifies one saga step execution or compensation.
 *
 * @param txId  transaction id
 * @param seq   position of the step within its transaction
 * @param epoch fencing token of the coordinator making the call. Pass it to the downstream system and
 *              have it reject calls carrying an epoch lower than one it has already seen; that is what
 *              stops a replaced ("zombie") coordinator from running a step after the new coordinator has
 *              already compensated it. Same contract as {@code ResourceAdapter.apply}.
 */
public record StepContext(long txId, int seq, long epoch) {

    /** Stable id for this step, suitable as a downstream idempotency key: {@code <txId hex>/<seq>}. */
    public String stepId() {
        return Long.toHexString(txId) + "/" + seq;
    }
}
