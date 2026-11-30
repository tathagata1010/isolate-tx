package dev.isolate.lease;

/**
 * Leadership grant.
 *
 * @param nodeId the coordinator holding the lease
 * @param epoch  strictly increasing across grants; used as a fencing token
 */
public record Lease(String nodeId, long epoch) {
}
