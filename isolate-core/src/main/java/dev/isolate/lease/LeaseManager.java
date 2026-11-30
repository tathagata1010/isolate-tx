package dev.isolate.lease;

/**
 * Elects the active coordinator and issues fencing epochs (ADR-003).
 *
 * <p>Contract:
 * <ul>
 *   <li>{@link #acquire} returns an epoch strictly greater than every earlier grant <b>and</b> than
 *       {@code minEpoch}. The coordinator passes the highest epoch found in its log, so a lease manager
 *       that lost its state (e.g. an in-memory one after a restart) still never re-issues an old epoch.</li>
 *   <li>{@link #currentEpoch} is the latest granted epoch. Coordinators compare it with their own to
 *       detect that they were replaced. It is called by every fencing check: on {@code begin}, on every
 *       commit, before every saga step and before every background retry. Implementations backed by a
 *       remote store should cache it with a short TTL.</li>
 * </ul>
 * Production implementations: a row in PostgreSQL with a TTL, etcd, ZooKeeper, or the Raft term in
 * phase 2. Safety comes from fencing with the epoch at the log and the resources, not from lease timing.
 */
public interface LeaseManager {

    Lease acquire(String nodeId, long minEpoch);

    long currentEpoch();
}
