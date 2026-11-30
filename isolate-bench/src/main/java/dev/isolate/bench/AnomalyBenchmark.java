package dev.isolate.bench;

import dev.isolate.api.ConcurrencyPolicy;
import dev.isolate.Isolate;
import dev.isolate.api.IsolationLevel;
import dev.isolate.api.TxAbortedException;
import dev.isolate.api.TxOptions;
import dev.isolate.log.FileTxLog;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.log.TxLog;
import dev.isolate.metrics.IsolateMetrics;
import dev.isolate.metrics.LatencyHistogram;
import dev.isolate.resource.InMemoryResourceAdapter;
import dev.isolate.resource.ResourceKey;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reproduces the anomalies Isolate prevents and measures what each guarantee costs.
 *
 * <pre>
 * mvn -q -pl isolate-bench -am package -DskipTests
 * java -cp isolate-core/target/classes:isolate-bench/target/classes dev.isolate.bench.AnomalyBenchmark [report.md]
 * </pre>
 */
public final class AnomalyBenchmark {
    private static final String NS = "bench";
    private final StringBuilder report = new StringBuilder();

    public static void main(String[] args) throws Exception {
        AnomalyBenchmark bench = new AnomalyBenchmark();
        bench.header();
        bench.lostUpdate();
        bench.writeSkew();
        bench.contention();
        bench.overhead();
        System.out.println(bench.report);
        if (args.length > 0) {
            Path out = Path.of(args[0]).toAbsolutePath();
            Files.createDirectories(out.getParent());
            Files.writeString(out, bench.report.toString());
            System.out.println("report written to " + args[0]);
        }
    }

    private void header() {
        Runtime rt = Runtime.getRuntime();
        line("# Isolate benchmark results");
        line("");
        line("Generated " + LocalDate.now() + " on Java " + Runtime.version() + ", "
                + rt.availableProcessors() + " cores, " + System.getProperty("os.name")
                + ". Single coordinator, in-process adapters, simulated LLM latency scaled down to milliseconds.");
        line("Numbers vary between runs and machines; the **shape** of the results is what matters.");
        line("");
    }

    // ------------------------------------------------------------------ 1. lost update

    private void lostUpdate() throws Exception {
        int agents = 16;
        int perAgent = 25;
        int expected = agents * perAgent;
        line("## 1. Lost update: " + agents + " agents x " + perAgent + " increments of one shared counter");
        line("");
        line("Each transaction reads the counter, \"thinks\" (1 to 3 ms, 800 to 2,000 tokens), and writes counter + 1.");
        line("");
        line("| Isolation + policy | Expected | Final value | Lost updates | Aborts (retried) | Wasted tokens | Throughput (tx/s) |");
        line("|---|---:|---:|---:|---:|---:|---:|");
        record Config(IsolationLevel level, ConcurrencyPolicy policy) {
        }
        List<Config> configs = List.of(
                new Config(IsolationLevel.READ_COMMITTED, ConcurrencyPolicy.OPTIMISTIC),
                new Config(IsolationLevel.SNAPSHOT, ConcurrencyPolicy.OPTIMISTIC),
                new Config(IsolationLevel.SERIALIZABLE, ConcurrencyPolicy.OPTIMISTIC),
                new Config(IsolationLevel.SNAPSHOT, ConcurrencyPolicy.PESSIMISTIC),
                new Config(IsolationLevel.SNAPSHOT, ConcurrencyPolicy.ADAPTIVE));
        for (Config config : configs) {
            IsolationLevel level = config.level();
            InMemoryResourceAdapter store = new InMemoryResourceAdapter(NS);
            Isolate isolate = Isolate.builder().adapter(store).build();
            ResourceKey counter = ResourceKey.of(NS, "approvals");
            isolate.run(TxOptions.snapshot("setup"), tx -> {
                tx.write(counter, "0");
                return null;
            });
            long start = System.nanoTime();
            parallel(agents, agent -> {
                SimulatedLlm llm = new SimulatedLlm(agent, 1, 3, 800, 2_000);
                TxOptions options = TxOptions.snapshot("agent-" + agent).withIsolation(level)
                        .withPolicy(config.policy()).withExpectedTokens(1_400).withMaxAttempts(1_000)
                        .withLockTimeout(Duration.ofSeconds(30));
                for (int i = 0; i < perAgent; i++) {
                    isolate.run(options, tx -> {
                        int v = Integer.parseInt(tx.read(counter).orElseThrow());
                        llm.think(tx);
                        tx.write(counter, String.valueOf(v + 1));
                        return null;
                    });
                }
            });
            double seconds = (System.nanoTime() - start) / 1e9;
            int finalValue = Integer.parseInt(store.latest("approvals").orElseThrow());
            IsolateMetrics.Snapshot m = isolate.metrics();
            isolate.close();
            line(String.format(Locale.ROOT, "| `%s` + `%s` | %d | %d | **%d** | %d | %s | %.0f |", level,
                    config.policy(), expected, finalValue, expected - finalValue, m.aborted(),
                    pct(m.wastedTokenRatio()), expected / seconds));
        }
        line("");
    }

    // ------------------------------------------------------------------ 2. write skew

    private void writeSkew() throws Exception {
        int rounds = 200;
        line("## 2. Write skew: on-call roster, " + rounds + " rounds");
        line("");
        line("Alice and Bob are on call. In each round, both of their agents check \"is the other one still on call?\" "
                + "and, if so, take themselves off. The rule: at least one engineer stays on call.");
        line("");
        line("| Isolation | Rounds | Rule violated (nobody on call) | Aborts (retried) | Wasted tokens |");
        line("|---|---:|---:|---:|---:|");
        for (IsolationLevel level : IsolationLevel.values()) {
            InMemoryResourceAdapter store = new InMemoryResourceAdapter(NS);
            Isolate isolate = Isolate.builder().adapter(store).build();
            int violations = 0;
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int r = 0; r < rounds; r++) {
                    ResourceKey alice = ResourceKey.of(NS, "r" + r + "/alice");
                    ResourceKey bob = ResourceKey.of(NS, "r" + r + "/bob");
                    isolate.run(TxOptions.snapshot("setup"), tx -> {
                        tx.write(alice, "on");
                        tx.write(bob, "on");
                        return null;
                    });
                    CountDownLatch bothRead = new CountDownLatch(2);
                    List<Future<?>> futures = new ArrayList<>();
                    for (ResourceKey self : List.of(alice, bob)) {
                        ResourceKey other = self == alice ? bob : alice;
                        SimulatedLlm llm = new SimulatedLlm(r * 2L + (self == alice ? 0 : 1), 0, 1, 500, 1_500);
                        futures.add(pool.submit(() -> isolate.run(
                                TxOptions.snapshot(self.id()).withIsolation(level).withMaxAttempts(50), tx -> {
                                    boolean selfOn = "on".equals(tx.read(self).orElse("off"));
                                    boolean otherOn = "on".equals(tx.read(other).orElse("off"));
                                    bothRead.countDown();
                                    bothRead.await(20, TimeUnit.MILLISECONDS); // make the agents overlap
                                    llm.think(tx);
                                    if (selfOn && otherOn) {
                                        tx.write(self, "off");
                                    }
                                    return null;
                                })));
                    }
                    for (Future<?> f : futures) {
                        f.get();
                    }
                    boolean anyoneOn = "on".equals(store.latest(alice.id()).orElse("off"))
                            || "on".equals(store.latest(bob.id()).orElse("off"));
                    if (!anyoneOn) {
                        violations++;
                    }
                }
            }
            IsolateMetrics.Snapshot m = isolate.metrics();
            isolate.close();
            line(String.format(Locale.ROOT, "| `%s` | %d | **%d** | %d | %s |", level, rounds, violations,
                    m.aborted(), pct(m.wastedTokenRatio())));
        }
        line("");
    }

    // ------------------------------------------------------------------ 3. contention vs policy

    private void contention() throws Exception {
        int agents = 32;
        int perAgent = 20;
        int hotKeys = 4;
        int coldKeys = 1_000;
        line("## 3. Concurrency policy under contention (`SERIALIZABLE`)");
        line("");
        line(agents + " agents x " + perAgent + " transactions. 80% touch one of " + hotKeys + " hot keys, 20% one of "
                + coldKeys + " cold keys. Each transaction reads a key, thinks (2 to 6 ms, 2,000 to 6,000 tokens), "
                + "and writes it.");
        line("");
        line("| Policy | Committed | Aborts | Wasted tokens | Useful tokens | Throughput (tx/s) | p50 tx latency | p99 tx latency |");
        line("|---|---:|---:|---:|---:|---:|---:|---:|");
        for (ConcurrencyPolicy policy : ConcurrencyPolicy.values()) {
            InMemoryResourceAdapter store = new InMemoryResourceAdapter(NS);
            Isolate isolate = Isolate.builder().adapter(store).adaptiveThresholdTokens(300).build();
            LatencyHistogram latency = new LatencyHistogram();
            long start = System.nanoTime();
            parallel(agents, agent -> {
                SimulatedLlm llm = new SimulatedLlm(1_000 + agent, 2, 6, 2_000, 6_000);
                TxOptions options = TxOptions.serializable("agent-" + agent).withPolicy(policy)
                        .withExpectedTokens(4_000).withMaxAttempts(500).withLockTimeout(Duration.ofSeconds(10));
                for (int i = 0; i < perAgent; i++) {
                    boolean hot = llm.nextInt(100) < 80;
                    ResourceKey key = ResourceKey.of(NS, hot ? "hot-" + llm.nextInt(hotKeys) : "cold-" + llm.nextInt(coldKeys));
                    long t0 = System.nanoTime();
                    isolate.run(options, tx -> {
                        int v = Integer.parseInt(tx.read(key).orElse("0"));
                        llm.think(tx);
                        tx.write(key, String.valueOf(v + 1));
                        return null;
                    });
                    latency.record(System.nanoTime() - t0);
                }
            });
            double seconds = (System.nanoTime() - start) / 1e9;
            IsolateMetrics.Snapshot m = isolate.metrics();
            isolate.close();
            line(String.format(Locale.ROOT, "| `%s` | %d | %d | **%s** (%,d) | %,d | %.0f | %.1f ms | %.1f ms |", policy,
                    m.committed(), m.aborted(), pct(m.wastedTokenRatio()), m.wastedTokens(), m.usefulTokens(),
                    m.committed() / seconds, latency.percentileMillis(50), latency.percentileMillis(99)));
        }
        line("");
    }

    // ------------------------------------------------------------------ 4. coordinator overhead

    private void overhead() throws Exception {
        line("## 4. Coordinator overhead (no think time, low contention)");
        line("");
        line("8 threads commit small transactions (read 1 key, write 1 key) on random keys out of 1,000,000. "
                + "This measures Isolate itself, not the agents.");
        line("");
        line("| Log | Transactions | Throughput (commits/s) | Commit p50 | Commit p99 | Commits per disk flush |");
        line("|---|---:|---:|---:|---:|---:|");
        Path dir = Files.createTempDirectory("isolate-bench");
        record Variant(String name, TxLog log, int txPerThread) {
        }
        List<Variant> variants = List.of(
                new Variant("in-memory", new InMemoryTxLog(), 25_000),
                new Variant("file, no fsync", new FileTxLog(dir.resolve("nofsync.log"), false), 10_000),
                new Variant("file, fsync (group commit)", new FileTxLog(dir.resolve("fsync.log"), true), 1_000));
        for (Variant v : variants) {
            InMemoryResourceAdapter store = new InMemoryResourceAdapter(NS);
            Isolate isolate = Isolate.builder().log(v.log()).adapter(store).build();
            int threads = 8;
            long start = System.nanoTime();
            parallel(threads, t -> {
                SplittableRandom rnd = new SplittableRandom(t);
                TxOptions options = TxOptions.snapshot("t" + t).withMaxAttempts(100);
                for (int i = 0; i < v.txPerThread(); i++) {
                    ResourceKey key = ResourceKey.of(NS, "k" + rnd.nextInt(1_000_000));
                    isolate.run(options, tx -> {
                        tx.read(key);
                        tx.write(key, "v");
                        return null;
                    });
                }
            });
            double seconds = (System.nanoTime() - start) / 1e9;
            IsolateMetrics.Snapshot m = isolate.metrics();
            String perFlush = v.log() instanceof FileTxLog f && f.flushCount() > 0
                    ? String.format(Locale.ROOT, "%.1f", (double) m.committed() / f.flushCount()) : "n/a";
            line(String.format(Locale.ROOT, "| %s | %,d | %,.0f | %.3f ms | %.3f ms | %s |", v.name(), m.committed(),
                    m.committed() / seconds, m.commitP50Millis(), m.commitP99Millis(), perFlush));
            isolate.close();
            v.log().close();
        }
        line("");
        line("Takeaway: the coordinator adds well under a millisecond per commit, which disappears next to LLM calls "
                + "that take seconds. With durable `fsync`, group commit lets concurrent commits share one disk flush.");
        line("");
    }

    // ------------------------------------------------------------------ helpers

    @FunctionalInterface
    private interface AgentWork {
        void run(int agent) throws Exception;
    }

    private static void parallel(int agents, AgentWork work) throws Exception {
        AtomicInteger failures = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int a = 0; a < agents; a++) {
                int agent = a;
                futures.add(pool.submit(() -> {
                    try {
                        work.run(agent);
                    } catch (TxAbortedException e) {
                        failures.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        }
        if (failures.get() > 0) {
            System.err.println(failures.get() + " agents gave up after max attempts");
        }
    }

    private static String pct(double ratio) {
        return String.format(Locale.ROOT, "%.1f%%", ratio * 100);
    }

    private void line(String s) {
        report.append(s).append('\n');
    }
}
