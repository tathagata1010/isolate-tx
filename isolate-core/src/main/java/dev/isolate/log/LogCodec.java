package dev.isolate.log;

import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.WriteIntent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Binary encoding of {@link LogRecord}s.
 *
 * <pre>
 * payload = type:u8 | txId:i64 | epoch:i64 | type-specific fields
 * string  = len:i32 (-1 = null) | UTF-8 bytes
 * </pre>
 * Hand-rolled instead of Java serialization: compact, stable across refactors, no deserialization gadgets.
 */
public final class LogCodec {
    /** Largest encoded record any log accepts. Shared by writers and readers so they always agree. */
    public static final int MAX_RECORD_BYTES = 16 * 1024 * 1024;

    /** Byte offset of the epoch inside an encoded record (after type:u8 and txId:i64). */
    private static final int EPOCH_OFFSET = 1 + 8;

    private static final byte EPOCH_STARTED = 1;
    private static final byte STEP_INTENT = 2;
    private static final byte COMMITTED = 3;
    private static final byte APPLIED = 4;
    private static final byte EFFECT_DELIVERED = 5;
    private static final byte ABORTED = 6;

    private LogCodec() {
    }

    public static byte[] encode(LogRecord record) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(128);
            DataOutputStream out = new DataOutputStream(bytes);
            switch (record) {
                case LogRecord.EpochStarted r -> {
                    header(out, EPOCH_STARTED, r);
                    writeString(out, r.nodeId());
                }
                case LogRecord.StepIntent r -> {
                    header(out, STEP_INTENT, r);
                    out.writeInt(r.seq());
                    writeString(out, r.step());
                    writeString(out, r.payload());
                }
                case LogRecord.Committed r -> {
                    header(out, COMMITTED, r);
                    out.writeLong(r.commitTs());
                    writeString(out, r.agentId());
                    out.writeInt(r.writes().size());
                    for (WriteIntent w : r.writes()) {
                        writeString(out, w.key().namespace());
                        writeString(out, w.key().id());
                        writeString(out, w.value());
                    }
                    out.writeInt(r.effects().size());
                    for (EffectIntent e : r.effects()) {
                        out.writeInt(e.seq());
                        writeString(out, e.name());
                        writeString(out, e.payload());
                    }
                }
                case LogRecord.Applied r -> header(out, APPLIED, r);
                case LogRecord.EffectDelivered r -> {
                    header(out, EFFECT_DELIVERED, r);
                    out.writeInt(r.seq());
                }
                case LogRecord.Aborted r -> {
                    header(out, ABORTED, r);
                    writeString(out, r.reason());
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Reads only the epoch of an encoded record, without decoding the rest (fast log scans). */
    public static long epochOf(byte[] payload) {
        if (payload.length < EPOCH_OFFSET + 8) {
            throw new IllegalArgumentException("record too short: " + payload.length + " bytes");
        }
        return java.nio.ByteBuffer.wrap(payload, EPOCH_OFFSET, 8).getLong();
    }

    public static LogRecord decode(byte[] payload) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
            byte type = in.readByte();
            long txId = in.readLong();
            long epoch = in.readLong();
            return switch (type) {
                case EPOCH_STARTED -> new LogRecord.EpochStarted(epoch, readString(in));
                case STEP_INTENT -> new LogRecord.StepIntent(txId, epoch, in.readInt(), readString(in), readString(in));
                case COMMITTED -> {
                    long commitTs = in.readLong();
                    String agentId = readString(in);
                    int nWrites = count(in);
                    List<WriteIntent> writes = new ArrayList<>(nWrites);
                    for (int i = 0; i < nWrites; i++) {
                        ResourceKey key = ResourceKey.of(readString(in), readString(in));
                        writes.add(new WriteIntent(key, readString(in)));
                    }
                    int nEffects = count(in);
                    List<EffectIntent> effects = new ArrayList<>(nEffects);
                    for (int i = 0; i < nEffects; i++) {
                        effects.add(new EffectIntent(in.readInt(), readString(in), readString(in)));
                    }
                    yield new LogRecord.Committed(txId, epoch, commitTs, agentId, writes, effects);
                }
                case APPLIED -> new LogRecord.Applied(txId, epoch);
                case EFFECT_DELIVERED -> new LogRecord.EffectDelivered(txId, epoch, in.readInt());
                case ABORTED -> new LogRecord.Aborted(txId, epoch, readString(in));
                default -> throw new IllegalArgumentException("unknown log record type " + type);
            };
        } catch (IOException e) {
            throw new IllegalArgumentException("undecodable log record: " + e.getMessage(), e);
        }
    }

    /** A collection size read from disk; bounded by the bytes left so corrupt input can't exhaust memory. */
    private static int count(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > in.available()) {
            throw new IOException("invalid element count " + n);
        }
        return n;
    }

    private static void header(DataOutputStream out, byte type, LogRecord r) throws IOException {
        out.writeByte(type);
        out.writeLong(r.txId());
        out.writeLong(r.epoch());
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        if (s == null) {
            out.writeInt(-1);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len == -1) {
            return null;
        }
        if (len < 0 || len > in.available()) { // never trust a length from disk: no huge allocations
            throw new IOException("invalid string length " + len);
        }
        byte[] b = in.readNBytes(len);
        if (b.length != len) {
            throw new IOException("truncated string");
        }
        return new String(b, StandardCharsets.UTF_8);
    }
}
