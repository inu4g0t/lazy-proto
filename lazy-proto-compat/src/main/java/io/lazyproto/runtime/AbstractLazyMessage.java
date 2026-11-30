package io.lazyproto.runtime;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Descriptors;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.UnsafeByteOperations;
import io.lazyproto.wire.WireWriter;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * <b>[Mode 3 — Thread-Safe Immutable Compat | FROZEN / NOT RECOMMENDED]</b>
 * Strictly immutable base class for thread-safe lazy-proto {@link Message} snapshots (Architecture v3).
 *
 * <p><b>Maintenance status:</b> This mode is <b>frozen</b> and not recommended for new workloads.
 * For single-threaded high-throughput workloads, prefer <b>Mode 1</b> ({@code lazy-proto-core}
 * {@code Raw*} / {@code RawWireView}) or <b>Mode 2</b> ({@link AbstractMutableCompatMessage}
 * non-thread-safe single-layer {@code Message}/{@code Builder} compat, which removes Base/Overlay
 * and COW allocation overhead). For cross-thread async sends, hand off immutable encoded bytes at
 * the egress boundary via {@code copyEncodedBytes()} / {@code toByteArray()}.
 *
 * <p>Every instance pairs a frozen {@link ImmutableWireBase} (read-only raw input slice + lazy
 * FieldTape) with an optional frozen external {@link WireOverlay}. Exposes zero public mutators;
 * all edits happen via {@link #toBuilder()} into external COW overlays.
 */
public abstract class AbstractLazyMessage<
        M extends AbstractLazyMessage<M, B, O>,
        B extends ImmutableWireBase,
        O extends WireOverlay> implements Message {

    /**
     * Thread-safe, write-once immutable cache cell shared across an immutable snapshot
     * and any unmodified sibling branches created via {@code toBuilder()}.
     */
    static final class EncodedOutputCell {
        volatile byte[] encodedBytes;
        volatile ByteString encodedByteString;
    }

    protected final B base;
    protected final O overlay;
    private EncodedOutputCell encodedCell;

    protected AbstractLazyMessage(B base, O overlay) {
        base.freeze();
        if (overlay != null) {
            overlay.freeze();
        }
        this.base = base;
        this.overlay = overlay;
    }

    final EncodedOutputCell getOrCreateEncodedCell() {
        EncodedOutputCell cell = this.encodedCell;
        if (cell == null) {
            synchronized (this) {
                cell = this.encodedCell;
                if (cell == null) {
                    cell = new EncodedOutputCell();
                    this.encodedCell = cell;
                }
            }
        }
        return cell;
    }

    final void bindEncodedCell(EncodedOutputCell cell) {
        if (cell != null) {
            this.encodedCell = cell;
        }
    }

    private byte[] getOrComputeCachedEncoded() {
        EncodedOutputCell cell = getOrCreateEncodedCell();
        byte[] bytes = cell.encodedBytes;
        if (bytes != null) {
            return bytes;
        }
        synchronized (cell) {
            bytes = cell.encodedBytes;
            if (bytes == null) {
                bytes = WireMergeEngine.toByteArray(base, overlay, mergeAdapter());
                cell.encodedBytes = bytes;
            }
            return bytes;
        }
    }

    protected abstract WireMergeEngine.Adapter<B, O> mergeAdapter();

    protected final B base() {
        return base;
    }

    protected final O overlay() {
        return overlay;
    }

    /** Internal zero-copy DAG accessor for generated Architecture v3 builders across packages. */
    public final B internalBase() {
        return base;
    }

    /** Internal zero-copy DAG accessor for generated Architecture v3 builders across packages. */
    public final O internalOverlay() {
        return overlay;
    }

    public final byte[] rawBuffer() {
        return base.rawBuffer();
    }

    public final int rawOffset() {
        return base.rawOffset();
    }

    public final int rawLength() {
        return base.rawLength();
    }

    public final boolean isScanned() {
        return base.isScanned();
    }

    public final boolean isMultiSegment() {
        return base.isMultiSegment();
    }

    public final boolean isClean() {
        return mergeAdapter().isOverlayEmpty(base, overlay);
    }

    public final boolean isSameSizeDirtyOnly() {
        return overlay != null && mergeAdapter().isSameSizeDirtyOnly(base, overlay);
    }

    /**
     * Eagerly validates the wire structure of this message (and, in typed subclasses, all nested
     * sub-messages and repeated elements). Satisfies the opt-in deep validation contract when
     * callers require full-tree verification at an ingress boundary.
     */
    public void validateDeep() {
        base.ensureScanned();
    }

    @Override
    public int getSerializedSize() {
        return WireMergeEngine.getSerializedSize(base, overlay, mergeAdapter());
    }

    @Override
    public byte[] toByteArray() {
        EncodedOutputCell cell = this.encodedCell;
        if (cell != null) {
            byte[] cached = cell.encodedBytes;
            if (cached != null) {
                return Arrays.copyOf(cached, cached.length);
            }
        }
        return WireMergeEngine.toByteArray(base, overlay, mergeAdapter());
    }

    public int writeToBuffer(byte[] target, int targetOffset) {
        return WireMergeEngine.writeToBuffer(base, overlay, mergeAdapter(), target, targetOffset);
    }

    public void writeSplicedTo(WireWriter writer) {
        WireMergeEngine.writeSplicedTo(base, overlay, mergeAdapter(), writer);
    }

    /**
     * Returns an immutable, content-version-cached {@link ByteString} of the final serialized output.
     * Encodes once on first call and shares the exact immutable bytes across all subsequent calls,
     * concurrent async sends, and unmodified sibling branches created via {@code toBuilder()}.
     */
    public ByteString encodedByteString() {
        EncodedOutputCell cell = getOrCreateEncodedCell();
        ByteString bs = cell.encodedByteString;
        if (bs != null) {
            return bs;
        }
        byte[] bytes = getOrComputeCachedEncoded();
        synchronized (cell) {
            bs = cell.encodedByteString;
            if (bs == null) {
                bs = UnsafeByteOperations.unsafeWrap(bytes);
                cell.encodedByteString = bs;
            }
            return bs;
        }
    }

    /**
     * Returns a zero-copy read-only {@link ByteBuffer} over the immutable cached serialized output.
     * Safe for concurrent multi-egress and asynchronous I/O holds.
     */
    public ByteBuffer asReadOnlyEncodedBuffer() {
        return ByteBuffer.wrap(getOrComputeCachedEncoded()).asReadOnlyBuffer();
    }

    /**
     * Copies the cached serialized output into {@code target} at {@code targetOffset}, encoding once
     * on first call and reusing the cached bytes on subsequent fan-out sends.
     */
    public int writeEncodedTo(byte[] target, int targetOffset) {
        byte[] bytes = getOrComputeCachedEncoded();
        System.arraycopy(bytes, 0, target, targetOffset, bytes.length);
        return bytes.length;
    }

    /**
     * Writes the cached serialized output to {@code output}, encoding once on first call.
     */
    public void writeEncodedTo(OutputStream output) throws IOException {
        byte[] bytes = getOrComputeCachedEncoded();
        output.write(bytes);
    }

    public boolean hasCachedEncoded() {
        EncodedOutputCell cell = this.encodedCell;
        return cell != null && cell.encodedBytes != null;
    }

    @Override
    public ByteString toByteString() {
        return encodedByteString();
    }

    @Override
    public void writeTo(CodedOutputStream output) throws IOException {
        WireMergeEngine.writeTo(base, overlay, mergeAdapter(), output);
    }

    @Override
    public void writeTo(OutputStream output) throws IOException {
        WireMergeEngine.writeTo(base, overlay, mergeAdapter(), output);
    }

    @Override
    public void writeDelimitedTo(OutputStream output) throws IOException {
        WireMergeEngine.writeDelimitedTo(base, overlay, mergeAdapter(), output);
    }

    public boolean rawBytesEquals(AbstractLazyMessage<?, B, O> other) {
        if (other == null) return false;
        if (this == other) return true;
        return WireMergeEngine.rawBytesEquals(
                this.base, this.overlay, mergeAdapter(),
                other.base, other.overlay, other.mergeAdapter());
    }

    @Override
    public boolean isInitialized() {
        return true;
    }

    @Override
    public Parser<? extends Message> getParserForType() {
        throw new UnsupportedOperationException("getParserForType() is disabled in lazy-proto; use parseFrom.");
    }

    // ==================== Intentionally Unsupported Methods ====================

    @Override
    public final boolean equals(Object obj) {
        throw new UnsupportedOperationException(
                "equals() is disabled in lazy-proto to prevent full-tree eager deserialization. " +
                "Use rawBytesEquals() or compare key fields directly.");
    }

    @Override
    public final int hashCode() {
        throw new UnsupportedOperationException(
                "hashCode() is disabled in lazy-proto. Do not use lazy messages as hash keys.");
    }

    @Override
    public final Descriptors.Descriptor getDescriptorForType() {
        throw new UnsupportedOperationException("Reflection Descriptor is disabled in lazy-proto.");
    }

    @Override
    public final Map<Descriptors.FieldDescriptor, Object> getAllFields() {
        throw new UnsupportedOperationException("getAllFields() reflection is disabled in lazy-proto.");
    }

    @Override
    public final boolean hasOneof(Descriptors.OneofDescriptor oneof) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Descriptors.FieldDescriptor getOneofFieldDescriptor(Descriptors.OneofDescriptor oneof) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final boolean hasField(Descriptors.FieldDescriptor field) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Object getField(Descriptors.FieldDescriptor field) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final int getRepeatedFieldCount(Descriptors.FieldDescriptor field) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Object getRepeatedField(Descriptors.FieldDescriptor field, int index) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final UnknownFieldSet getUnknownFields() {
        throw new UnsupportedOperationException(
                "UnknownFieldSet object creation is disabled; unknown fields are preserved automatically.");
    }

    @Override
    public final List<String> findInitializationErrors() {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final String getInitializationErrorString() {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "[rawLen=" + base.rawLength()
                + ", scanned=" + base.isScanned()
                + ", clean=" + isClean() + "]";
    }
}
