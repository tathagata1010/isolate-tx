package dev.isolate.log;

import dev.isolate.resource.WriteIntent;

import java.util.List;

/**
 * Everything Isolate writes to its write-ahead log. Every record carries the writer's epoch so the
 * log can reject records from a stale coordinator. See LLD section 8.
 */
public sealed interface LogRecord {

    long txId();

    long epoch();

    /** A coordinator took over. Appended before recovery so zombies are fenced first. */
    record EpochStarted(long epoch, String nodeId) implements LogRecord {
        @Override
        public long txId() {
            return 0;
        }
    }

    /** Written <b>before</b> a saga step executes (write-ahead intent). */
    record StepIntent(long txId, long epoch, int seq, String step, String payload) implements LogRecord {
    }

    /** The commit point. A redo record: holds every write and pending effect. */
    record Committed(long txId, long epoch, long commitTs, String agentId, List<WriteIntent> writes,
                     List<EffectIntent> effects) implements LogRecord {
        public Committed {
            writes = List.copyOf(writes);
            effects = List.copyOf(effects);
        }
    }

    /** Every write of the transaction reached its adapter. */
    record Applied(long txId, long epoch) implements LogRecord {
    }

    /** One outbox effect was delivered. */
    record EffectDelivered(long txId, long epoch, int seq) implements LogRecord {
    }

    /** The transaction aborted and its saga steps were compensated. */
    record Aborted(long txId, long epoch, String reason) implements LogRecord {
    }
}
