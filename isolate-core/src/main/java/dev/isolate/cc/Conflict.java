package dev.isolate.cc;

import dev.isolate.resource.ResourceKey;

/**
 * Why validation failed.
 *
 * @param key           the contended resource
 * @param type          write-write (lost update) or read-write (write skew)
 * @param conflictingTs commit timestamp of the newer version that caused the conflict
 */
public record Conflict(ResourceKey key, Type type, long conflictingTs) {
    public enum Type {
        WRITE_WRITE,
        READ_WRITE
    }
}
