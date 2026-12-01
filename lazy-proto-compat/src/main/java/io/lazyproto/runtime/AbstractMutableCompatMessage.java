package io.lazyproto.runtime;

import com.google.protobuf.ByteOutput;
import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Descriptors;
import com.google.protobuf.ExtensionRegistryLite;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.UnsafeByteOperations;
import io.lazyproto.wire.Utf8Slice;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Non-thread-safe, single-layer, zero-lock Protobuf-compatible base class implementing BOTH
 * {@link Message} and {@link Message.Builder} on one reusable mutable instance.
 *
 * <p><b>Architectural trade-off vs {@link AbstractLazyMessage} / {@link AbstractLazyBuilder}:</b>
 * <ul>
 *   <li>Drops immutable-snapshot thread safety, {@code ImmutableWireBase}/{@code WireOverlay}
 *       dual-layer splitting, {@code WireMergeEngine}, {@code freeze()}, COW cloning,
 *       {@code volatile}, {@code synchronized}, and {@code VarHandle}.</li>
 *   <li>Delegates directly to a single {@code lazy-proto-core} mutable wrapper ({@code WireTape} +
 *       {@code ScratchUtf8Arena} + FP0/FP1/FP2/FP3).</li>
 *   <li>{@link #toBuilder()}, {@link #build()}, and {@link #buildPartial()} return {@code this}
 *       with <b>0 allocations</b>.</li>
 *   <li><b>Contract:</b> strictly single-threaded; mutating or reusing the instance mutates all
 *       aliases; not safe for concurrent reads/writes or long-lived immutable sharing across
 *       threads without copying via {@link #toByteArray()} or {@link #clone()}.</li>
 * </ul>
 */
public abstract class AbstractMutableCompatMessage<Self extends AbstractMutableCompatMessage<Self>>
        implements Message, Message.Builder {

    // Reusable zero-alloc extractor for flat ByteString -> (byte[], off, len)
    private final SliceExtractor sliceExtractor = new SliceExtractor();

    @SuppressWarnings("unchecked")
    protected final Self self() {
        return (Self) this;
    }

    // ==================== Subclass Hooks (Delegate to lazy-proto-core) ====================

    protected abstract void wrapRaw(byte[] data, int off, int len);

    protected abstract void clearRaw();

    protected abstract boolean isEmptyRaw();

    protected abstract boolean isCleanOrSameSizeRaw();

    protected abstract int rawLength();

    public abstract int writeToBuffer(byte[] target, int targetOffset);

    public abstract Utf8Slice cachedEncodedView();

    protected abstract byte[] toByteArrayRaw();

    public abstract boolean isClean();

    public abstract boolean isScanned();

    public abstract void validateDeep();

    protected abstract Self newEmptyInstance();

    /**
     * Merges fields from another {@link MessageLite} following Protobuf Message merge semantics
     * (distinct from raw wire concatenation: proto3 default scalars in {@code other} do NOT
     * overwrite existing non-default values, submessages merge recursively, repeated fields append).
     */
    protected abstract void mergeFromTypedMessage(MessageLite other);

    // ==================== Unified Message + Builder Lifecycle (Zero Alloc) ====================

    public Self reuse(byte[] data) {
        return reuse(data, 0, data.length);
    }

    public Self reuse(byte[] data, int off, int len) {
        wrapRaw(data, off, len);
        return self();
    }

    @Override
    public Self clear() {
        clearRaw();
        return self();
    }

    @Override
    public Self toBuilder() {
        return self();
    }

    @Override
    public Self build() {
        return self();
    }

    @Override
    public Self buildPartial() {
        return self();
    }

    @Override
    public Self newBuilderForType() {
        return newEmptyInstance();
    }

    @Override
    public Self clone() {
        Self copy = newEmptyInstance();
        byte[] bytes = toByteArray();
        copy.wrapRaw(bytes, 0, bytes.length);
        return copy;
    }

    // ==================== Merge / Parse ====================

    @Override
    public Self mergeFrom(byte[] data) throws InvalidProtocolBufferException {
        return mergeFrom(data, 0, data.length);
    }

    @Override
    public Self mergeFrom(byte[] data, int off, int len) throws InvalidProtocolBufferException {
        if (len == 0) {
            return self();
        }
        if (isEmptyRaw()) {
            wrapRaw(data, off, len);
        } else {
            byte[] existing = toByteArrayRaw();
            byte[] combined = new byte[existing.length + len];
            System.arraycopy(existing, 0, combined, 0, existing.length);
            System.arraycopy(data, off, combined, existing.length, len);
            wrapRaw(combined, 0, combined.length);
        }
        return self();
    }

    @Override
    public Self mergeFrom(byte[] data, ExtensionRegistryLite extensionRegistry) throws InvalidProtocolBufferException {
        return mergeFrom(data, 0, data.length);
    }

    @Override
    public Self mergeFrom(byte[] data, int off, int len, ExtensionRegistryLite extensionRegistry)
            throws InvalidProtocolBufferException {
        return mergeFrom(data, off, len);
    }

    @Override
    public Self mergeFrom(ByteString data) throws InvalidProtocolBufferException {
        if (data.isEmpty()) {
            return self();
        }
        try {
            sliceExtractor.extract(data);
            return mergeFrom(sliceExtractor.buf, sliceExtractor.off, sliceExtractor.len);
        } finally {
            sliceExtractor.clear();
        }
    }

    @Override
    public Self mergeFrom(ByteString data, ExtensionRegistryLite extensionRegistry)
            throws InvalidProtocolBufferException {
        return mergeFrom(data);
    }

    @Override
    public Self mergeFrom(Message other) {
        return mergeFrom((MessageLite) other);
    }

    @Override
    public Self mergeFrom(MessageLite other) {
        if (other == null) {
            throw new NullPointerException("Cannot mergeFrom(null)");
        }
        if (other == this) {
            Self snapshot = clone();
            mergeFromTypedMessage(snapshot);
            return self();
        }
        mergeFromTypedMessage(other);
        return self();
    }

    @Override
    public Self mergeFrom(CodedInputStream input) throws IOException {
        int remaining = input.getBytesUntilLimit();
        byte[] bytes = remaining >= 0 ? input.readRawBytes(remaining) : readAllFromCodedInput(input);
        return mergeFrom(bytes, 0, bytes.length);
    }

    private static byte[] readAllFromCodedInput(CodedInputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        while (!input.isAtEnd()) {
            out.write(input.readRawByte());
        }
        return out.toByteArray();
    }

    @Override
    public Self mergeFrom(CodedInputStream input, ExtensionRegistryLite extensionRegistry) throws IOException {
        return mergeFrom(input);
    }

    @Override
    public Self mergeFrom(InputStream input) throws IOException {
        byte[] bytes = input.readAllBytes();
        return mergeFrom(bytes, 0, bytes.length);
    }

    @Override
    public Self mergeFrom(InputStream input, ExtensionRegistryLite extensionRegistry) throws IOException {
        return mergeFrom(input);
    }

    @Override
    public boolean mergeDelimitedFrom(InputStream input) throws IOException {
        int firstByte = input.read();
        if (firstByte == -1) return false;
        int size = CodedInputStream.readRawVarint32(firstByte, input);
        byte[] bytes = input.readNBytes(size);
        if (bytes.length != size) {
            throw new InvalidProtocolBufferException("Truncated delimited message");
        }
        mergeFrom(bytes, 0, bytes.length);
        return true;
    }

    @Override
    public boolean mergeDelimitedFrom(InputStream input, ExtensionRegistryLite extensionRegistry) throws IOException {
        return mergeDelimitedFrom(input);
    }

    // ==================== Serialization (Zero-Lock, Single-Pass) ====================

    @Override
    public int getSerializedSize() {
        if (isCleanOrSameSizeRaw()) {
            return rawLength();
        }
        return cachedEncodedView().length();
    }

    @Override
    public byte[] toByteArray() {
        return toByteArrayRaw();
    }

    /**
     * Returns a {@link ByteString} copy of the current encoded bytes (safe to retain across reuse).
     * For zero-allocation single-thread multi-egress fan-out, use {@link #cachedEncodedView()}.
     */
    @Override
    public ByteString toByteString() {
        return UnsafeByteOperations.unsafeWrap(toByteArrayRaw());
    }

    @Override
    public void writeTo(CodedOutputStream output) throws IOException {
        Utf8Slice s = cachedEncodedView();
        if (s.length() > 0) {
            output.writeRawBytes(s.array(), s.offset(), s.length());
        }
    }

    @Override
    public void writeTo(OutputStream output) throws IOException {
        Utf8Slice s = cachedEncodedView();
        if (s.length() > 0) {
            output.write(s.array(), s.offset(), s.length());
        }
    }

    @Override
    public void writeDelimitedTo(OutputStream output) throws IOException {
        Utf8Slice s = cachedEncodedView();
        CodedOutputStream cos = CodedOutputStream.newInstance(output);
        cos.writeUInt32NoTag(s.length());
        if (s.length() > 0) {
            cos.writeRawBytes(s.array(), s.offset(), s.length());
        }
        cos.flush();
    }

    @Override
    public boolean isInitialized() {
        return true;
    }

    // ==================== Intentionally Unsupported Protobuf Reflection APIs ====================

    @Override
    public Parser<? extends Message> getParserForType() {
        throw new UnsupportedOperationException("getParserForType() is disabled in lazy-proto; use parseFrom.");
    }

    @Override
    public final boolean equals(Object obj) {
        throw new UnsupportedOperationException("equals() is disabled in lazy-proto to prevent eager decoding.");
    }

    @Override
    public final int hashCode() {
        throw new UnsupportedOperationException("hashCode() is disabled in lazy-proto.");
    }

    @Override
    public final Descriptors.Descriptor getDescriptorForType() {
        throw new UnsupportedOperationException("Reflection Descriptor is disabled in lazy-proto.");
    }

    @Override
    public final Map<Descriptors.FieldDescriptor, Object> getAllFields() {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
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
        throw new UnsupportedOperationException("UnknownFieldSet object creation is disabled; unknown fields are preserved automatically.");
    }

    @Override
    public final Self newBuilderForField(Descriptors.FieldDescriptor field) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self getFieldBuilder(Descriptors.FieldDescriptor field) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self getRepeatedFieldBuilder(Descriptors.FieldDescriptor field, int index) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self setField(Descriptors.FieldDescriptor field, Object value) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self clearField(Descriptors.FieldDescriptor field) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self clearOneof(Descriptors.OneofDescriptor oneof) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self setRepeatedField(Descriptors.FieldDescriptor field, int index, Object value) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self addRepeatedField(Descriptors.FieldDescriptor field, Object value) {
        throw new UnsupportedOperationException("Reflection is disabled in lazy-proto.");
    }

    @Override
    public final Self setUnknownFields(UnknownFieldSet unknownFields) {
        throw new UnsupportedOperationException("UnknownFieldSet mutation is disabled in lazy-proto.");
    }

    @Override
    public final Self mergeUnknownFields(UnknownFieldSet unknownFields) {
        throw new UnsupportedOperationException("UnknownFieldSet mutation is disabled in lazy-proto.");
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
        return getClass().getSimpleName() + "[rawLen=" + rawLength()
                + ", scanned=" + isScanned()
                + ", clean=" + isClean() + "]";
    }

    protected static ByteString sliceToByteString(Utf8Slice slice) {
        if (slice.length() == 0) {
            return ByteString.EMPTY;
        }
        return ByteString.copyFrom(slice.array(), slice.offset(), slice.length());
    }

    protected final void extractByteString(ByteString bs, SliceConsumer consumer) {
        if (bs.isEmpty()) {
            consumer.accept(EMPTY_BYTES, 0, 0);
            return;
        }
        try {
            sliceExtractor.extract(bs);
            consumer.accept(sliceExtractor.buf, sliceExtractor.off, sliceExtractor.len);
        } finally {
            sliceExtractor.clear();
        }
    }

    private static final byte[] EMPTY_BYTES = new byte[0];

    @FunctionalInterface
    protected interface SliceConsumer {
        void accept(byte[] buf, int off, int len);
    }

    private static final class SliceExtractor extends ByteOutput {
        byte[] buf;
        int off;
        int len;
        private ByteString source;

        void clear() {
            this.buf = null;
            this.off = 0;
            this.len = 0;
            this.source = null;
        }

        void extract(ByteString bs) {
            this.buf = null;
            this.off = 0;
            this.len = 0;
            this.source = bs;
            try {
                UnsafeByteOperations.unsafeWriteTo(bs, this);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                this.source = null;
            }
            if (this.buf == null) {
                this.buf = EMPTY_BYTES;
            }
        }

        @Override
        public void write(byte value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void write(byte[] value, int offset, int length) {
            if (this.buf == null) {
                this.buf = value;
                this.off = offset;
                this.len = length;
            } else {
                byte[] flat = source.toByteArray();
                this.buf = flat;
                this.off = 0;
                this.len = flat.length;
            }
        }

        @Override
        public void writeLazy(byte[] value, int offset, int length) {
            write(value, offset, length);
        }

        @Override
        public void write(ByteBuffer value) {
            byte[] flat = source.toByteArray();
            this.buf = flat;
            this.off = 0;
            this.len = flat.length;
        }

        @Override
        public void writeLazy(ByteBuffer value) {
            write(value);
        }
    }
}
