package dev.isolate.log;

import java.util.Objects;

/**
 * An irreversible effect waiting in the outbox.
 *
 * @param seq     position within its transaction (0, 1, 2, ...)
 * @param name    registered effect handler name
 * @param payload handler input
 */
public record EffectIntent(int seq, String name, String payload) {
    public EffectIntent {
        Objects.requireNonNull(name, "name");
    }

    /** Stable across retries and recoveries: {@code <txId hex>:<seq>}. */
    public String idempotencyKey(long txId) {
        return Long.toHexString(txId) + ":" + seq;
    }
}
