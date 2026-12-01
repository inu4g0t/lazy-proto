package io.lazyproto.core;

import io.lazyproto.wire.Utf8Slice;
import io.lazyproto.wire.WireFormat;
import io.lazyproto.wire.WireReader;
import io.lazyproto.wire.WireWriter;

import java.util.Arrays;
import java.util.function.IntPredicate;

/**
 * Reusable, zero-allocation-on-reuse lazy repeated field slots for generated Java Core messages.
 *
 * <p>All primitive slots preserve untouched wire chunks as {@link WireTape#FLAG_CLEAN_RAW} until mutated,
 * transparently decode both {@code packed} (WT=2, including split chunks) and {@code unpacked} wire records
 * per Protobuf specification, and re-encode canonically on mutation.
 */
public final class RepeatedScalarSlots {
    private RepeatedScalarSlots() {}

    public static final int KIND_INT32    = 0;
    public static final int KIND_UINT32   = 1;
    public static final int KIND_SINT32   = 2;
    public static final int KIND_FIXED32  = 3;
    public static final int KIND_SFIXED32 = 4;
    public static final int KIND_INT64    = 5;
    public static final int KIND_UINT64   = 6;
    public static final int KIND_SINT64   = 7;
    public static final int KIND_FIXED64  = 8;
    public static final int KIND_SFIXED64 = 9;
    public static final int KIND_FLOAT    = 10;
    public static final int KIND_DOUBLE   = 11;
    public static final int KIND_BOOL     = 12;

    public static int elementWireType(int kind) {
        return switch (kind) {
            case KIND_FIXED32, KIND_SFIXED32, KIND_FLOAT -> WireFormat.WIRETYPE_FIXED32;
            case KIND_FIXED64, KIND_SFIXED64, KIND_DOUBLE -> WireFormat.WIRETYPE_FIXED64;
            default -> WireFormat.WIRETYPE_VARINT;
        };
    }

    // ==================== Reusable Int / Enum Repeated Slot ====================

    public static final class IntSlot {
        private final IntPredicate closedEnumFilter;
        private final boolean preserveUnknownClosedEnums;
        private int[] chunkTapeIdx = new int[4];
        private int chunkCount;
        private int[] values = new int[8];
        private int count;
        private int[] unknownValues;
        private int unknownCount;
        private boolean hadDroppedClosedEnums;
        private boolean decoded;
        private boolean dirty;

        public IntSlot() {
            this(null, true);
        }

        public IntSlot(IntPredicate closedEnumFilter, boolean preserveUnknownClosedEnums) {
            this.closedEnumFilter = closedEnumFilter;
            this.preserveUnknownClosedEnums = preserveUnknownClosedEnums;
        }

        public void reset() {
            chunkCount = 0;
            count = 0;
            unknownCount = 0;
            hadDroppedClosedEnums = false;
            decoded = false;
            dirty = false;
        }

        public void recordChunk(int tapeIdx) {
            if (chunkCount == chunkTapeIdx.length) {
                chunkTapeIdx = Arrays.copyOf(chunkTapeIdx, chunkTapeIdx.length << 1);
            }
            chunkTapeIdx[chunkCount++] = tapeIdx;
        }

        public int chunkCount() { return chunkCount; }
        public boolean isDirty() { return dirty; }

        public int count(WireTape tape, int kind) {
            ensureDecoded(tape, kind);
            return count;
        }

        public int get(WireTape tape, int kind, int index) {
            ensureDecoded(tape, kind);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            return values[index];
        }

        public boolean set(WireTape tape, int kind, int index, int value) {
            ensureDecoded(tape, kind);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            values[index] = value;
            return markDirty(tape);
        }

        public boolean add(WireTape tape, int kind, int value) {
            ensureDecoded(tape, kind);
            appendValue(value);
            return markDirty(tape);
        }

        public boolean clear(WireTape tape) {
            if (closedEnumFilter != null && preserveUnknownClosedEnums && chunkCount > 0) {
                ensureDecoded(tape, KIND_INT32);
                count = 0;
                dirty = true;
                if (unknownCount > 0) {
                    for (int i = 0; i < chunkCount - 1; i++) {
                        tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_SHADOWED);
                    }
                    tape.setFlags(chunkTapeIdx[chunkCount - 1], WireTape.FLAG_DIRTY_VAR_SIZE);
                    return true; // had wire chunks -> keep splice path to emit preserved unknowns
                }
                for (int i = 0; i < chunkCount; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_DELETED);
                }
                return true; // had wire chunks -> deleted
            }
            count = 0;
            unknownCount = 0;
            hadDroppedClosedEnums = false;
            decoded = true;
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_DELETED);
                }
                return true; // had wire chunks -> deleted
            }
            return false;
        }

        /**
         * For {@code unknown_fields=drop} on proto2 repeated closed enums: decodes wire chunks and,
         * if any undeclared enum values were filtered out, marks raw chunks dirty/deleted so
         * serialization re-emits only declared values instead of passing through original bytes.
         */
        public boolean stripUnknownClosedEnums(WireTape tape) {
            if (closedEnumFilter == null || chunkCount == 0 || dirty) return false;
            ensureDecoded(tape, KIND_INT32);
            if (!hadDroppedClosedEnums) return false;
            markDirty(tape);
            return true;
        }

        private boolean markDirty(WireTape tape) {
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount - 1; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_SHADOWED);
                }
                boolean hasOutput = count > 0 || (unknownCount > 0 && preserveUnknownClosedEnums);
                tape.setFlags(chunkTapeIdx[chunkCount - 1],
                        hasOutput ? WireTape.FLAG_DIRTY_VAR_SIZE : WireTape.FLAG_DELETED);
                return false; // written in-place in tape
            }
            return true; // needs appendedMask
        }

        public void ensureDecoded(WireTape tape, int kind) {
            if (decoded) return;
            count = 0;
            unknownCount = 0;
            hadDroppedClosedEnums = false;
            byte[] b = tape.buf;
            try {
                for (int c = 0; c < chunkCount; c++) {
                    int idx = chunkTapeIdx[c];
                    int wt = tape.wireType(idx);
                    int off = tape.valueOffset(idx);
                    int end = tape.recordEnd(idx);
                    if (wt == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        if (kind == KIND_FIXED32 || kind == KIND_SFIXED32) {
                            int len = end - off;
                            if ((len & 3) != 0) throw new IllegalArgumentException("Truncated packed fixed32");
                            ensureValCap(count + (len >>> 2));
                            for (int p = off; p < end; p += 4) {
                                values[count++] = WireReader.readFixed32At(b, p);
                            }
                        } else {
                            int p = off;
                            while (p < end) {
                                int next = WireReader.skipVarintSWAR(b, p, end);
                                int v = (kind == KIND_SINT32)
                                        ? WireReader.readZigZag32At(b, p)
                                        : WireReader.readVarint32At(b, p);
                                appendDecodedValue(v);
                                p = next;
                            }
                        }
                    } else {
                        int v = switch (kind) {
                            case KIND_FIXED32, KIND_SFIXED32 -> WireReader.readFixed32At(b, off);
                            case KIND_SINT32 -> WireReader.readZigZag32At(b, off);
                            default -> WireReader.readVarint32At(b, off);
                        };
                        appendDecodedValue(v);
                    }
                }
                decoded = true;
            } catch (RuntimeException e) {
                count = 0;
                unknownCount = 0;
                hadDroppedClosedEnums = false;
                decoded = false;
                throw e;
            }
        }

        private void appendDecodedValue(int v) {
            if (closedEnumFilter != null && !closedEnumFilter.test(v)) {
                hadDroppedClosedEnums = true;
                if (preserveUnknownClosedEnums) {
                    if (unknownValues == null) unknownValues = new int[4];
                    else if (unknownCount == unknownValues.length) unknownValues = Arrays.copyOf(unknownValues, unknownValues.length << 1);
                    unknownValues[unknownCount++] = v;
                }
                return;
            }
            appendValue(v);
        }

        public int computeSerializedSize(int tagSize, boolean packed, int kind) {
            int sz = 0;
            if (count > 0) {
                int payload = computePayloadSize(kind);
                sz += packed ? (tagSize + WireWriter.uint32Size(payload) + payload) : (count * tagSize + payload);
            }
            if (unknownCount > 0 && preserveUnknownClosedEnums) {
                for (int i = 0; i < unknownCount; i++) {
                    sz += tagSize + WireWriter.varint32Size(unknownValues[i]);
                }
            }
            return sz;
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed, int kind) {
            if (count > 0) {
                if (packed) {
                    int payload = computePayloadSize(kind);
                    w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                    w.writeUInt32(payload);
                    for (int i = 0; i < count; i++) {
                        writeElement(w, kind, values[i]);
                    }
                } else {
                    int wt = elementWireType(kind);
                    for (int i = 0; i < count; i++) {
                        w.writeTag(fieldNumber, wt);
                        writeElement(w, kind, values[i]);
                    }
                }
            }
            if (unknownCount > 0 && preserveUnknownClosedEnums) {
                for (int i = 0; i < unknownCount; i++) {
                    w.writeTag(fieldNumber, WireFormat.WIRETYPE_VARINT);
                    w.writeVarint32(unknownValues[i]);
                }
            }
        }

        private int computePayloadSize(int kind) {
            if (kind == KIND_FIXED32 || kind == KIND_SFIXED32) {
                return count << 2;
            }
            int sz = 0;
            if (kind == KIND_SINT32) {
                for (int i = 0; i < count; i++) sz += WireWriter.zigzag32Size(values[i]);
            } else if (kind == KIND_UINT32) {
                for (int i = 0; i < count; i++) sz += WireWriter.uint32Size(values[i]);
            } else {
                for (int i = 0; i < count; i++) sz += WireWriter.varint32Size(values[i]);
            }
            return sz;
        }

        private static void writeElement(WireWriter w, int kind, int v) {
            switch (kind) {
                case KIND_FIXED32, KIND_SFIXED32 -> w.writeFixed32(v);
                case KIND_SINT32 -> w.writeZigZag32(v);
                case KIND_UINT32 -> w.writeUInt32(v);
                default -> w.writeVarint32(v);
            }
        }

        private void appendValue(int v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }

        private void ensureValCap(int needed) {
            if (needed > values.length) {
                values = Arrays.copyOf(values, Math.max(needed, values.length << 1));
            }
        }
    }

    // ==================== Reusable Long Repeated Slot ====================

    public static final class LongSlot {
        private int[] chunkTapeIdx = new int[4];
        private int chunkCount;
        private long[] values = new long[8];
        private int count;
        private boolean decoded;
        private boolean dirty;

        public void reset() {
            chunkCount = 0;
            count = 0;
            decoded = false;
            dirty = false;
        }

        public void recordChunk(int tapeIdx) {
            if (chunkCount == chunkTapeIdx.length) {
                chunkTapeIdx = Arrays.copyOf(chunkTapeIdx, chunkTapeIdx.length << 1);
            }
            chunkTapeIdx[chunkCount++] = tapeIdx;
        }

        public int chunkCount() { return chunkCount; }
        public boolean isDirty() { return dirty; }

        public int count(WireTape tape, int kind) {
            ensureDecoded(tape, kind);
            return count;
        }

        public long get(WireTape tape, int kind, int index) {
            ensureDecoded(tape, kind);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            return values[index];
        }

        public boolean set(WireTape tape, int kind, int index, long value) {
            ensureDecoded(tape, kind);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            values[index] = value;
            return markDirty(tape);
        }

        public boolean add(WireTape tape, int kind, long value) {
            ensureDecoded(tape, kind);
            appendValue(value);
            return markDirty(tape);
        }

        public boolean clear(WireTape tape) {
            count = 0;
            decoded = true;
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_DELETED);
                }
                return true;
            }
            return false;
        }

        private boolean markDirty(WireTape tape) {
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount - 1; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_SHADOWED);
                }
                tape.setFlags(chunkTapeIdx[chunkCount - 1],
                        count == 0 ? WireTape.FLAG_DELETED : WireTape.FLAG_DIRTY_VAR_SIZE);
                return false;
            }
            return true;
        }

        public void ensureDecoded(WireTape tape, int kind) {
            if (decoded) return;
            count = 0;
            byte[] b = tape.buf;
            try {
                for (int c = 0; c < chunkCount; c++) {
                    int idx = chunkTapeIdx[c];
                    int wt = tape.wireType(idx);
                    int off = tape.valueOffset(idx);
                    int end = tape.recordEnd(idx);
                    if (wt == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        if (kind == KIND_FIXED64 || kind == KIND_SFIXED64) {
                            int len = end - off;
                            if ((len & 7) != 0) throw new IllegalArgumentException("Truncated packed fixed64");
                            ensureValCap(count + (len >>> 3));
                            for (int p = off; p < end; p += 8) {
                                values[count++] = WireReader.readFixed64At(b, p);
                            }
                        } else {
                            int p = off;
                            while (p < end) {
                                int next = WireReader.skipVarintSWAR(b, p, end);
                                long v = (kind == KIND_SINT64)
                                        ? WireReader.readZigZag64At(b, p)
                                        : WireReader.readVarint64At(b, p);
                                appendValue(v);
                                p = next;
                            }
                        }
                    } else {
                        long v = switch (kind) {
                            case KIND_FIXED64, KIND_SFIXED64 -> WireReader.readFixed64At(b, off);
                            case KIND_SINT64 -> WireReader.readZigZag64At(b, off);
                            default -> WireReader.readVarint64At(b, off);
                        };
                        appendValue(v);
                    }
                }
                decoded = true;
            } catch (RuntimeException e) {
                count = 0;
                decoded = false;
                throw e;
            }
        }

        public int computeSerializedSize(int tagSize, boolean packed, int kind) {
            if (count == 0) return 0;
            int payload = computePayloadSize(kind);
            if (packed) {
                return tagSize + WireWriter.uint32Size(payload) + payload;
            }
            return count * tagSize + payload;
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed, int kind) {
            if (count == 0) return;
            if (packed) {
                int payload = computePayloadSize(kind);
                w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                w.writeUInt32(payload);
                for (int i = 0; i < count; i++) {
                    writeElement(w, kind, values[i]);
                }
            } else {
                int wt = elementWireType(kind);
                for (int i = 0; i < count; i++) {
                    w.writeTag(fieldNumber, wt);
                    writeElement(w, kind, values[i]);
                }
            }
        }

        private int computePayloadSize(int kind) {
            if (kind == KIND_FIXED64 || kind == KIND_SFIXED64) {
                return count << 3;
            }
            int sz = 0;
            if (kind == KIND_SINT64) {
                for (int i = 0; i < count; i++) sz += WireWriter.zigzag64Size(values[i]);
            } else {
                for (int i = 0; i < count; i++) sz += WireWriter.varint64Size(values[i]);
            }
            return sz;
        }

        private static void writeElement(WireWriter w, int kind, long v) {
            switch (kind) {
                case KIND_FIXED64, KIND_SFIXED64 -> w.writeFixed64(v);
                case KIND_SINT64 -> w.writeZigZag64(v);
                default -> w.writeVarint64(v);
            }
        }

        private void appendValue(long v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }

        private void ensureValCap(int needed) {
            if (needed > values.length) {
                values = Arrays.copyOf(values, Math.max(needed, values.length << 1));
            }
        }
    }

    // ==================== Reusable Float Repeated Slot ====================

    public static final class FloatSlot {
        private int[] chunkTapeIdx = new int[4];
        private int chunkCount;
        private float[] values = new float[8];
        private int count;
        private boolean decoded;
        private boolean dirty;

        public void reset() {
            chunkCount = 0;
            count = 0;
            decoded = false;
            dirty = false;
        }

        public void recordChunk(int tapeIdx) {
            if (chunkCount == chunkTapeIdx.length) {
                chunkTapeIdx = Arrays.copyOf(chunkTapeIdx, chunkTapeIdx.length << 1);
            }
            chunkTapeIdx[chunkCount++] = tapeIdx;
        }

        public int chunkCount() { return chunkCount; }
        public boolean isDirty() { return dirty; }

        public int count(WireTape tape) {
            ensureDecoded(tape);
            return count;
        }

        public float get(WireTape tape, int index) {
            ensureDecoded(tape);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            return values[index];
        }

        public boolean set(WireTape tape, int index, float value) {
            ensureDecoded(tape);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            values[index] = value;
            return markDirty(tape);
        }

        public boolean add(WireTape tape, float value) {
            ensureDecoded(tape);
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = value;
            return markDirty(tape);
        }

        public boolean clear(WireTape tape) {
            count = 0;
            decoded = true;
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_DELETED);
                }
                return true;
            }
            return false;
        }

        private boolean markDirty(WireTape tape) {
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount - 1; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_SHADOWED);
                }
                tape.setFlags(chunkTapeIdx[chunkCount - 1],
                        count == 0 ? WireTape.FLAG_DELETED : WireTape.FLAG_DIRTY_VAR_SIZE);
                return false;
            }
            return true;
        }

        public void ensureDecoded(WireTape tape) {
            if (decoded) return;
            count = 0;
            byte[] b = tape.buf;
            try {
                for (int c = 0; c < chunkCount; c++) {
                    int idx = chunkTapeIdx[c];
                    int off = tape.valueOffset(idx);
                    int end = tape.recordEnd(idx);
                    if (tape.wireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        int len = end - off;
                        if ((len & 3) != 0) throw new IllegalArgumentException("Truncated packed float");
                        int needed = count + (len >>> 2);
                        if (needed > values.length) values = Arrays.copyOf(values, Math.max(needed, values.length << 1));
                        for (int p = off; p < end; p += 4) {
                            values[count++] = WireReader.readFloatAt(b, p);
                        }
                    } else {
                        if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
                        values[count++] = WireReader.readFloatAt(b, off);
                    }
                }
                decoded = true;
            } catch (RuntimeException e) {
                count = 0;
                decoded = false;
                throw e;
            }
        }

        public int computeSerializedSize(int tagSize, boolean packed) {
            if (count == 0) return 0;
            int payload = count << 2;
            return packed ? tagSize + WireWriter.uint32Size(payload) + payload : count * tagSize + payload;
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed) {
            if (count == 0) return;
            if (packed) {
                w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                w.writeUInt32(count << 2);
                for (int i = 0; i < count; i++) w.writeFloat(values[i]);
            } else {
                for (int i = 0; i < count; i++) {
                    w.writeTag(fieldNumber, WireFormat.WIRETYPE_FIXED32);
                    w.writeFloat(values[i]);
                }
            }
        }
    }

    // ==================== Reusable Double Repeated Slot ====================

    public static final class DoubleSlot {
        private int[] chunkTapeIdx = new int[4];
        private int chunkCount;
        private double[] values = new double[8];
        private int count;
        private boolean decoded;
        private boolean dirty;

        public void reset() {
            chunkCount = 0;
            count = 0;
            decoded = false;
            dirty = false;
        }

        public void recordChunk(int tapeIdx) {
            if (chunkCount == chunkTapeIdx.length) {
                chunkTapeIdx = Arrays.copyOf(chunkTapeIdx, chunkTapeIdx.length << 1);
            }
            chunkTapeIdx[chunkCount++] = tapeIdx;
        }

        public int chunkCount() { return chunkCount; }
        public boolean isDirty() { return dirty; }

        public int count(WireTape tape) {
            ensureDecoded(tape);
            return count;
        }

        public double get(WireTape tape, int index) {
            ensureDecoded(tape);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            return values[index];
        }

        public boolean set(WireTape tape, int index, double value) {
            ensureDecoded(tape);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            values[index] = value;
            return markDirty(tape);
        }

        public boolean add(WireTape tape, double value) {
            ensureDecoded(tape);
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = value;
            return markDirty(tape);
        }

        public boolean clear(WireTape tape) {
            count = 0;
            decoded = true;
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_DELETED);
                }
                return true;
            }
            return false;
        }

        private boolean markDirty(WireTape tape) {
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount - 1; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_SHADOWED);
                }
                tape.setFlags(chunkTapeIdx[chunkCount - 1],
                        count == 0 ? WireTape.FLAG_DELETED : WireTape.FLAG_DIRTY_VAR_SIZE);
                return false;
            }
            return true;
        }

        public void ensureDecoded(WireTape tape) {
            if (decoded) return;
            count = 0;
            byte[] b = tape.buf;
            try {
                for (int c = 0; c < chunkCount; c++) {
                    int idx = chunkTapeIdx[c];
                    int off = tape.valueOffset(idx);
                    int end = tape.recordEnd(idx);
                    if (tape.wireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        int len = end - off;
                        if ((len & 7) != 0) throw new IllegalArgumentException("Truncated packed double");
                        int needed = count + (len >>> 3);
                        if (needed > values.length) values = Arrays.copyOf(values, Math.max(needed, values.length << 1));
                        for (int p = off; p < end; p += 8) {
                            values[count++] = WireReader.readDoubleAt(b, p);
                        }
                    } else {
                        if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
                        values[count++] = WireReader.readDoubleAt(b, off);
                    }
                }
                decoded = true;
            } catch (RuntimeException e) {
                count = 0;
                decoded = false;
                throw e;
            }
        }

        public int computeSerializedSize(int tagSize, boolean packed) {
            if (count == 0) return 0;
            int payload = count << 3;
            return packed ? tagSize + WireWriter.uint32Size(payload) + payload : count * tagSize + payload;
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed) {
            if (count == 0) return;
            if (packed) {
                w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                w.writeUInt32(count << 3);
                for (int i = 0; i < count; i++) w.writeDouble(values[i]);
            } else {
                for (int i = 0; i < count; i++) {
                    w.writeTag(fieldNumber, WireFormat.WIRETYPE_FIXED64);
                    w.writeDouble(values[i]);
                }
            }
        }
    }

    // ==================== Reusable Bool Repeated Slot ====================

    public static final class BoolSlot {
        private int[] chunkTapeIdx = new int[4];
        private int chunkCount;
        private boolean[] values = new boolean[8];
        private int count;
        private boolean decoded;
        private boolean dirty;

        public void reset() {
            chunkCount = 0;
            count = 0;
            decoded = false;
            dirty = false;
        }

        public void recordChunk(int tapeIdx) {
            if (chunkCount == chunkTapeIdx.length) {
                chunkTapeIdx = Arrays.copyOf(chunkTapeIdx, chunkTapeIdx.length << 1);
            }
            chunkTapeIdx[chunkCount++] = tapeIdx;
        }

        public int chunkCount() { return chunkCount; }
        public boolean isDirty() { return dirty; }

        public int count(WireTape tape) {
            ensureDecoded(tape);
            return count;
        }

        public boolean get(WireTape tape, int index) {
            ensureDecoded(tape);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            return values[index];
        }

        public boolean set(WireTape tape, int index, boolean value) {
            ensureDecoded(tape);
            if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Index " + index + ", size " + count);
            values[index] = value;
            return markDirty(tape);
        }

        public boolean add(WireTape tape, boolean value) {
            ensureDecoded(tape);
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = value;
            return markDirty(tape);
        }

        public boolean clear(WireTape tape) {
            count = 0;
            decoded = true;
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_DELETED);
                }
                return true;
            }
            return false;
        }

        private boolean markDirty(WireTape tape) {
            dirty = true;
            if (chunkCount > 0) {
                for (int i = 0; i < chunkCount - 1; i++) {
                    tape.setFlags(chunkTapeIdx[i], WireTape.FLAG_SHADOWED);
                }
                tape.setFlags(chunkTapeIdx[chunkCount - 1],
                        count == 0 ? WireTape.FLAG_DELETED : WireTape.FLAG_DIRTY_VAR_SIZE);
                return false;
            }
            return true;
        }

        public void ensureDecoded(WireTape tape) {
            if (decoded) return;
            count = 0;
            byte[] b = tape.buf;
            try {
                for (int c = 0; c < chunkCount; c++) {
                    int idx = chunkTapeIdx[c];
                    int off = tape.valueOffset(idx);
                    int end = tape.recordEnd(idx);
                    if (tape.wireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                        int p = off;
                        while (p < end) {
                            int next = WireReader.skipVarintSWAR(b, p, end);
                            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
                            values[count++] = WireReader.readBoolAt(b, p);
                            p = next;
                        }
                    } else {
                        if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
                        values[count++] = WireReader.readBoolAt(b, off);
                    }
                }
                decoded = true;
            } catch (RuntimeException e) {
                count = 0;
                decoded = false;
                throw e;
            }
        }

        public int computeSerializedSize(int tagSize, boolean packed) {
            if (count == 0) return 0;
            return packed ? tagSize + WireWriter.uint32Size(count) + count : count * (tagSize + 1);
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed) {
            if (count == 0) return;
            if (packed) {
                w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                w.writeUInt32(count);
                for (int i = 0; i < count; i++) w.writeBool(values[i]);
            } else {
                for (int i = 0; i < count; i++) {
                    w.writeTag(fieldNumber, WireFormat.WIRETYPE_VARINT);
                    w.writeBool(values[i]);
                }
            }
        }
    }

    // ==================== Reusable Repeated String / Bytes Slot (Sparse Per-Item Dirty + FP1) ====================

    public static final class BytesSlot {
        public static final int STATE_CLEAN     = 0;
        public static final int STATE_SAME_SIZE = 1;
        public static final int STATE_VAR_SIZE  = 2;

        private int[] itemTapeIdx = new int[8];
        private int itemCount;
        private boolean cleared;

        private long[] dirtyHandles = new long[8];
        private byte[] dirtyStates = new byte[8]; // 0=clean, 1=sameSize, 2=varSize
        private int sameSizeCount;
        private int varSizeCount;

        private long[] appendedHandles = new long[8];
        private int appendedCount;

        private final Utf8Slice reusableSlice = new Utf8Slice();

        public void reset() {
            if (itemCount > 0) {
                int lim = Math.min(itemCount, dirtyStates.length);
                Arrays.fill(dirtyStates, 0, lim, (byte) 0);
            }
            itemCount = 0;
            cleared = false;
            sameSizeCount = 0;
            varSizeCount = 0;
            appendedCount = 0;
        }

        /** Records a scanned wire item and returns its ordinal (for O(1) WireTape auxIndex). */
        public int recordItem(int tapeIdx) {
            int ord = itemCount;
            if (ord == itemTapeIdx.length) {
                itemTapeIdx = Arrays.copyOf(itemTapeIdx, itemTapeIdx.length << 1);
            }
            itemTapeIdx[ord] = tapeIdx;
            itemCount = ord + 1;
            return ord;
        }

        public int count() {
            return (cleared ? 0 : itemCount) + appendedCount;
        }

        public boolean hasSameSizeOnly() {
            return !cleared && appendedCount == 0 && varSizeCount == 0 && sameSizeCount > 0;
        }

        public boolean hasVarSizeOrAppended() {
            return cleared || appendedCount > 0 || varSizeCount > 0;
        }

        public boolean hasAppended() {
            return appendedCount > 0;
        }

        public Utf8Slice getSlice(WireTape tape, ScratchUtf8Arena arena, int index) {
            int baseCount = cleared ? 0 : itemCount;
            if (index < 0 || index >= baseCount + appendedCount) {
                throw new IndexOutOfBoundsException("Index " + index + ", size " + (baseCount + appendedCount));
            }
            if (index >= baseCount) {
                long h = appendedHandles[index - baseCount];
                return reusableSlice.wrap(arena.buffer(), ScratchUtf8Arena.unpackOffset(h), ScratchUtf8Arena.unpackLength(h));
            }
            if (index < dirtyStates.length && dirtyStates[index] != STATE_CLEAN) {
                long h = dirtyHandles[index];
                return reusableSlice.wrap(arena.buffer(), ScratchUtf8Arena.unpackOffset(h), ScratchUtf8Arena.unpackLength(h));
            }
            int tIdx = itemTapeIdx[index];
            return reusableSlice.wrap(tape.buf, tape.valueOffset(tIdx), tape.valueLength(tIdx));
        }

        public String getString(WireTape tape, ScratchUtf8Arena arena, int index) {
            Utf8Slice s = getSlice(tape, arena, index);
            return WireReader.readStringAt(s.array(), s.offset(), s.byteLength());
        }

        public byte[] getBytesCopy(WireTape tape, ScratchUtf8Arena arena, int index) {
            Utf8Slice s = getSlice(tape, arena, index);
            if (s.byteLength() == 0) return WireTape.EMPTY_BYTES;
            return Arrays.copyOfRange(s.array(), s.offset(), s.offset() + s.byteLength());
        }

        public void setHandle(WireTape tape, int index, long arenaHandle) {
            int baseCount = cleared ? 0 : itemCount;
            if (index < 0 || index >= baseCount + appendedCount) {
                throw new IndexOutOfBoundsException("Index " + index + ", size " + (baseCount + appendedCount));
            }
            if (index >= baseCount) {
                appendedHandles[index - baseCount] = arenaHandle;
                return;
            }
            if (index >= dirtyStates.length) {
                int newCap = Math.max(index + 1, dirtyStates.length << 1);
                dirtyStates = Arrays.copyOf(dirtyStates, newCap);
                dirtyHandles = Arrays.copyOf(dirtyHandles, newCap);
            }
            byte oldState = dirtyStates[index];
            if (oldState == STATE_SAME_SIZE) sameSizeCount--;
            else if (oldState == STATE_VAR_SIZE) varSizeCount--;

            dirtyHandles[index] = arenaHandle;
            int tIdx = itemTapeIdx[index];
            int newLen = ScratchUtf8Arena.unpackLength(arenaHandle);
            if (tape.valueLength(tIdx) == newLen) {
                dirtyStates[index] = STATE_SAME_SIZE;
                sameSizeCount++;
                tape.setFlags(tIdx, WireTape.FLAG_DIRTY_SAME_SIZE);
            } else {
                dirtyStates[index] = STATE_VAR_SIZE;
                varSizeCount++;
                tape.setFlags(tIdx, WireTape.FLAG_DIRTY_VAR_SIZE);
            }
        }

        public void addHandle(long arenaHandle) {
            if (appendedCount == appendedHandles.length) {
                appendedHandles = Arrays.copyOf(appendedHandles, appendedHandles.length << 1);
            }
            appendedHandles[appendedCount++] = arenaHandle;
        }

        public boolean clear(WireTape tape) {
            boolean hadWire = !cleared && itemCount > 0;
            if (hadWire) {
                for (int i = 0; i < itemCount; i++) {
                    tape.setFlags(itemTapeIdx[i], WireTape.FLAG_DELETED);
                }
                int lim = Math.min(itemCount, dirtyStates.length);
                Arrays.fill(dirtyStates, 0, lim, (byte) 0);
            }
            cleared = true;
            sameSizeCount = 0;
            varSizeCount = 0;
            appendedCount = 0;
            return hadWire;
        }

        public void applyInPlacePatches(WireTape tape, ScratchUtf8Arena arena, byte[] target, int baseOffset) {
            if (cleared || sameSizeCount == 0) return;
            byte[] ab = arena.buffer();
            int lim = Math.min(itemCount, dirtyStates.length);
            for (int i = 0; i < lim; i++) {
                if (dirtyStates[i] == STATE_SAME_SIZE) {
                    int tIdx = itemTapeIdx[i];
                    long h = dirtyHandles[i];
                    WireWriter.patchBytesAt(target, tape.valueOffset(tIdx) - baseOffset,
                            ab, ScratchUtf8Arena.unpackOffset(h), ScratchUtf8Arena.unpackLength(h));
                }
            }
        }

        public void writeDirtyOrdinal(int ordinal, int fieldNumber, ScratchUtf8Arena arena, WireWriter writer) {
            long h = dirtyHandles[ordinal];
            writer.writeLengthDelimitedBytes(fieldNumber, arena.buffer(),
                    ScratchUtf8Arena.unpackOffset(h), ScratchUtf8Arena.unpackLength(h));
        }

        public void writeAppended(int fieldNumber, ScratchUtf8Arena arena, WireWriter writer) {
            byte[] ab = arena.buffer();
            for (int i = 0; i < appendedCount; i++) {
                long h = appendedHandles[i];
                writer.writeLengthDelimitedBytes(fieldNumber, ab,
                        ScratchUtf8Arena.unpackOffset(h), ScratchUtf8Arena.unpackLength(h));
            }
        }

        public int maxExtraSerializedSize(int tagSize) {
            int sz = 0;
            if (!cleared && varSizeCount > 0) {
                int lim = Math.min(itemCount, dirtyStates.length);
                for (int i = 0; i < lim; i++) {
                    if (dirtyStates[i] == STATE_VAR_SIZE) {
                        int len = ScratchUtf8Arena.unpackLength(dirtyHandles[i]);
                        sz += tagSize + WireWriter.uint32Size(len) + len;
                    }
                }
            }
            for (int i = 0; i < appendedCount; i++) {
                int len = ScratchUtf8Arena.unpackLength(appendedHandles[i]);
                sz += tagSize + WireWriter.uint32Size(len) + len;
            }
            return sz;
        }
    }
}
