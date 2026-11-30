package dev.isolate.resource;

import java.util.Objects;

/** A buffered write: set {@code key} to {@code value}, or delete it when {@code value} is null. */
public record WriteIntent(ResourceKey key, String value) {
    public WriteIntent {
        Objects.requireNonNull(key, "key");
    }
}
