package dev.isolate.log;

import dev.isolate.api.FencedException;

import java.util.ArrayList;
import java.util.List;

/**
 * Log kept in memory; every write is immediately "durable". Share one instance between coordinators in
 * tests to simulate a log that survives a coordinator crash, as a replicated or networked log would.
 */
public final class InMemoryTxLog implements TxLog {
    private final List<LogRecord> records = new ArrayList<>();
    private long highestEpoch;

    @Override
    public synchronized long write(LogRecord record) {
        if (record.epoch() < highestEpoch) {
            throw new FencedException("log", record.epoch(), highestEpoch);
        }
        highestEpoch = record.epoch();
        records.add(record);
        return records.size();
    }

    @Override
    public void awaitDurable(long lsn) {
        // memory is as durable as it gets
    }

    @Override
    public synchronized List<LogRecord> readAll() {
        return List.copyOf(records);
    }

    @Override
    public synchronized long highestEpoch() {
        return highestEpoch;
    }

    public synchronized int size() {
        return records.size();
    }
}
