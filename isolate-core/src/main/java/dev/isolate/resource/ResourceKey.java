package dev.isolate.resource;

import java.util.Objects;

/** Address of one record in one external system: {@code namespace/id}, e.g. {@code tickets/T-42}. */
public record ResourceKey(String namespace, String id) implements Comparable<ResourceKey> {

    public ResourceKey {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(id, "id");
        if (namespace.isEmpty() || namespace.indexOf('/') >= 0) {
            throw new IllegalArgumentException("namespace must be non-empty and must not contain '/'");
        }
    }

    public static ResourceKey of(String namespace, String id) {
        return new ResourceKey(namespace, id);
    }

    public static ResourceKey parse(String text) {
        int slash = text.indexOf('/');
        if (slash <= 0) {
            throw new IllegalArgumentException("expected namespace/id but got " + text);
        }
        return new ResourceKey(text.substring(0, slash), text.substring(slash + 1));
    }

    @Override
    public int compareTo(ResourceKey o) {
        int c = namespace.compareTo(o.namespace);
        return c != 0 ? c : id.compareTo(o.id);
    }

    @Override
    public String toString() {
        return namespace + "/" + id;
    }
}
