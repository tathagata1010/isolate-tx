package dev.isolate.cli;

import dev.isolate.Isolate;
import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.api.IsolationLevel;
import dev.isolate.api.TxOptions;
import dev.isolate.resource.InMemoryResourceAdapter;
import dev.isolate.resource.ResourceKey;

import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class IsolateCli {
    private static final long STARTING_BUDGET_CENTS = 10_000;
    private static final long REFUND_CENTS = 7_000;
    private static final ResourceKey BUDGET = ResourceKey.of("refunds", "account-42");

    private IsolateCli() {
    }

    public static void main(String[] args) throws Exception {
        int exitCode = run(args, System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) throws Exception {
        if (args.length == 0 || (args.length == 1 && "demo".equals(args[0]))) {
            runRefundDemo(out);
            return 0;
        }
        if (args.length == 1 && ("help".equals(args[0]) || "--help".equals(args[0]) || "-h".equals(args[0]))) {
            out.println("Usage: java -jar isolate-cli.jar [demo|help]");
            out.println("  demo  Compare concurrent refund approvals with and without serializable isolation.");
            return 0;
        }
        err.println("Unknown command: " + String.join(" ", args));
        err.println("Run with --help for usage.");
        return 2;
    }

    private static void runRefundDemo(PrintStream out) throws Exception {
        ScenarioResult unsafe = runScenario(IsolationLevel.READ_COMMITTED);
        ScenarioResult safe = runScenario(IsolationLevel.SERIALIZABLE);

        out.println("Isolate demo: concurrent support-agent refund approvals");
        out.println("Two agents each approve a $70 refund against a shared $100 budget.");
        out.println("Refund effects are recorded in memory; no payment service is contacted.");
        out.println();
        out.printf(Locale.ROOT, "READ_COMMITTED: %s refunded from a %s budget; recorded balance %s%n",
                money(unsafe.refundedCents()), money(STARTING_BUDGET_CENTS), money(unsafe.budgetRemainingCents()));
        out.printf(Locale.ROOT, "  refunds issued: %d; invariant: %s%n", unsafe.refundCount(),
                invariant(unsafe.refundedCents()));
        out.printf(Locale.ROOT, "SERIALIZABLE:   %s refunded from a %s budget; recorded balance %s%n",
                money(safe.refundedCents()), money(STARTING_BUDGET_CENTS), money(safe.budgetRemainingCents()));
        out.printf(Locale.ROOT, "  refunds issued: %d; automatic retries: %d; invariant: %s%n", safe.refundCount(),
                safe.retries(), invariant(safe.refundedCents()));
    }

    private static ScenarioResult runScenario(IsolationLevel isolation) throws Exception {
        InMemoryResourceAdapter store = new InMemoryResourceAdapter("refunds");
        AtomicLong refundedCents = new AtomicLong();
        AtomicInteger refundCount = new AtomicInteger();
        try (Isolate isolate = Isolate.builder()
                .adapter(store)
                .effect("issue-refund", (idempotencyKey, payload) -> {
                    refundedCents.addAndGet(Long.parseLong(payload));
                    refundCount.incrementAndGet();
                })
                .build()) {
            isolate.run(TxOptions.snapshot("initialize-budget"), tx -> {
                tx.write(BUDGET, Long.toString(STARTING_BUDGET_CENTS));
                return null;
            });

            CountDownLatch bothAgentsRead = new CountDownLatch(2);
            TxOptions options = new TxOptions("agent", isolation, ConcurrencyPolicy.OPTIMISTIC, 8, 0,
                    Duration.ofSeconds(5));
            try (var agents = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> runs = new ArrayList<>();
                for (int agent = 0; agent < 2; agent++) {
                    AtomicBoolean firstAttempt = new AtomicBoolean(true);
                    String agentId = "support-agent-" + (agent + 1);
                    TxOptions agentOptions = new TxOptions(agentId, options.isolation(), options.policy(),
                            options.maxAttempts(), options.expectedTokens(), options.lockTimeout());
                    runs.add(agents.submit(() -> isolate.run(agentOptions, tx -> {
                        long available = Long.parseLong(tx.read(BUDGET).orElseThrow());
                        if (firstAttempt.compareAndSet(true, false)) {
                            bothAgentsRead.countDown();
                            if (!bothAgentsRead.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("agents did not reach the shared-read barrier");
                            }
                        }
                        if (available >= REFUND_CENTS) {
                            tx.write(BUDGET, Long.toString(available - REFUND_CENTS));
                            tx.afterCommit("issue-refund", Long.toString(REFUND_CENTS));
                        }
                        return null;
                    })));
                }
                for (Future<?> run : runs) {
                    run.get();
                }
            }
            if (!isolate.awaitBackgroundIdle(Duration.ofSeconds(5))) {
                throw new IllegalStateException("refund outbox did not drain");
            }
            long remaining = Long.parseLong(store.latest(BUDGET.id()).orElseThrow());
            return new ScenarioResult(remaining, refundedCents.get(), refundCount.get(), isolate.metrics().retries());
        }
    }

    private static String invariant(long refundedCents) {
        return refundedCents <= STARTING_BUDGET_CENTS ? "PRESERVED" : "VIOLATED";
    }

    private static String money(long cents) {
        return String.format(Locale.ROOT, "$%d.%02d", cents / 100, cents % 100);
    }

    private record ScenarioResult(long budgetRemainingCents, long refundedCents, int refundCount, long retries) {
    }
}