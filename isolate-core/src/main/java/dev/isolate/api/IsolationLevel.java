package dev.isolate.api;

/**
 * How much a transaction is protected from concurrent transactions.
 * See ADR-002 for the trade-offs.
 */
public enum IsolationLevel {
    /** Every read sees the latest committed value; last writer wins. Baseline, allows lost updates. */
    READ_COMMITTED,
    /** One consistent snapshot; first committer wins on write-write conflicts. Prevents lost updates. */
    SNAPSHOT,
    /** Snapshot plus read validation at commit. Prevents write skew; results equal a serial order. */
    SERIALIZABLE
}
