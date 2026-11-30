package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.lease.LeaseManager;
import dev.isolate.metrics.TxEventListener;

import java.util.concurrent.atomic.AtomicReference;

/**
 * This coordinator's epoch and whether it may still act (single source of truth for fencing).
 *
 * <p>A coordinator stops for good ("halts") when it learns it was replaced (a {@link FencedException}
 * from the log, an adapter, or a lease check) or when its log can no longer guarantee durability. After
 * that, every operation fails fast with the original cause; a new coordinator must take over.
 */
public final class EpochFence {
    private static final System.Logger LOG = System.getLogger(EpochFence.class.getName());

    private final String nodeId;
    private final long epoch;
    private final LeaseManager leases;
    private final TxEventListener listener;
    private final AtomicReference<IsolateException> halted = new AtomicReference<>();

    EpochFence(String nodeId, long epoch, LeaseManager leases, TxEventListener listener) {
        this.nodeId = nodeId;
        this.epoch = epoch;
        this.leases = leases;
        this.listener = listener;
    }

    public long epoch() {
        return epoch;
    }

    /** True if a newer coordinator replaced this one. */
    public boolean isFenced() {
        return halted.get() instanceof FencedException;
    }

    /** True if this coordinator stopped for any reason (fenced or failed). */
    public boolean isHalted() {
        return halted.get() != null;
    }

    /**
     * Fails fast if halted, and verifies that the lease still names this epoch. The lease check is
     * best-effort (it narrows the zombie window); the hard guarantee is fencing at the log and resources.
     */
    public void check() {
        IsolateException cause = halted.get();
        if (cause != null) {
            throw cause;
        }
        long current = leases.currentEpoch();
        if (current != epoch) {
            throw fenced(new FencedException("lease of " + nodeId, epoch, current));
        }
    }

    /** Records that we were replaced; returns the first recorded cause (so callers can rethrow it). */
    FencedException fenced(FencedException e) {
        if (halted.compareAndSet(null, e)) {
            LOG.log(System.Logger.Level.WARNING, "coordinator {0} (epoch {1}) was fenced: {2}", nodeId, epoch,
                    e.getMessage());
            listener.onFenced(e.staleEpoch(), e.currentEpoch());
        }
        IsolateException first = halted.get();
        return first instanceof FencedException f ? f : e;
    }

    /** Stop accepting work because durability can no longer be guaranteed (fail-stop). */
    void failStop(String reason, Throwable cause) {
        if (halted.compareAndSet(null, new IsolateException(reason, cause))) {
            LOG.log(System.Logger.Level.ERROR, "coordinator " + nodeId + " stopped: " + reason, cause);
        }
    }
}
