package dev.isolate.log;

import dev.isolate.api.FencedException;
import dev.isolate.api.IsolateException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32C;

/**
 * Append-only log file with group commit.
 *
 * <pre>
 * ┌──────────┬────────────┬────────────────────┐
 * │ len: i32 │ crc32c: i32│ payload: len bytes │  repeated
 * └──────────┴────────────┴────────────────────┘
 * </pre>
 *
 * <h2>Guarantees</h2>
 * <ul>
 *   <li><b>One writer process.</b> The file is locked exclusively ({@link FileChannel#tryLock()}) for the
 *       lifetime of this object; a second process (or a second handle in this JVM) fails fast instead of
 *       interleaving writes. The OS releases the lock if the process dies, so a replacement can take
 *       over. Cross-host failover needs a shared or replicated log, not a shared file (and OS locks are
 *       unreliable on network file systems).</li>
 *   <li><b>Fencing.</b> Records with an epoch lower than the highest one in the file are rejected.</li>
 *   <li><b>Group commit.</b> {@link #write} only buffers the record; {@link #awaitDurable} waits until a
 *       dedicated flusher thread has written and forced it. Concurrent committers share one write and one
 *       {@code force()} per batch, so durable throughput grows with concurrency.</li>
 *   <li><b>Interrupt-safe.</b> Only the private flusher thread touches the channel, so interrupting an
 *       agent thread can never close the log for everyone.</li>
 *   <li><b>Crash repair.</b> On open, a damaged <i>last</i> record (a torn write, which was never
 *       acknowledged) is truncated. Damage followed by more data is real corruption: the open fails with
 *       {@link LogCorruptedException} instead of silently dropping acknowledged commits.</li>
 *   <li><b>Bounded records.</b> Records over {@link LogCodec#MAX_RECORD_BYTES} are rejected on write,
 *       before any byte reaches the file, so a reader can never mistake them for damage.</li>
 * </ul>
 */
public final class FileTxLog implements TxLog {
    private static final int HEADER = 8;

    private final Path path;
    private final FileChannel channel;
    private final FileLock fileLock;
    private final boolean fsync;

    // Group commit with a dedicated flusher. Writers frame records into `pending` (memory) under `lock`
    // and wake the flusher. The flusher drains the whole batch, writes it with one positional write and
    // flushes it with one force(); waiters sleep until `durable` covers their LSN. Records written during
    // a flush accumulate for the next batch.
    //
    // Why a dedicated thread instead of "the first waiter flushes": FileChannel is interruptible. If a
    // caller thread that happens to be doing the I/O is interrupted (a cancelled future, a timed-out
    // agent), the JDK closes the channel, which would break the log for every agent. Only the flusher,
    // which nothing outside this class can interrupt, ever touches the channel after open.
    private final ReentrantLock lock = new ReentrantLock(); // not synchronized: virtual threads must not pin
    private final Condition work = lock.newCondition();      // flusher: there is something to flush
    private final Condition batchDone = lock.newCondition(); // waiters: durable advanced, or failure
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(64 * 1024);
    private long pendingStart;  // file offset of the first pending byte
    private long end;           // logical end of the log == LSN of the last record written
    private long durable;       // every byte below this offset is written (and forced if fsync)
    private long requested;     // highest LSN someone is waiting for
    private boolean closed;
    private IOException failed; // sticky: after a failed flush, durability is unknown
    private long highestEpoch;
    private final long truncatedBytes;
    private final LongAdder flushes = new LongAdder();
    private final Thread flusher;

    /**
     * Opens (or creates) the log, takes the exclusive file lock and repairs a torn tail.
     *
     * @param fsync {@code true} for crash durability; {@code false} only for tests and benchmarks
     * @throws LogCorruptedException if the file is damaged somewhere other than its tail
     * @throws IllegalStateException if another process or handle already has the log open
     */
    public FileTxLog(Path path, boolean fsync) {
        this.path = path.toAbsolutePath();
        this.fsync = fsync;
        FileChannel ch = null;
        try {
            Path parent = this.path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            ch = FileChannel.open(this.path, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            this.fileLock = lockExclusively(ch);
            this.channel = ch;
            Scan scan = scan(false, channel.size());
            long size = channel.size();
            this.truncatedBytes = size - scan.validEnd();
            if (truncatedBytes > 0) {
                channel.truncate(scan.validEnd());
                channel.force(true);
            }
            this.highestEpoch = scan.highestEpoch();
            this.end = scan.validEnd();
            this.durable = scan.validEnd();
            this.pendingStart = scan.validEnd();
        } catch (IOException e) {
            closeQuietly(ch);
            throw new UncheckedIOException("cannot open log " + this.path, e);
        } catch (RuntimeException e) {
            closeQuietly(ch);
            throw e;
        }
        this.flusher = Thread.ofPlatform().daemon().name("isolate-log-flusher-" + this.path.getFileName())
                .start(this::flushLoop);
    }

    @Override
    public long write(LogRecord record) {
        byte[] payload = LogCodec.encode(record);
        if (payload.length > LogCodec.MAX_RECORD_BYTES) { // checked before any byte is buffered
            throw new RecordTooLargeException(payload.length);
        }
        byte[] framed = frame(payload);
        lock.lock();
        try {
            if (failed != null) {
                throw new UncheckedIOException("log is unusable after a failed flush", failed);
            }
            if (closed) {
                throw new IllegalStateException("log is closed");
            }
            if (record.epoch() < highestEpoch) {
                throw new FencedException("log " + path.getFileName(), record.epoch(), highestEpoch);
            }
            pending.write(framed, 0, framed.length);
            end += framed.length;
            highestEpoch = record.epoch();
            return end;
        } finally {
            lock.unlock();
        }
    }

    /** Blocks until {@code lsn} is durable. Not interruptible; the caller's interrupt status is kept. */
    @Override
    public void awaitDurable(long lsn) {
        lock.lock();
        try {
            if (durable >= lsn) {
                return;
            }
            requested = Math.max(requested, lsn);
            work.signal();
            while (durable < lsn) {
                if (failed != null) {
                    throw new UncheckedIOException("log flush failed; commit outcome unknown", failed);
                }
                if (!flusher.isAlive()) {
                    throw new IllegalStateException("log is closed");
                }
                batchDone.awaitUninterruptibly();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Makes everything written so far durable. */
    @Override
    public void sync() {
        long last;
        lock.lock();
        try {
            last = end;
        } finally {
            lock.unlock();
        }
        awaitDurable(last);
    }

    /**
     * Reads every record. The scan runs on a short-lived private thread so that an interrupt on the
     * caller can never close the shared channel (startup recovery is the only user).
     */
    @Override
    public List<LogRecord> readAll() {
        sync(); // lazily written records must reach the file before it is scanned
        long limit;
        lock.lock();
        try {
            limit = durable;
        } finally {
            lock.unlock();
        }
        CompletableFuture<List<LogRecord>> result = new CompletableFuture<>();
        Thread.ofPlatform().daemon().name("isolate-log-reader").start(() -> {
            try {
                result.complete(scan(true, limit).records());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        try {
            return result.join(); // join() is not interruptible
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw new UncheckedIOException(io);
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(cause);
        }
    }

    @Override
    public long highestEpoch() {
        lock.lock();
        try {
            return highestEpoch;
        } finally {
            lock.unlock();
        }
    }

    /** Bytes removed from the tail when the file was opened (a torn write from a previous crash). */
    public long truncatedBytesOnOpen() {
        return truncatedBytes;
    }

    /** Number of {@code force()} calls so far. Appends per flush shows how well group commit batches. */
    public long flushCount() {
        return flushes.sum();
    }

    /** Flushes records still buffered (best effort), stops the flusher, then releases the file lock. */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            requested = Math.max(requested, end); // flush whatever is buffered before stopping
            closed = true;
            work.signal();
        } finally {
            lock.unlock();
        }
        boolean interrupted = false;
        while (flusher.isAlive()) {
            try {
                flusher.join();
            } catch (InterruptedException e) {
                interrupted = true; // finish closing; restore the flag afterwards
            }
        }
        try {
            if (fileLock.isValid()) {
                fileLock.release();
            }
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The only code that writes to or forces the channel after open. */
    private void flushLoop() {
        while (true) {
            byte[] batch;
            long batchStart;
            long batchEnd;
            lock.lock();
            try {
                while (requested <= durable && !closed) {
                    work.awaitUninterruptibly();
                }
                if (requested <= durable) { // closed and nothing left to flush
                    batchDone.signalAll();
                    return;
                }
                batch = pending.toByteArray();
                pending.reset();
                batchStart = pendingStart;
                batchEnd = end;
                pendingStart = end;
            } finally {
                lock.unlock();
            }
            IOException error = null;
            try { // outside the lock: writers keep filling the next batch meanwhile
                ByteBuffer buf = ByteBuffer.wrap(batch);
                long pos = batchStart;
                while (buf.hasRemaining()) {
                    pos += channel.write(buf, pos);
                }
                if (fsync) {
                    channel.force(false);
                    flushes.increment();
                }
            } catch (IOException e) {
                error = e;
            }
            lock.lock();
            try {
                if (error == null) {
                    durable = batchEnd;
                } else {
                    failed = error;
                }
                batchDone.signalAll();
            } finally {
                lock.unlock();
            }
            if (error != null) {
                return; // sticky failure: every caller now gets "outcome unknown"
            }
        }
    }

    // ------------------------------------------------------------------ scanning

    private record Scan(List<LogRecord> records, long validEnd, long highestEpoch) {
    }

    /**
     * Reads records from offset 0 up to {@code limit}.
     *
     * @param decode false during open: only checksums and epochs are needed, which skips full decoding
     */
    private Scan scan(boolean decode, long limit) throws IOException {
        List<LogRecord> records = new ArrayList<>();
        long pos = 0;
        long maxEpoch = 0;
        ByteBuffer header = ByteBuffer.allocate(HEADER);
        while (pos < limit) {
            if (pos + HEADER > limit) {
                break; // torn header at the tail
            }
            header.clear();
            readFully(header, pos);
            header.flip();
            int len = header.getInt();
            int expectedCrc = header.getInt();
            if (len <= 0 || len > LogCodec.MAX_RECORD_BYTES) {
                if (allZero(pos, limit)) {
                    break; // file was extended but data never landed: a torn tail
                }
                throw new LogCorruptedException("impossible record length " + len, pos);
            }
            long next = pos + HEADER + len;
            if (next > limit) {
                break; // torn payload at the tail
            }
            ByteBuffer payload = ByteBuffer.allocate(len);
            readFully(payload, pos + HEADER);
            CRC32C crc = new CRC32C();
            crc.update(payload.array());
            if ((int) crc.getValue() != expectedCrc) {
                if (next == limit) {
                    break; // damaged last record: never acknowledged
                }
                throw new LogCorruptedException("checksum mismatch", pos);
            }
            try {
                maxEpoch = Math.max(maxEpoch, LogCodec.epochOf(payload.array()));
                if (decode) {
                    records.add(LogCodec.decode(payload.array()));
                }
            } catch (IllegalArgumentException e) {
                throw new LogCorruptedException("valid checksum but undecodable record: " + e.getMessage(), pos);
            }
            pos = next;
        }
        return new Scan(records, pos, maxEpoch);
    }

    private boolean allZero(long from, long to) throws IOException {
        ByteBuffer chunk = ByteBuffer.allocate(64 * 1024);
        for (long pos = from; pos < to; ) {
            chunk.clear();
            chunk.limit((int) Math.min(chunk.capacity(), to - pos));
            int n = channel.read(chunk, pos);
            if (n <= 0) {
                return true;
            }
            for (int i = 0; i < n; i++) {
                if (chunk.get(i) != 0) {
                    return false;
                }
            }
            pos += n;
        }
        return true;
    }

    private void readFully(ByteBuffer buf, long pos) throws IOException {
        long at = pos;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, at);
            if (n < 0) {
                throw new IOException("unexpected end of log at " + at);
            }
            at += n;
        }
    }

    private static byte[] frame(byte[] payload) {
        CRC32C crc = new CRC32C();
        crc.update(payload);
        return ByteBuffer.allocate(HEADER + payload.length)
                .putInt(payload.length).putInt((int) crc.getValue()).put(payload).array();
    }

    private static FileLock lockExclusively(FileChannel ch) throws IOException {
        try {
            FileLock lock = ch.tryLock();
            if (lock == null) {
                throw new IllegalStateException("log is already open by another process");
            }
            return lock;
        } catch (OverlappingFileLockException e) {
            throw new IllegalStateException("log is already open by another handle in this JVM", e);
        }
    }

    private static void closeQuietly(FileChannel ch) {
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException ignored) {
                // already failing; the original exception matters more
            }
        }
    }

    /** A record exceeded {@link LogCodec#MAX_RECORD_BYTES}; nothing was written. */
    public static final class RecordTooLargeException extends IsolateException {
        private static final long serialVersionUID = 1L;

        RecordTooLargeException(int bytes) {
            super("log record of " + bytes + " bytes exceeds the limit of " + LogCodec.MAX_RECORD_BYTES);
        }
    }
}
