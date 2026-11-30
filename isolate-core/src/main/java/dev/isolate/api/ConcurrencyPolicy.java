package dev.isolate.api;

/**
 * When a transaction protects itself: at commit time, at first access, or only when it is worth it.
 * See ADR-005: aborts cost tokens, so the choice is an economic one.
 */
public enum ConcurrencyPolicy {
    /** No locks; validate at commit. Cheap under low contention. */
    OPTIMISTIC,
    /** Lock every key on first access with wound-wait. Few aborts, more waiting. */
    PESSIMISTIC,
    /** Lock a key only when contention(key) x tokens at stake crosses a threshold. */
    ADAPTIVE
}
