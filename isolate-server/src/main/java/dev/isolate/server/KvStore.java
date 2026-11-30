package dev.isolate.server;

import dev.isolate.log.LogRecord;
import dev.isolate.resource.InMemoryResourceAdapter;
import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.WriteIntent;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The server's built-in key-value store: a multi-version map that is a <b>materialized view of the
 * transaction log</b>.
 *
 * <p>Every committed write is already in the log (the {@code Committed} record is the redo record), so
 * the store needs no storage of its own. At startup, {@link #replay} re-applies every committed write in
 * log order; the coordinator's recovery then finishes anything that was in flight, exactly as it would
 * for an external system. The trade-off: startup time and memory grow with history until log
 * compaction lands (see the roadmap).
 *
 * <p>Client keys are free-form strings (for example {@code tenant-7/refunds/account-42}); they all live
 * in one engine namespace, {@value #NAMESPACE}.
 */
final class KvStore extends InMemoryResourceAdapter {
    static final String NAMESPACE = "kv";
    static final int MAX_KEY_BYTES = 1024;
    static final int MAX_VALUE_BYTES = 1024 * 1024;

    KvStore() {
        super(NAMESPACE);
    }

    /** Maps a client key to the engine's address for it. */
    static ResourceKey key(String clientKey) {
        if (clientKey == null || clientKey.isEmpty()) {
            throw ApiError.badRequest("keys must be non-empty strings");
        }
        if (clientKey.getBytes(StandardCharsets.UTF_8).length > MAX_KEY_BYTES) {
            throw ApiError.badRequest("key longer than " + MAX_KEY_BYTES + " bytes: "
                    + clientKey.substring(0, 32) + "…");
        }
        return ResourceKey.of(NAMESPACE, clientKey);
    }

    /** Validates a value from a client ({@code null} means delete). */
    static String value(String clientKey, Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String s)) {
            throw ApiError.badRequest("value of '" + clientKey + "' must be a string or null (store JSON as a string)");
        }
        if (s.length() > MAX_VALUE_BYTES / 4 && s.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES) {
            throw ApiError.badRequest("value of '" + clientKey + "' is larger than 1 MiB");
        }
        return s;
    }

    /**
     * Rebuilds the store from the log. Must run before the coordinator starts, so recovery finds the
     * history in place.
     *
     * @return number of committed transactions replayed
     */
    int replay(List<LogRecord> records) {
        int replayed = 0;
        for (LogRecord record : records) {
            if (record instanceof LogRecord.Committed c) {
                for (WriteIntent w : c.writes()) {
                    if (NAMESPACE.equals(w.key().namespace())) {
                        apply(w.key().id(), w.value(), c.commitTs(), c.txId(), c.epoch());
                    }
                }
                replayed++;
            }
        }
        return replayed;
    }
}
