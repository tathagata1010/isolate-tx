package dev.isolate;

import dev.isolate.api.AbortReason;
import dev.isolate.api.CommitResult;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.engine.RetryPolicy;
import dev.isolate.resource.InMemoryResourceAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SagaAndOutboxTest {
    private Fixtures.Recorder sagaCalls;
    private Fixtures.Recorder emails;
    private Isolate isolate;

    @BeforeEach
    void setUp() {
        sagaCalls = new Fixtures.Recorder();
        emails = new Fixtures.Recorder();
        isolate = Isolate.builder()
                .adapter(new InMemoryResourceAdapter(Fixtures.NS))
                .saga("reserve", Fixtures.reserving(sagaCalls))
                .effect("email", (idempotencyKey, payload) -> {
                    if (emails.failing) {
                        throw new IllegalStateException("smtp down");
                    }
                    emails.add(idempotencyKey + " " + payload);
                })
                .backgroundRetry(new RetryPolicy(Integer.MAX_VALUE, Duration.ofMillis(1), Duration.ofMillis(5)))
                .build();
    }

    @AfterEach
    void tearDown() {
        isolate.close();
    }

    @Test
    void abortCompensatesStepsInReverseOrder() {
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("planner"));
        tx.eager("reserve", "room");
        tx.eager("reserve", "car");
        tx.abort();
        assertEquals(List.of("reserve room", "reserve car", "release car (res-car)", "release room (res-room)"),
                sagaCalls.calls);
    }

    @Test
    void stepsReceiveTheirFencingContext() {
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("planner"));
        tx.eager("reserve", "room");
        tx.eager("reserve", "car");
        tx.commit();
        assertEquals(isolate.epoch(), sagaCalls.contexts.get(0).epoch());
        assertEquals(tx.txId(), sagaCalls.contexts.get(1).txId());
        assertEquals(1, sagaCalls.contexts.get(1).seq());
    }

    @Test
    void conflictAbortAlsoCompensates() {
        AgentTransaction loser = isolate.begin(TxOptions.snapshot("loser"));
        loser.read(key("slot"));
        loser.eager("reserve", "slot-9");
        loser.write(key("slot"), "loser");
        isolate.run(TxOptions.snapshot("winner"), tx -> {
            tx.write(key("slot"), "winner");
            return null;
        });
        assertThrows(TxAbortedException.class, loser::commit);
        assertTrue(sagaCalls.calls.contains("release slot-9 (res-slot-9)"));
    }

    @Test
    void failingStepAbortsAndCompensatesEverything() {
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("planner"));
        tx.eager("reserve", "room");
        TxAbortedException e = assertThrows(TxAbortedException.class, () -> tx.eager("reserve", "boom"));
        assertEquals(AbortReason.STEP_FAILED, e.reason());
        assertTrue(e.getCause() instanceof IllegalStateException, "the handler's failure is kept as the cause");
        assertEquals("release boom (null)", sagaCalls.calls.get(1), "failed step may have half-run");
        assertEquals("release room (res-room)", sagaCalls.calls.get(2));
    }

    @Test
    void failedCompensationsAreRetriedInTheBackground() throws Exception {
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("planner"));
        tx.eager("reserve", "room");
        sagaCalls.failing = true;
        tx.abort();
        assertEquals(1, isolate.pendingBackgroundWork());
        assertTrue(isolate.metrics().compensationFailures() > 0);

        sagaCalls.failing = false; // the endpoint recovers
        Fixtures.awaitIdle(isolate);
        assertTrue(sagaCalls.calls.contains("release room (res-room)"));
    }

    @Test
    void irreversibleEffectsWaitForCommit() {
        AgentTransaction aborted = isolate.begin(TxOptions.snapshot("mailer"));
        aborted.afterCommit("email", "never");
        aborted.abort();
        assertTrue(emails.calls.isEmpty());

        AgentTransaction tx = isolate.begin(TxOptions.snapshot("mailer"));
        tx.write(key("ticket"), "closed");
        tx.afterCommit("email", "ticket closed");
        assertTrue(emails.calls.isEmpty(), "not before commit");
        CommitResult result = tx.commit();
        assertTrue(result.isComplete());
        assertEquals(List.of(Long.toHexString(tx.txId()) + ":0 ticket closed"), emails.calls);
    }

    @Test
    void undeliverableEffectsDoNotFailTheCommitAndAreRetried() throws Exception {
        emails.failing = true;
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("mailer"));
        tx.write(key("ticket"), "closed");
        tx.afterCommit("email", "ticket closed");
        CommitResult result = tx.commit();
        assertFalse(result.applyPending(), "the write is applied");
        assertEquals(1, result.pendingEffects(), "the email is still in the outbox");

        emails.failing = false;
        Fixtures.awaitIdle(isolate);
        assertEquals(1, emails.calls.size());
    }

    @Test
    void unknownHandlersFailFastAndLeaveTheTransactionUsable() {
        AgentTransaction tx = isolate.begin(TxOptions.snapshot("x"));
        assertThrows(IllegalArgumentException.class, () -> tx.afterCommit("fax", "?"));
        assertThrows(IllegalArgumentException.class, () -> tx.eager("teleport", "?"));
        assertTrue(tx.isActive());
        tx.commit();
    }
}
