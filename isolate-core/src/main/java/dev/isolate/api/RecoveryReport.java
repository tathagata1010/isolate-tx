package dev.isolate.api;

/**
 * What a coordinator found and fixed when it took over (built from the log at startup).
 *
 * @param epoch                     the new coordinator's epoch
 * @param recordsScanned            log records read
 * @param reappliedTransactions     committed transactions whose writes had not all reached resources
 * @param redeliveredEffects        outbox effects delivered during recovery
 * @param compensatedTransactions   in-doubt transactions whose saga steps were all compensated
 * @param stillPending              work recovery could not finish yet (unreachable resource, failing
 *                                  handler); it continues in the background
 */
public record RecoveryReport(long epoch, int recordsScanned, int reappliedTransactions, int redeliveredEffects,
                             int compensatedTransactions, int stillPending) {
}
