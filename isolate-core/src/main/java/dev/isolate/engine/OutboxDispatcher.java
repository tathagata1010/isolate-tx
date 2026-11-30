package dev.isolate.engine;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;
import dev.isolate.log.EffectIntent;
import dev.isolate.log.LogRecord;
import dev.isolate.metrics.TxEventListener;
import dev.isolate.saga.EffectHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Delivers a committed transaction's irreversible effects (transactional outbox, FR-11).
 *
 * <p>Each effect gets the stable idempotency key {@code <txId>:<seq>}. Delivery is at-least-once (a crash
 * between delivering and logging {@code EffectDelivered} causes a re-delivery), so handlers deduplicate
 * on the key to make it effectively-once.
 */
final class OutboxDispatcher {
    private static final System.Logger LOG = System.getLogger(OutboxDispatcher.class.getName());

    /** @param pending effects still undelivered after this attempt */
    record Result(int delivered, List<EffectIntent> pending) {
    }

    private final Registry<EffectHandler> handlers;
    private final FencedLog log;
    private final long epoch;
    private final TxEventListener listener;
    private final RetryPolicy retry;

    OutboxDispatcher(Registry<EffectHandler> handlers, FencedLog log, long epoch, TxEventListener listener,
                     RetryPolicy retry) {
        this.handlers = handlers;
        this.log = log;
        this.epoch = epoch;
        this.listener = listener;
        this.retry = retry;
    }

    /**
     * Delivers every effect not in {@code delivered}, adding each success to it.
     *
     * @param delivered mutable set of delivered sequence numbers, shared across retries of one transaction
     * @throws FencedException if this coordinator was replaced
     */
    Result deliver(LogRecord.Committed record, Set<Integer> delivered) {
        int count = 0;
        List<EffectIntent> pending = new ArrayList<>();
        for (EffectIntent effect : record.effects()) {
            if (delivered.contains(effect.seq())) {
                continue;
            }
            Optional<EffectHandler> handler = handlers.find(effect.name());
            if (handler.isEmpty()) { // only possible for records written by an older configuration
                LOG.log(System.Logger.Level.ERROR, "no handler for effect {0} of tx {1}; it stays in the outbox",
                        effect.name(), Long.toHexString(record.txId()));
                pending.add(effect);
                continue;
            }
            try {
                String key = effect.idempotencyKey(record.txId());
                Retrier.run("deliver " + effect.name(), retry, () -> handler.get().deliver(key, effect.payload()));
            } catch (FencedException e) {
                throw e;
            } catch (IsolateException e) {
                pending.add(effect);
                continue;
            }
            delivered.add(effect.seq());
            log.appendBestEffort(new LogRecord.EffectDelivered(record.txId(), epoch, effect.seq()));
            listener.onEffectDelivered(record.txId(), effect.name());
            count++;
        }
        return new Result(count, pending);
    }
}
