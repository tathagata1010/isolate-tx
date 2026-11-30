package dev.isolate.saga;

/**
 * An irreversible side effect delivered after commit through the outbox (FR-11). Delivery is
 * at-least-once; deduplicate on {@code idempotencyKey} (format {@code <txId>:<seq>}) to make it
 * effectively-once.
 */
@FunctionalInterface
public interface EffectHandler {
    void deliver(String idempotencyKey, String payload) throws Exception;
}
