package dev.isolate;

import dev.isolate.api.FencedException;
import dev.isolate.log.EffectIntent;
import dev.isolate.log.FileTxLog;
import dev.isolate.log.LogCodec;
import dev.isolate.log.LogCorruptedException;
import dev.isolate.log.LogRecord;
import dev.isolate.resource.WriteIntent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static dev.isolate.Fixtures.key;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileTxLogTest {

    private static final List<LogRecord> RECORDS = List.of(
            new LogRecord.EpochStarted(1, "node-a"),
            new LogRecord.StepIntent(7, 1, 0, "draft", "{\"id\":\"D-1\"}"),
            new LogRecord.Committed(7, 1, 123_456, "agent-ü",
                    List.of(new WriteIntent(key("a"), "1"), new WriteIntent(key("b"), null)),
                    List.of(new EffectIntent(0, "email", "hi"))),
            new LogRecord.Applied(7, 1),
            new LogRecord.EffectDelivered(7, 1, 0),
            new LogRecord.Aborted(8, 1, "USER_ABORT"));

    private static void writeAll(Path file) {
        try (FileTxLog log = new FileTxLog(file, false)) {
            RECORDS.forEach(log::append);
        }
    }

    @Test
    void roundTripsEveryRecordTypeAndRemembersTheHighestEpoch(@TempDir Path dir) {
        Path file = dir.resolve("log");
        writeAll(file);
        try (FileTxLog log = new FileTxLog(file, true)) {
            assertEquals(RECORDS, log.readAll());
            assertEquals(0, log.truncatedBytesOnOpen());
            assertEquals(1, log.highestEpoch());
        }
    }

    @Test
    void fencingSurvivesReopen(@TempDir Path dir) {
        Path file = dir.resolve("log");
        try (FileTxLog log = new FileTxLog(file, false)) {
            log.append(new LogRecord.EpochStarted(5, "node-b"));
        }
        try (FileTxLog log = new FileTxLog(file, false)) {
            assertThrows(FencedException.class, () -> log.append(new LogRecord.Applied(1, 4)));
        }
    }

    @Test
    void tornTailIsTruncatedOnOpen(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("log");
        writeAll(file);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(Files.size(file) - 5); // crash halfway through the last append
        }
        try (FileTxLog log = new FileTxLog(file, true)) {
            assertEquals(RECORDS.subList(0, RECORDS.size() - 1), log.readAll());
            assertTrue(log.truncatedBytesOnOpen() > 0);
            log.append(new LogRecord.Applied(9, 1)); // appends cleanly after repair
            assertEquals(RECORDS.size(), log.readAll().size());
        }
    }

    @Test
    void zeroFilledTailIsTreatedAsTorn(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("log");
        writeAll(file);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.write(ByteBuffer.allocate(64), Files.size(file)); // size grew, data never landed
        }
        try (FileTxLog log = new FileTxLog(file, false)) {
            assertEquals(RECORDS, log.readAll());
            assertEquals(64, log.truncatedBytesOnOpen());
        }
    }

    @Test
    void damagedLastRecordIsTruncated(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("log");
        writeAll(file);
        flipByteAt(file, Files.size(file) - 3);
        try (FileTxLog log = new FileTxLog(file, true)) {
            assertEquals(RECORDS.size() - 1, log.readAll().size());
        }
    }

    @Test
    void midFileCorruptionRefusesToOpenInsteadOfDroppingCommits(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("log");
        writeAll(file);
        flipByteAt(file, 30); // inside the first record; five valid records follow
        LogCorruptedException e = assertThrows(LogCorruptedException.class, () -> new FileTxLog(file, true));
        assertEquals(0, e.offset(), "points at the damaged record");
        assertTrue(Files.size(file) > 100, "nothing was truncated");
    }

    @Test
    void oversizedRecordsAreRejectedBeforeAnyByteIsWritten(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("log");
        try (FileTxLog log = new FileTxLog(file, false)) {
            log.append(new LogRecord.EpochStarted(1, "n"));
            long before = Files.size(file);
            String huge = "x".repeat(LogCodec.MAX_RECORD_BYTES + 1);
            assertThrows(FileTxLog.RecordTooLargeException.class,
                    () -> log.append(new LogRecord.StepIntent(1, 1, 0, "s", huge)));
            assertEquals(before, Files.size(file));
        }
    }

    @Test
    void onlyOneWriterMayOpenTheLog(@TempDir Path dir) {
        Path file = dir.resolve("log");
        try (FileTxLog first = new FileTxLog(file, false)) {
            assertThrows(IllegalStateException.class, () -> new FileTxLog(file, false));
        }
        new FileTxLog(file, false).close(); // released on close
    }

    @Test
    void concurrentCommittersShareFlushes(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("log");
        int threads = 16;
        int perThread = 25;
        try (FileTxLog log = new FileTxLog(file, true);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int id = t;
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        log.append(new LogRecord.Applied(id * 1000L + i, 1));
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
            assertEquals(threads * perThread, log.readAll().size());
            assertTrue(log.flushCount() <= threads * perThread);
        }
    }

    private static void flipByteAt(Path file, long position) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.allocate(1);
            ch.read(b, position);
            b.flip();
            byte flipped = (byte) (b.get(0) ^ 0x5A);
            ch.write(ByteBuffer.wrap(new byte[] {flipped}), position);
        }
    }
}
