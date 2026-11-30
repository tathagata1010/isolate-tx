package dev.isolate;

/**
 * The agent's work inside {@link Isolate#run}. It may run more than once (after retryable aborts), so
 * keep side effects inside the transaction ({@code eager}, {@code afterCommit}) rather than around it.
 */
@FunctionalInterface
public interface TxBody<T> {
    T run(AgentTransaction tx) throws Exception;
}
