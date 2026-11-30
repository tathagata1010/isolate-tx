package dev.isolate.saga;

/**
 * A saga step a transaction has started (its intent is already in the log).
 *
 * @param seq     position within the transaction
 * @param step    registered handler name
 * @param payload handler input; must contain everything compensation needs
 * @param result  handler output, or {@code null} if unknown (the step failed, or we are recovering)
 */
public record StepRecord(int seq, String step, String payload, String result) {
}
