package dev.isolate.engine;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable name-to-plug-in lookup (resource adapters, saga handlers, effect handlers) with one
 * consistent error message for unknown names.
 */
final class Registry<T> {
    private final String kind;
    private final Map<String, T> entries;

    Registry(String kind, Map<String, T> entries) {
        this.kind = kind;
        this.entries = Map.copyOf(entries);
    }

    /** @throws IllegalArgumentException if nothing is registered under {@code name} */
    T require(String name) {
        T value = entries.get(name);
        if (value == null) {
            throw new IllegalArgumentException("no " + kind + " registered for '" + name + "'");
        }
        return value;
    }

    Optional<T> find(String name) {
        return Optional.ofNullable(entries.get(name));
    }

    Collection<T> all() {
        return entries.values();
    }

    Set<String> names() {
        return entries.keySet();
    }
}
