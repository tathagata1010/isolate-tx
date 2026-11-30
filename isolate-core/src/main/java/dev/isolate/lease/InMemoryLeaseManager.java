package dev.isolate.lease;

/**
 * Single-process lease manager: every acquisition takes over and bumps the epoch. Share one instance
 * between coordinators in the same JVM (tests, demos). Its state is lost on restart, which is safe only
 * because {@link #acquire} honours {@code minEpoch} from the log.
 */
public final class InMemoryLeaseManager implements LeaseManager {
    private long epoch;

    @Override
    public synchronized Lease acquire(String nodeId, long minEpoch) {
        epoch = Math.max(epoch, minEpoch) + 1;
        return new Lease(nodeId, epoch);
    }

    @Override
    public synchronized long currentEpoch() {
        return epoch;
    }
}
