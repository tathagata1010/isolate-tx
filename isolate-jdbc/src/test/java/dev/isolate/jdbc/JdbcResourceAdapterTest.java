package dev.isolate.jdbc;

import dev.isolate.Isolate;
import dev.isolate.api.FencedException;
import dev.isolate.api.TxOptions;
import dev.isolate.log.InMemoryTxLog;
import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.Versioned;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcResourceAdapterTest {
    private JdbcDataSource ds;
    private JdbcResourceAdapter adapter;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        adapter = new JdbcResourceAdapter(ds, "tickets");
        adapter.createSchema("CLOB");
    }

    @Test
    void readsTheNewestVersionAtOrBeforeTheSnapshotIncludingTombstones() {
        adapter.apply("T-1", "new", 10, 1, 1);
        adapter.apply("T-1", "triaged", 20, 2, 1);
        adapter.apply("T-1", null, 30, 3, 1);

        assertTrue(adapter.readAt("T-1", 5).isEmpty());
        assertEquals("new", adapter.readAt("T-1", 15).orElseThrow().value());
        assertEquals("triaged", adapter.readAt("T-1", 29).orElseThrow().value());
        Versioned tombstone = adapter.readAt("T-1", 99).orElseThrow();
        assertEquals(30, tombstone.commitTs());
        assertEquals(null, tombstone.value());
    }

    @Test
    void replayingTheSameWriteIsIdempotentButAForeignWriteAtTheSameTimestampFails() {
        adapter.apply("T-1", "a", 10, 7, 1);
        adapter.apply("T-1", "a", 10, 7, 1); // crash replay
        assertEquals("a", adapter.readAt("T-1", 10).orElseThrow().value());
        assertThrows(IllegalStateException.class, () -> adapter.apply("T-1", "b", 10, 8, 1));
    }

    @Test
    void aStaleEpochIsFencedOnceANewerCoordinatorWrote() {
        adapter.apply("T-1", "from-epoch-2", 10, 1, 2);
        FencedException e = assertThrows(FencedException.class, () -> adapter.apply("T-1", "zombie", 20, 2, 1));
        assertTrue(e.getMessage().contains("tickets"), e.getMessage());
        assertEquals("from-epoch-2", adapter.readAt("T-1", 99).orElseThrow().value()); // zombie write rolled back
    }

    @Test
    void vacuumKeepsTheVersionVisibleAtTheHorizon() {
        adapter.apply("T-1", "v1", 10, 1, 1);
        adapter.apply("T-1", "v2", 20, 2, 1);
        adapter.apply("T-1", "v3", 30, 3, 1);
        adapter.vacuum(25);
        assertTrue(adapter.readAt("T-1", 15).isEmpty(), "v1 is gone");
        assertEquals("v2", adapter.readAt("T-1", 25).orElseThrow().value());
        assertEquals("v3", adapter.readAt("T-1", 30).orElseThrow().value());
    }

    @Test
    void rejectsTablePrefixesThatCouldInjectSql() {
        assertThrows(IllegalArgumentException.class, () -> new JdbcResourceAdapter(ds, "x", "t; DROP TABLE y; --"));
    }

    @Test
    void preventsLostUpdatesEndToEndAndKeepsDataAcrossCoordinatorRestarts() throws Exception {
        ResourceKey counter = ResourceKey.of("tickets", "counter");
        InMemoryTxLog log = new InMemoryTxLog();
        try (Isolate isolate = Isolate.builder().log(log).adapter(adapter).build()) {
            isolate.run(TxOptions.snapshot("init"), tx -> {
                tx.write(counter, "0");
                return null;
            });
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> agents = new ArrayList<>();
                for (int a = 0; a < 8; a++) {
                    agents.add(pool.submit(() -> {
                        for (int i = 0; i < 10; i++) {
                            isolate.run(TxOptions.snapshot("agent").withMaxAttempts(1_000), tx -> {
                                int n = Integer.parseInt(tx.read(counter).orElseThrow());
                                tx.write(counter, Integer.toString(n + 1));
                                return null;
                            });
                        }
                        return null;
                    }));
                }
                for (Future<?> f : agents) {
                    f.get();
                }
            }
            assertTrue(isolate.awaitBackgroundIdle(Duration.ofSeconds(5)));
        }

        // A new coordinator (new epoch) on the same log and database sees every increment.
        JdbcResourceAdapter reopened = new JdbcResourceAdapter(ds, "tickets");
        try (Isolate isolate = Isolate.builder().log(log).adapter(reopened).build()) {
            Optional<String> value = isolate.run(TxOptions.snapshot("reader"), tx -> tx.read(counter));
            assertEquals("80", value.orElseThrow());
        }
    }
}
