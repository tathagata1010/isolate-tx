package dev.isolate.saga;

/**
 * A reversible side effect that runs during a transaction (FR-9), e.g. "reserve a slot".
 *
 * <p>Isolate logs the step's intent <b>before</b> calling {@link #execute}, so after a crash it may call
 * {@link #compensate} for a step that never ran, or ran without Isolate seeing the result. Therefore:
 * <ul>
 *   <li>put everything compensation needs (e.g. a client-generated id) in the payload, or derive it from
 *       {@link StepContext#stepId()};</li>
 *   <li>make {@code compensate} idempotent and tolerant of "nothing to undo";</li>
 *   <li>forward {@link StepContext#epoch()} downstream as a fencing token where the system supports it;</li>
 *   <li>{@code result} is {@code null} when compensating during recovery.</li>
 * </ul>
 * <p><b>Retries:</b> {@code execute} is attempted exactly once. If it throws, the transaction aborts with
 * {@code STEP_FAILED} (not retryable) and the step is compensated with the others, so retry transient
 * failures inside the handler if that is what you want. {@code compensate} is retried: a few times
 * in-line, then in the background until it succeeds.
 */
public interface SagaHandler {

    String execute(String payload, StepContext ctx) throws Exception;

    void compensate(String payload, String result, StepContext ctx) throws Exception;
}
