package io.lazyproto.runtime;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import io.lazyproto.wire.Utf8Slice;
import io.lazyproto.wire.WireFormat;
import io.lazyproto.wire.WireReader;
import io.lazyproto.wire.WireWriter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Reusable Architecture v3 Copy-on-Write (COW) overlay primitives for generated
 * {@code lazy-proto-compat} ({@code Message} / {@code Builder}) classes.
 *
 * <p>Every slot supports O(1) {@code freeze()} on {@code build()} and lazy structural COW
 * via {@code copyMutable()} so built snapshots remain 100% immutable across concurrent readers
 * and subsequent builder mutations.
 */
public final class CompatOverlaySlots {
    private CompatOverlaySlots() {}

    /**
     * Stateless cursor bridge allowing any generated {@code Builder} to bind to a parent
     * {@code Builder} (singular field or repeated index) with full Copy-on-Write isolation.
     */
    public interface BoundParent<B extends ImmutableWireBase, O extends WireOverlay> {
        B resolveBase();
        O resolveOverlay();
        O ensureMutableOverlay();
        void onMutated();
        void replaceWith(B newBase, O newOverlay);
        void clearBound();
    }

    // =========================================================================
    // 1. Singular Submessage COW Slot (4-State: INHERIT / DELETED / PATCHED / REPLACED)
    // =========================================================================

    public static final class SingularSubSlot<
            M extends AbstractLazyMessage<M, B, O>,
            B extends ImmutableWireBase,
            O extends WireOverlay> {

        public static final int STATE_INHERIT  = 0;
        public static final int STATE_DELETED  = 1;
        public static final int STATE_PATCHED  = 2;
        public static final int STATE_REPLACED = 3;

        public int state = STATE_INHERIT;
        public B subBase;
        public O subOverlay;
        public boolean frozen;

        public void reset() {
            if (frozen) throw new IllegalStateException("Cannot reset frozen SingularSubSlot");
            state = STATE_INHERIT;
            subBase = null;
            subOverlay = null;
        }

        public void freeze() {
            if (!frozen) {
                frozen = true;
                if (subBase != null) subBase.freeze();
                if (subOverlay != null) subOverlay.freeze();
            }
        }

        public SingularSubSlot<M, B, O> copyMutable() {
            SingularSubSlot<M, B, O> c = new SingularSubSlot<>();
            c.state = this.state;
            c.subBase = this.subBase;
            c.subOverlay = this.subOverlay;
            // subBase & subOverlay stay frozen until child mutator COW-copies subOverlay
            return c;
        }

        public boolean isOverridden() {
            return state != STATE_INHERIT;
        }

        public boolean isDeleted() {
            return state == STATE_DELETED;
        }

        public boolean isPresent() {
            return state == STATE_PATCHED || state == STATE_REPLACED;
        }

        public boolean isSameSizeDirtyOnly(
                ImmutableWireBase parentBase,
                int parentSegCount,
                int parentTapeIdx,
                WireMergeEngine.Adapter<B, O> childAdapter) {
            if (state != STATE_PATCHED || parentSegCount != 1 || parentBase.isMultiSegment()) {
                return false;
            }
            if (subBase == null || subOverlay == null) return false;
            if (!ImmutableWireBase.isSubSliceOf(subBase, parentBase, parentTapeIdx)) return false;
            return childAdapter.isSameSizeDirtyOnly(subBase, subOverlay);
        }

        public int computeEncodedSize(int tagSize, WireMergeEngine.Adapter<B, O> childAdapter) {
            int bodySize = WireMergeEngine.getSerializedSize(subBase, subOverlay, childAdapter);
            return tagSize + WireWriter.uint32Size(bodySize) + bodySize;
        }

        public void writeEncoded(int fieldNumber, WireWriter writer, WireMergeEngine.Adapter<B, O> childAdapter) {
            int bodySize = WireMergeEngine.getSerializedSize(subBase, subOverlay, childAdapter);
            writer.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
            writer.writeUInt32(bodySize);
            WireMergeEngine.writeSplicedTo(subBase, subOverlay, childAdapter, writer);
        }

        public void applyInPlacePatches(byte[] target, int baseOffset, WireMergeEngine.Adapter<B, O> childAdapter) {
            if (state == STATE_PATCHED && subBase != null && subOverlay != null) {
                childAdapter.applyInPlacePatches(subBase, subOverlay, target, baseOffset);
            }
        }
    }

    // =========================================================================
    // 2. Repeated Submessage / MapEntry COW Slot
    // =========================================================================

    public static final class RepeatedSubSlot<
            M extends AbstractLazyMessage<M, B, O>,
            B extends ImmutableWireBase,
            O extends WireOverlay> {

        public boolean cleared;
        private Object[] dirtyByWireOrd; // SingularSubSlot<M, B, O> per wire ordinal
        private int dirtyLimit;
        private ArrayList<SingularSubSlot<M, B, O>> appended;
        public boolean frozen;

        public void reset() {
            if (frozen) throw new IllegalStateException("Cannot reset frozen RepeatedSubSlot");
            cleared = false;
            if (dirtyByWireOrd != null && dirtyLimit > 0) {
                Arrays.fill(dirtyByWireOrd, 0, dirtyLimit, null);
            }
            dirtyLimit = 0;
            if (appended != null) appended.clear();
        }

        @SuppressWarnings("unchecked")
        public void freeze() {
            if (!frozen) {
                frozen = true;
                if (dirtyByWireOrd != null) {
                    for (int i = 0; i < dirtyLimit; i++) {
                        SingularSubSlot<M, B, O> s = (SingularSubSlot<M, B, O>) dirtyByWireOrd[i];
                        if (s != null) s.freeze();
                    }
                }
                if (appended != null) {
                    for (int i = 0; i < appended.size(); i++) {
                        appended.get(i).freeze();
                    }
                }
            }
        }

        @SuppressWarnings("unchecked")
        public RepeatedSubSlot<M, B, O> copyMutable() {
            RepeatedSubSlot<M, B, O> c = new RepeatedSubSlot<>();
            c.cleared = this.cleared;
            if (this.dirtyByWireOrd != null && this.dirtyLimit > 0) {
                c.dirtyByWireOrd = new Object[this.dirtyByWireOrd.length];
                c.dirtyLimit = this.dirtyLimit;
                for (int i = 0; i < this.dirtyLimit; i++) {
                    SingularSubSlot<M, B, O> s = (SingularSubSlot<M, B, O>) this.dirtyByWireOrd[i];
                    if (s != null) c.dirtyByWireOrd[i] = s.copyMutable();
                }
            }
            if (this.appended != null && !this.appended.isEmpty()) {
                c.appended = new ArrayList<>(this.appended.size());
                for (int i = 0; i < this.appended.size(); i++) {
                    c.appended.add(this.appended.get(i).copyMutable());
                }
            }
            return c;
        }

        @SuppressWarnings("unchecked")
        public SingularSubSlot<M, B, O> getWireOverride(int wireOrd) {
            if (dirtyByWireOrd == null || wireOrd < 0 || wireOrd >= dirtyLimit) return null;
            return (SingularSubSlot<M, B, O>) dirtyByWireOrd[wireOrd];
        }

        @SuppressWarnings("unchecked")
        public SingularSubSlot<M, B, O> ensureWireOverride(int wireOrd) {
            if (dirtyByWireOrd == null) {
                dirtyByWireOrd = new Object[Math.max(8, wireOrd + 1)];
            } else if (wireOrd >= dirtyByWireOrd.length) {
                dirtyByWireOrd = Arrays.copyOf(dirtyByWireOrd, Math.max(wireOrd + 1, dirtyByWireOrd.length << 1));
            }
            if (wireOrd >= dirtyLimit) dirtyLimit = wireOrd + 1;
            SingularSubSlot<M, B, O> s = (SingularSubSlot<M, B, O>) dirtyByWireOrd[wireOrd];
            if (s == null) {
                s = new SingularSubSlot<>();
                dirtyByWireOrd[wireOrd] = s;
            } else if (s.frozen) {
                s = s.copyMutable();
                dirtyByWireOrd[wireOrd] = s;
            }
            return s;
        }

        public boolean isWireDeleted(int wireOrd) {
            if (cleared) return true;
            SingularSubSlot<M, B, O> s = getWireOverride(wireOrd);
            return s != null && s.isDeleted();
        }

        public int deletedWireCount(int baseWireCount) {
            if (cleared) return baseWireCount;
            if (dirtyByWireOrd == null) return 0;
            int del = 0;
            int lim = Math.min(baseWireCount, dirtyLimit);
            for (int i = 0; i < lim; i++) {
                @SuppressWarnings("unchecked")
                SingularSubSlot<M, B, O> s = (SingularSubSlot<M, B, O>) dirtyByWireOrd[i];
                if (s != null && s.isDeleted()) del++;
            }
            return del;
        }

        public int liveWireCount(int baseWireCount) {
            return cleared ? 0 : (baseWireCount - deletedWireCount(baseWireCount));
        }

        public int appendedCount() {
            return appended == null ? 0 : appended.size();
        }

        public SingularSubSlot<M, B, O> getAppended(int appIdx) {
            return appended.get(appIdx);
        }

        public SingularSubSlot<M, B, O> ensureAppendedMutable(int appIdx) {
            SingularSubSlot<M, B, O> s = appended.get(appIdx);
            if (s.frozen) {
                s = s.copyMutable();
                appended.set(appIdx, s);
            }
            return s;
        }

        public SingularSubSlot<M, B, O> addAppended(B base, O overlay) {
            if (appended == null) appended = new ArrayList<>(4);
            SingularSubSlot<M, B, O> s = new SingularSubSlot<>();
            s.state = SingularSubSlot.STATE_REPLACED;
            s.subBase = base;
            s.subOverlay = overlay;
            appended.add(s);
            return s;
        }

        public void removeAppendedAt(int appIdx) {
            appended.remove(appIdx);
        }

        public int totalCount(int baseWireCount) {
            return liveWireCount(baseWireCount) + appendedCount();
        }

        public int nthLiveWireOrdinal(int baseWireCount, int logicalIdx) {
            if (deletedWireCount(baseWireCount) == 0) return logicalIdx;
            int seen = 0;
            for (int i = 0; i < baseWireCount; i++) {
                if (!isWireDeleted(i)) {
                    if (seen == logicalIdx) return i;
                    seen++;
                }
            }
            throw new IndexOutOfBoundsException("Index " + logicalIdx);
        }

        public void clearAll() {
            cleared = true;
            if (dirtyByWireOrd != null && dirtyLimit > 0) {
                Arrays.fill(dirtyByWireOrd, 0, dirtyLimit, null);
                dirtyLimit = 0;
            }
            if (appended != null) appended.clear();
        }

        public boolean isEmpty(int baseWireCount) {
            if (cleared && baseWireCount > 0) return false;
            if (appended != null && !appended.isEmpty()) return false;
            if (dirtyByWireOrd != null) {
                for (int i = 0; i < dirtyLimit; i++) {
                    if (dirtyByWireOrd[i] != null) return false;
                }
            }
            return true;
        }

        @SuppressWarnings("unchecked")
        public boolean isSameSizeDirtyOnly(
                ImmutableWireBase parentBase,
                int[] itemTapeIdx,
                int baseWireCount,
                WireMergeEngine.Adapter<B, O> childAdapter) {
            if (cleared || (appended != null && !appended.isEmpty()) || dirtyByWireOrd == null) return false;
            boolean anySame = false;
            int lim = Math.min(baseWireCount, dirtyLimit);
            for (int i = 0; i < lim; i++) {
                SingularSubSlot<M, B, O> s = (SingularSubSlot<M, B, O>) dirtyByWireOrd[i];
                if (s == null || !s.isOverridden()) continue;
                if (s.isSameSizeDirtyOnly(parentBase, 1, itemTapeIdx[i], childAdapter)) {
                    anySame = true;
                } else {
                    return false;
                }
            }
            return anySame;
        }

        @SuppressWarnings("unchecked")
        public void applyInPlacePatches(byte[] target, int baseOffset, WireMergeEngine.Adapter<B, O> childAdapter) {
            if (cleared || dirtyByWireOrd == null) return;
            for (int i = 0; i < dirtyLimit; i++) {
                SingularSubSlot<M, B, O> s = (SingularSubSlot<M, B, O>) dirtyByWireOrd[i];
                if (s != null) s.applyInPlacePatches(target, baseOffset, childAdapter);
            }
        }

        public int computeAppendedSize(int tagSize, WireMergeEngine.Adapter<B, O> childAdapter) {
            if (appended == null || appended.isEmpty()) return 0;
            int total = 0;
            for (int i = 0; i < appended.size(); i++) {
                total += appended.get(i).computeEncodedSize(tagSize, childAdapter);
            }
            return total;
        }

        public void writeAppended(int fieldNumber, WireWriter writer, WireMergeEngine.Adapter<B, O> childAdapter) {
            if (appended == null || appended.isEmpty()) return;
            for (int i = 0; i < appended.size(); i++) {
                appended.get(i).writeEncoded(fieldNumber, writer, childAdapter);
            }
        }
    }

    // =========================================================================
    // 3. Repeated Primitive & String/Bytes COW Overlays
    // =========================================================================

    public static final class IntListOverlay {
        public int[] values;
        public int count;
        public boolean frozen;

        public IntListOverlay(int initialCap) {
            this.values = new int[Math.max(4, initialCap)];
        }

        public void freeze() { frozen = true; }

        public IntListOverlay copyMutable() {
            IntListOverlay c = new IntListOverlay(Math.max(4, count));
            if (count > 0) System.arraycopy(values, 0, c.values, 0, count);
            c.count = count;
            return c;
        }

        public void add(int v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }

        public void set(int idx, int v) {
            if (idx < 0 || idx >= count) throw new IndexOutOfBoundsException(idx);
            values[idx] = v;
        }

        public void clear() { count = 0; }

        public static IntListOverlay decodeFromBase(ImmutableWireBase base, int[] chunkTapeIdx, int chunkCount, int kind) {
            IntListOverlay out = new IntListOverlay(Math.max(4, chunkCount * 4));
            byte[] b = base.rawBuffer();
            for (int c = 0; c < chunkCount; c++) {
                int idx = chunkTapeIdx[c];
                int off = base.tapeValueOffset(idx);
                int end = base.tapeRecordEnd(idx);
                if (base.tapeWireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    if (kind == 3 || kind == 4) { // fixed32 / sfixed32
                        if (((end - off) & 3) != 0) throw new IllegalArgumentException("Truncated packed fixed32");
                        for (int p = off; p < end; p += 4) out.add(WireReader.readFixed32At(b, p));
                    } else {
                        int p = off;
                        while (p < end) {
                            int next = WireReader.skipVarintSWAR(b, p, end);
                            out.add(kind == 2 ? WireReader.readZigZag32At(b, p) : WireReader.readVarint32At(b, p));
                            p = next;
                        }
                    }
                } else {
                    int v = switch (kind) {
                        case 3, 4 -> WireReader.readFixed32At(b, off);
                        case 2 -> WireReader.readZigZag32At(b, off);
                        default -> WireReader.readVarint32At(b, off);
                    };
                    out.add(v);
                }
            }
            return out;
        }

        public int computeSerializedSize(int tagSize, boolean packed, int kind) {
            if (count == 0) return 0;
            int payload = computePayloadSize(kind);
            return packed ? tagSize + WireWriter.uint32Size(payload) + payload : count * tagSize + payload;
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed, int kind) {
            if (count == 0) return;
            if (packed) {
                int payload = computePayloadSize(kind);
                w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                w.writeUInt32(payload);
                for (int i = 0; i < count; i++) writeElem(w, kind, values[i]);
            } else {
                int wt = (kind == 3 || kind == 4) ? WireFormat.WIRETYPE_FIXED32 : WireFormat.WIRETYPE_VARINT;
                for (int i = 0; i < count; i++) {
                    w.writeTag(fieldNumber, wt);
                    writeElem(w, kind, values[i]);
                }
            }
        }

        private int computePayloadSize(int kind) {
            if (kind == 3 || kind == 4) return count << 2;
            int sz = 0;
            if (kind == 2) { for (int i = 0; i < count; i++) sz += WireWriter.zigzag32Size(values[i]); }
            else if (kind == 1) { for (int i = 0; i < count; i++) sz += WireWriter.uint32Size(values[i]); }
            else { for (int i = 0; i < count; i++) sz += WireWriter.varint32Size(values[i]); }
            return sz;
        }

        private static void writeElem(WireWriter w, int kind, int v) {
            switch (kind) {
                case 3, 4 -> w.writeFixed32(v);
                case 2 -> w.writeZigZag32(v);
                case 1 -> w.writeUInt32(v);
                default -> w.writeVarint32(v);
            }
        }
    }

    public static final class LongListOverlay {
        public long[] values;
        public int count;
        public boolean frozen;

        public LongListOverlay(int initialCap) {
            this.values = new long[Math.max(4, initialCap)];
        }

        public void freeze() { frozen = true; }

        public LongListOverlay copyMutable() {
            LongListOverlay c = new LongListOverlay(Math.max(4, count));
            if (count > 0) System.arraycopy(values, 0, c.values, 0, count);
            c.count = count;
            return c;
        }

        public void add(long v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }

        public void set(int idx, long v) {
            if (idx < 0 || idx >= count) throw new IndexOutOfBoundsException(idx);
            values[idx] = v;
        }

        public void clear() { count = 0; }

        public static LongListOverlay decodeFromBase(ImmutableWireBase base, int[] chunkTapeIdx, int chunkCount, int kind) {
            LongListOverlay out = new LongListOverlay(Math.max(4, chunkCount * 4));
            byte[] b = base.rawBuffer();
            for (int c = 0; c < chunkCount; c++) {
                int idx = chunkTapeIdx[c];
                int off = base.tapeValueOffset(idx);
                int end = base.tapeRecordEnd(idx);
                if (base.tapeWireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    if (kind == 8 || kind == 9) { // fixed64 / sfixed64
                        if (((end - off) & 7) != 0) throw new IllegalArgumentException("Truncated packed fixed64");
                        for (int p = off; p < end; p += 8) out.add(WireReader.readFixed64At(b, p));
                    } else {
                        int p = off;
                        while (p < end) {
                            int next = WireReader.skipVarintSWAR(b, p, end);
                            out.add(kind == 7 ? WireReader.readZigZag64At(b, p) : WireReader.readVarint64At(b, p));
                            p = next;
                        }
                    }
                } else {
                    long v = switch (kind) {
                        case 8, 9 -> WireReader.readFixed64At(b, off);
                        case 7 -> WireReader.readZigZag64At(b, off);
                        default -> WireReader.readVarint64At(b, off);
                    };
                    out.add(v);
                }
            }
            return out;
        }

        public int computeSerializedSize(int tagSize, boolean packed, int kind) {
            if (count == 0) return 0;
            int payload = computePayloadSize(kind);
            return packed ? tagSize + WireWriter.uint32Size(payload) + payload : count * tagSize + payload;
        }

        public void writeTo(WireWriter w, int fieldNumber, boolean packed, int kind) {
            if (count == 0) return;
            if (packed) {
                int payload = computePayloadSize(kind);
                w.writeTag(fieldNumber, WireFormat.WIRETYPE_LENGTH_DELIMITED);
                w.writeUInt32(payload);
                for (int i = 0; i < count; i++) writeElem(w, kind, values[i]);
            } else {
                int wt = (kind == 8 || kind == 9) ? WireFormat.WIRETYPE_FIXED64 : WireFormat.WIRETYPE_VARINT;
                for (int i = 0; i < count; i++) {
                    w.writeTag(fieldNumber, wt);
                    writeElem(w, kind, values[i]);
                }
            }
        }

        private int computePayloadSize(int kind) {
            if (kind == 8 || kind == 9) return count << 3;
            int sz = 0;
            if (kind == 7) { for (int i = 0; i < count; i++) sz += WireWriter.zigzag64Size(values[i]); }
            else { for (int i = 0; i < count; i++) sz += WireWriter.varint64Size(values[i]); }
            return sz;
        }

        private static void writeElem(WireWriter w, int kind, long v) {
            switch (kind) {
                case 8, 9 -> w.writeFixed64(v);
                case 7 -> w.writeZigZag64(v);
                default -> w.writeVarint64(v);
            }
        }
    }

    public static final class FloatListOverlay {
        public float[] values;
        public int count;
        public boolean frozen;

        public FloatListOverlay(int cap) { this.values = new float[Math.max(4, cap)]; }
        public void freeze() { frozen = true; }
        public FloatListOverlay copyMutable() {
            FloatListOverlay c = new FloatListOverlay(Math.max(4, count));
            if (count > 0) System.arraycopy(values, 0, c.values, 0, count);
            c.count = count;
            return c;
        }
        public void add(float v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }
        public void set(int idx, float v) { values[idx] = v; }
        public void clear() { count = 0; }

        public static FloatListOverlay decodeFromBase(ImmutableWireBase base, int[] chunks, int chunkCount) {
            FloatListOverlay out = new FloatListOverlay(Math.max(4, chunkCount * 4));
            byte[] b = base.rawBuffer();
            for (int c = 0; c < chunkCount; c++) {
                int idx = chunks[c];
                int off = base.tapeValueOffset(idx), end = base.tapeRecordEnd(idx);
                if (base.tapeWireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    if (((end - off) & 3) != 0) throw new IllegalArgumentException("Truncated packed float");
                    for (int p = off; p < end; p += 4) out.add(WireReader.readFloatAt(b, p));
                } else {
                    out.add(WireReader.readFloatAt(b, off));
                }
            }
            return out;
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
                for (int i = 0; i < count; i++) { w.writeTag(fieldNumber, WireFormat.WIRETYPE_FIXED32); w.writeFloat(values[i]); }
            }
        }
    }

    public static final class DoubleListOverlay {
        public double[] values;
        public int count;
        public boolean frozen;

        public DoubleListOverlay(int cap) { this.values = new double[Math.max(4, cap)]; }
        public void freeze() { frozen = true; }
        public DoubleListOverlay copyMutable() {
            DoubleListOverlay c = new DoubleListOverlay(Math.max(4, count));
            if (count > 0) System.arraycopy(values, 0, c.values, 0, count);
            c.count = count;
            return c;
        }
        public void add(double v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }
        public void set(int idx, double v) { values[idx] = v; }
        public void clear() { count = 0; }

        public static DoubleListOverlay decodeFromBase(ImmutableWireBase base, int[] chunks, int chunkCount) {
            DoubleListOverlay out = new DoubleListOverlay(Math.max(4, chunkCount * 4));
            byte[] b = base.rawBuffer();
            for (int c = 0; c < chunkCount; c++) {
                int idx = chunks[c];
                int off = base.tapeValueOffset(idx), end = base.tapeRecordEnd(idx);
                if (base.tapeWireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    if (((end - off) & 7) != 0) throw new IllegalArgumentException("Truncated packed double");
                    for (int p = off; p < end; p += 8) out.add(WireReader.readDoubleAt(b, p));
                } else {
                    out.add(WireReader.readDoubleAt(b, off));
                }
            }
            return out;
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
                for (int i = 0; i < count; i++) { w.writeTag(fieldNumber, WireFormat.WIRETYPE_FIXED64); w.writeDouble(values[i]); }
            }
        }
    }

    public static final class BoolListOverlay {
        public boolean[] values;
        public int count;
        public boolean frozen;

        public BoolListOverlay(int cap) { this.values = new boolean[Math.max(4, cap)]; }
        public void freeze() { frozen = true; }
        public BoolListOverlay copyMutable() {
            BoolListOverlay c = new BoolListOverlay(Math.max(4, count));
            if (count > 0) System.arraycopy(values, 0, c.values, 0, count);
            c.count = count;
            return c;
        }
        public void add(boolean v) {
            if (count == values.length) values = Arrays.copyOf(values, values.length << 1);
            values[count++] = v;
        }
        public void set(int idx, boolean v) { values[idx] = v; }
        public void clear() { count = 0; }

        public static BoolListOverlay decodeFromBase(ImmutableWireBase base, int[] chunks, int chunkCount) {
            BoolListOverlay out = new BoolListOverlay(Math.max(4, chunkCount * 4));
            byte[] b = base.rawBuffer();
            for (int c = 0; c < chunkCount; c++) {
                int idx = chunks[c];
                int off = base.tapeValueOffset(idx), end = base.tapeRecordEnd(idx);
                if (base.tapeWireType(idx) == WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    int p = off;
                    while (p < end) {
                        int next = WireReader.skipVarintSWAR(b, p, end);
                        out.add(WireReader.readBoolAt(b, p));
                        p = next;
                    }
                } else {
                    out.add(WireReader.readBoolAt(b, off));
                }
            }
            return out;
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
                for (int i = 0; i < count; i++) { w.writeTag(fieldNumber, WireFormat.WIRETYPE_VARINT); w.writeBool(values[i]); }
            }
        }
    }

    public static final class BytesListOverlay {
        public boolean cleared;
        private byte[][] dirtyByOrd;
        private int dirtyLimit;
        private ArrayList<byte[]> appended;
        public boolean frozen;

        public void reset() {
            if (frozen) throw new IllegalStateException("Cannot reset frozen BytesListOverlay");
            cleared = false;
            if (dirtyByOrd != null && dirtyLimit > 0) Arrays.fill(dirtyByOrd, 0, dirtyLimit, null);
            dirtyLimit = 0;
            if (appended != null) appended.clear();
        }

        public void freeze() { frozen = true; }

        public BytesListOverlay copyMutable() {
            BytesListOverlay c = new BytesListOverlay();
            c.cleared = cleared;
            if (dirtyByOrd != null && dirtyLimit > 0) {
                c.dirtyByOrd = Arrays.copyOf(dirtyByOrd, dirtyByOrd.length);
                c.dirtyLimit = dirtyLimit;
            }
            if (appended != null && !appended.isEmpty()) {
                c.appended = new ArrayList<>(appended);
            }
            return c;
        }

        public int count(int baseCount) {
            return (cleared ? 0 : baseCount) + (appended == null ? 0 : appended.size());
        }

        public byte[] getDirty(int wireOrd) {
            return (dirtyByOrd != null && wireOrd >= 0 && wireOrd < dirtyLimit) ? dirtyByOrd[wireOrd] : null;
        }

        public void set(int baseCount, int index, byte[] utf8OrRaw) {
            int base = cleared ? 0 : baseCount;
            int total = base + (appended == null ? 0 : appended.size());
            if (index < 0 || index >= total) throw new IndexOutOfBoundsException(index);
            if (index >= base) {
                appended.set(index - base, utf8OrRaw);
                return;
            }
            if (dirtyByOrd == null) dirtyByOrd = new byte[Math.max(8, index + 1)][];
            else if (index >= dirtyByOrd.length) dirtyByOrd = Arrays.copyOf(dirtyByOrd, Math.max(index + 1, dirtyByOrd.length << 1));
            if (index >= dirtyLimit) dirtyLimit = index + 1;
            dirtyByOrd[index] = utf8OrRaw;
        }

        public void add(byte[] utf8OrRaw) {
            if (appended == null) appended = new ArrayList<>(4);
            appended.add(utf8OrRaw);
        }

        public void clearAll() {
            cleared = true;
            if (dirtyByOrd != null && dirtyLimit > 0) Arrays.fill(dirtyByOrd, 0, dirtyLimit, null);
            dirtyLimit = 0;
            if (appended != null) appended.clear();
        }

        public String getString(ImmutableWireBase base, int[] itemTapeIdx, int baseCount, int index) {
            int bCount = cleared ? 0 : baseCount;
            if (index >= bCount) {
                byte[] bytes = appended.get(index - bCount);
                return WireReader.readStringAt(bytes, 0, bytes.length);
            }
            byte[] d = getDirty(index);
            if (d != null) return WireReader.readStringAt(d, 0, d.length);
            int tIdx = itemTapeIdx[index];
            return WireReader.readStringAt(base.rawBuffer(), base.tapeValueOffset(tIdx), base.tapeValueLength(tIdx));
        }

        public ByteString getByteString(ImmutableWireBase base, int[] itemTapeIdx, int baseCount, int index) {
            int bCount = cleared ? 0 : baseCount;
            if (index >= bCount) {
                return UnsafeByteOperations.unsafeWrap(appended.get(index - bCount));
            }
            byte[] d = getDirty(index);
            if (d != null) return UnsafeByteOperations.unsafeWrap(d);
            int tIdx = itemTapeIdx[index];
            return UnsafeByteOperations.unsafeWrap(base.rawBuffer(), base.tapeValueOffset(tIdx), base.tapeValueLength(tIdx));
        }

        public boolean isSameSizeDirtyOnly(ImmutableWireBase base, int[] itemTapeIdx, int baseCount) {
            if (cleared || (appended != null && !appended.isEmpty()) || dirtyByOrd == null) return false;
            boolean any = false;
            int lim = Math.min(baseCount, dirtyLimit);
            for (int i = 0; i < lim; i++) {
                byte[] d = dirtyByOrd[i];
                if (d == null) continue;
                if (base.tapeValueLength(itemTapeIdx[i]) == d.length) any = true;
                else return false;
            }
            return any;
        }

        public void applyInPlacePatches(ImmutableWireBase base, int[] itemTapeIdx, byte[] target, int baseOffset) {
            if (cleared || dirtyByOrd == null) return;
            for (int i = 0; i < dirtyLimit; i++) {
                byte[] d = dirtyByOrd[i];
                if (d != null) {
                    int tIdx = itemTapeIdx[i];
                    WireWriter.patchBytesAt(target, base.tapeValueOffset(tIdx) - baseOffset, d, 0, d.length);
                }
            }
        }

        public int computeAppendedSize(int tagSize) {
            if (appended == null || appended.isEmpty()) return 0;
            int sz = 0;
            for (int i = 0; i < appended.size(); i++) {
                int l = appended.get(i).length;
                sz += tagSize + WireWriter.uint32Size(l) + l;
            }
            return sz;
        }

        public void writeAppended(int fieldNumber, WireWriter w) {
            if (appended == null || appended.isEmpty()) return;
            for (int i = 0; i < appended.size(); i++) {
                byte[] d = appended.get(i);
                w.writeLengthDelimitedBytes(fieldNumber, d, 0, d.length);
            }
        }
    }

    public static byte[] toUtf8Bytes(String s) {
        if (s == null) throw new NullPointerException("String field cannot be null");
        if (s.isEmpty()) return ImmutableWireBase.EMPTY_BYTES;
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // Silence unused imports when needed
    static {
        @SuppressWarnings("unused") Class<?> c1 = Utf8Slice.class;
        @SuppressWarnings("unused") Class<?> c2 = BiFunction.class;
        @SuppressWarnings("unused") Class<?> c3 = Supplier.class;
        @SuppressWarnings("unused") Class<?> c4 = UnaryOperator.class;
        @SuppressWarnings("unused") Class<?> c5 = List.class;
    }
}
