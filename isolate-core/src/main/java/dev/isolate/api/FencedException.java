package dev.isolate.api;

/**
 * This coordinator's epoch is stale: a newer coordinator has taken over, and this one must stop.
 *
 * <p>Raised by the coordinator's own lease check (on {@code begin}, commits and saga steps), by the log
 * or a resource adapter rejecting a write with an older epoch than one it has seen, and by downstream
 * systems that saga handlers pass {@code StepContext.epoch()} to.
 */
public class FencedException extends IsolateException {
    private static final long serialVersionUID = 1L;

    private final long staleEpoch;
    private final long currentEpoch;

    public FencedException(String where, long staleEpoch, long currentEpoch) {
        super(where + " rejected epoch " + staleEpoch + " (current epoch is " + currentEpoch + ")");
        this.staleEpoch = staleEpoch;
        this.currentEpoch = currentEpoch;
    }

    public long staleEpoch() {
        return staleEpoch;
    }

    public long currentEpoch() {
        return currentEpoch;
    }
}
