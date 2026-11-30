package dev.isolate;

import dev.isolate.resource.InMemoryResourceAdapter;
import dev.isolate.resource.ResourceKey;
import dev.isolate.saga.SagaHandler;
import dev.isolate.saga.StepContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Shared test helpers. */
final class Fixtures {
    static final String NS = "t";

    private Fixtures() {
    }

    static ResourceKey key(String id) {
        return ResourceKey.of(NS, id);
    }

    /** Polls instead of sleeping a fixed time, so tests are fast when things go well and do not flake. */
    static boolean waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(1);
        }
        return condition.getAsBoolean();
    }

    static void awaitIdle(Isolate isolate) throws InterruptedException {
        if (!isolate.awaitBackgroundIdle(Duration.ofSeconds(5))) {
            throw new AssertionError("background work did not finish: " + isolate.pendingBackgroundWork());
        }
    }

    /** An adapter that can be switched "down" to simulate an outage during apply. */
    static final class FlakyAdapter extends InMemoryResourceAdapter {
        volatile boolean down;

        FlakyAdapter() {
            super(NS);
        }

        @Override
        public synchronized void apply(String id, String value, long commitTs, long txId, long epoch) {
            if (down) {
                throw new IllegalStateException("adapter unavailable");
            }
            super.apply(id, value, commitTs, txId, epoch);
        }
    }

    /** Records every call so tests can assert order, contexts and idempotency keys. */
    static final class Recorder {
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final List<StepContext> contexts = Collections.synchronizedList(new ArrayList<>());
        volatile boolean failing;

        void add(String call) {
            calls.add(call);
        }
    }

    /** Saga handler "reserve": records calls; fails on payload "boom" or while {@code failing}. */
    static SagaHandler reserving(Recorder r) {
        return new SagaHandler() {
            @Override
            public String execute(String payload, StepContext ctx) {
                if (payload.equals("boom")) {
                    throw new IllegalStateException("downstream refused");
                }
                r.contexts.add(ctx);
                r.add("reserve " + payload);
                return "res-" + payload;
            }

            @Override
            public void compensate(String payload, String result, StepContext ctx) {
                if (r.failing) {
                    throw new IllegalStateException("compensation endpoint down");
                }
                r.add("release " + payload + " (" + result + ")");
            }
        };
    }
}
