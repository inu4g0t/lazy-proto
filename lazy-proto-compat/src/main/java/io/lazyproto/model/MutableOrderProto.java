package io.lazyproto.model;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.UnknownFieldSet;
import io.lazyproto.core.RawOrderEnvelope;
import io.lazyproto.core.RawOrderEnvelope.RawLineItem;
import io.lazyproto.core.RawOrderEnvelope.RawUserProfile;
import io.lazyproto.model.OrderInterfaces.LineItemOrBuilder;
import io.lazyproto.model.OrderInterfaces.OrderEnvelopeOrBuilder;
import io.lazyproto.model.OrderInterfaces.UserProfileOrBuilder;
import io.lazyproto.runtime.AbstractMutableCompatMessage;
import io.lazyproto.wire.Utf8Slice;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;

/**
 * Non-thread-safe, single-layer Java Protobuf-compatible ({@code Message} + {@code Message.Builder}
 * + {@code OrBuilder}) models for {@code OrderEnvelope}, {@code UserProfile}, and {@code LineItem}.
 *
 * <p>Wraps {@link RawOrderEnvelope} / {@link RawUserProfile} / {@link RawLineItem} directly with
 * zero {@code ImmutableWireBase}/{@code WireOverlay}/{@code WireMergeEngine} indirection and zero
 * {@code volatile}/{@code synchronized}/{@code VarHandle} locks.
 *
 * <p><b>Thread-safety contract:</b> strictly single-threaded. Calling mutators or {@link #reuse(byte[])}
 * / {@link #clear()} mutates the instance in place; {@link #toBuilder()} and {@link #build()} return
 * {@code this} with 0 allocations.
 */
public final class MutableOrderProto {
    private MutableOrderProto() {}

    static byte[] extractUnknowns(Object other) {
        if (other instanceof MutableOrderEnvelope m) {
            return m.raw.extractUnknownFieldsBytes();
        }
        if (other instanceof MutableUserProfile m) {
            return m.raw.extractUnknownFieldsBytes();
        }
        if (other instanceof MutableLineItem m) {
            return m.raw.extractUnknownFieldsBytes();
        }
        if (other instanceof MessageOrBuilder mob) {
            try {
                UnknownFieldSet ufs = mob.getUnknownFields();
                if (ufs != null && !ufs.asMap().isEmpty()) {
                    return ufs.toByteArray();
                }
            } catch (UnsupportedOperationException ignored) {
                // Lazy messages disable UnknownFieldSet object materialization
            }
        }
        return new byte[0];
    }

    // =========================================================================
    // 1. MutableUserProfile (Message + Builder + OrBuilder)
    // =========================================================================

    public static final class MutableUserProfile
            extends AbstractMutableCompatMessage<MutableUserProfile>
            implements UserProfileOrBuilder {

        private static final MutableUserProfile DEFAULT_INSTANCE = new MutableUserProfile();

        private RawUserProfile raw;
        private final Utf8Slice scratchSlice = new Utf8Slice();
        private final Utf8Slice encodedSlice = new Utf8Slice();
        private byte[] cacheBuf;

        public MutableUserProfile() {
            this(new RawUserProfile());
        }

        MutableUserProfile(RawUserProfile raw) {
            this.raw = raw;
        }

        public static MutableUserProfile getDefaultInstance() {
            return DEFAULT_INSTANCE;
        }

        public static MutableUserProfile newBuilder() {
            return new MutableUserProfile();
        }

        public static MutableUserProfile parseFrom(byte[] data) {
            MutableUserProfile m = new MutableUserProfile();
            m.raw.wrap(data, 0, data.length);
            return m;
        }

        public static MutableUserProfile parseFrom(ByteString data) throws InvalidProtocolBufferException {
            return new MutableUserProfile().mergeFrom(data);
        }

        @Override
        public MutableUserProfile getDefaultInstanceForType() {
            return DEFAULT_INSTANCE;
        }

        @Override
        protected void wrapRaw(byte[] data, int off, int len) {
            raw.wrap(data, off, len);
        }

        @Override
        protected void clearRaw() {
            raw.initScratch();
        }

        @Override
        protected boolean isEmptyRaw() {
            return raw.rawLength() == 0 && raw.isClean();
        }

        @Override
        protected boolean isCleanOrSameSizeRaw() {
            return raw.isClean() || raw.isSameSizeDirtyOnly();
        }

        @Override
        protected int rawLength() {
            return raw.rawLength();
        }

        @Override
        public int writeToBuffer(byte[] target, int targetOffset) {
            return raw.writeToBuffer(target, targetOffset);
        }

        @Override
        public Utf8Slice cachedEncodedView() {
            int max = raw.maxSerializedSize();
            if (cacheBuf == null || cacheBuf.length < max) {
                cacheBuf = new byte[Math.max(max, 32)];
            }
            int len = raw.writeToBuffer(cacheBuf, 0);
            return encodedSlice.wrap(cacheBuf, 0, len);
        }

        @Override
        protected byte[] toByteArrayRaw() {
            return raw.toByteArray();
        }

        @Override
        public boolean isClean() {
            return raw.isClean();
        }

        @Override
        public boolean isScanned() {
            return raw.isScanned();
        }

        @Override
        public void validateDeep() {
            raw.validateDeep();
        }

        @Override
        protected MutableUserProfile newEmptyInstance() {
            return new MutableUserProfile();
        }

        @Override
        protected void mergeFromTypedMessage(MessageLite other) {
            if (other instanceof UserProfileOrBuilder src) {
                mergeFromOrBuilder(src);
                return;
            }
            byte[] bytes = other.toByteArray();
            if (bytes.length > 0) {
                try {
                    mergeFrom(bytes, 0, bytes.length);
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalArgumentException(e);
                }
            }
        }

        void mergeFromOrBuilder(UserProfileOrBuilder src) {
            if (src.getUserId() != 0L) setUserId(src.getUserId());
            String city = src.getCity();
            if (!city.isEmpty()) setCity(city);
            if (src.getVipLevel() != 0) setVipLevel(src.getVipLevel());
            if (Double.doubleToRawLongBits(src.getScore()) != 0L) setScore(src.getScore());
            String email = src.getEmail();
            if (!email.isEmpty()) setEmail(email);
            byte[] unk = extractUnknowns(src);
            if (unk.length > 0) {
                try {
                    mergeFrom(unk, 0, unk.length);
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalArgumentException(e);
                }
            }
        }

        // ---- UserProfileOrBuilder Getters ----

        @Override public long getUserId() { return raw.getUserId(); }
        @Override public String getCity() { return raw.getCity(); }
        @Override public ByteString getCityBytes() { return sliceToByteString(raw.getCitySlice(scratchSlice)); }
        @Override public int getVipLevel() { return raw.getVipLevel(); }
        @Override public double getScore() { return raw.getScore(); }
        @Override public String getEmail() { return raw.getEmail(); }
        @Override public ByteString getEmailBytes() { return sliceToByteString(raw.getEmailSlice(scratchSlice)); }

        // ---- Fluent Builder Setters ----

        public MutableUserProfile setUserId(long v) { raw.setUserId(v); return this; }
        public MutableUserProfile setCity(String v) { raw.setCity(v); return this; }
        public MutableUserProfile setVipLevel(int v) { raw.setVipLevel(v); return this; }
        public MutableUserProfile setScore(double v) { raw.setScore(v); return this; }
        public MutableUserProfile setEmail(String v) { raw.setEmail(v); return this; }
    }

    // =========================================================================
    // 2. MutableLineItem (Message + Builder + OrBuilder)
    // =========================================================================

    public static final class MutableLineItem
            extends AbstractMutableCompatMessage<MutableLineItem>
            implements LineItemOrBuilder {

        private static final MutableLineItem DEFAULT_INSTANCE = new MutableLineItem();

        private RawLineItem raw;
        private final Utf8Slice scratchSlice = new Utf8Slice();
        private final Utf8Slice encodedSlice = new Utf8Slice();
        private byte[] cacheBuf;

        public MutableLineItem() {
            this(new RawLineItem());
        }

        MutableLineItem(RawLineItem raw) {
            this.raw = raw;
        }

        void rebind(RawLineItem raw) {
            this.raw = raw;
        }

        public static MutableLineItem getDefaultInstance() {
            return DEFAULT_INSTANCE;
        }

        public static MutableLineItem newBuilder() {
            return new MutableLineItem();
        }

        public static MutableLineItem parseFrom(byte[] data) {
            MutableLineItem m = new MutableLineItem();
            m.raw.wrap(data, 0, data.length);
            return m;
        }

        @Override
        public MutableLineItem getDefaultInstanceForType() {
            return DEFAULT_INSTANCE;
        }

        @Override
        protected void wrapRaw(byte[] data, int off, int len) {
            raw.wrap(data, off, len);
        }

        @Override
        protected void clearRaw() {
            raw.initScratch();
        }

        @Override
        protected boolean isEmptyRaw() {
            return raw.rawLength() == 0 && raw.isClean();
        }

        @Override
        protected boolean isCleanOrSameSizeRaw() {
            return raw.isClean() || raw.isSameSizeDirtyOnly();
        }

        @Override
        protected int rawLength() {
            return raw.rawLength();
        }

        @Override
        public int writeToBuffer(byte[] target, int targetOffset) {
            return raw.writeToBuffer(target, targetOffset);
        }

        @Override
        public Utf8Slice cachedEncodedView() {
            int max = raw.maxSerializedSize();
            if (cacheBuf == null || cacheBuf.length < max) {
                cacheBuf = new byte[Math.max(max, 32)];
            }
            int len = raw.writeToBuffer(cacheBuf, 0);
            return encodedSlice.wrap(cacheBuf, 0, len);
        }

        @Override
        protected byte[] toByteArrayRaw() {
            return raw.toByteArray();
        }

        @Override
        public boolean isClean() {
            return raw.isClean();
        }

        @Override
        public boolean isScanned() {
            return raw.isScanned();
        }

        @Override
        public void validateDeep() {
            raw.validateDeep();
        }

        @Override
        protected MutableLineItem newEmptyInstance() {
            return new MutableLineItem();
        }

        @Override
        protected void mergeFromTypedMessage(MessageLite other) {
            if (other instanceof LineItemOrBuilder src) {
                mergeFromOrBuilder(src);
                return;
            }
            byte[] bytes = other.toByteArray();
            if (bytes.length > 0) {
                try {
                    mergeFrom(bytes, 0, bytes.length);
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalArgumentException(e);
                }
            }
        }

        void mergeFromOrBuilder(LineItemOrBuilder src) {
            if (src.getItemId() != 0L) setItemId(src.getItemId());
            String sku = src.getSku();
            if (!sku.isEmpty()) setSku(sku);
            if (src.getQuantity() != 0) setQuantity(src.getQuantity());
            if (src.getPriceCents() != 0L) setPriceCents(src.getPriceCents());
            String desc = src.getDescription();
            if (!desc.isEmpty()) setDescription(desc);
            byte[] unk = extractUnknowns(src);
            if (unk.length > 0) {
                try {
                    mergeFrom(unk, 0, unk.length);
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalArgumentException(e);
                }
            }
        }

        // ---- LineItemOrBuilder Getters ----

        @Override public long getItemId() { return raw.getItemId(); }
        @Override public String getSku() { return raw.getSku(); }
        @Override public ByteString getSkuBytes() { return sliceToByteString(raw.getSkuSlice(scratchSlice)); }
        @Override public int getQuantity() { return raw.getQuantity(); }
        @Override public long getPriceCents() { return raw.getPriceCents(); }
        @Override public String getDescription() { return raw.getDescription(); }
        @Override public ByteString getDescriptionBytes() { return sliceToByteString(raw.getDescriptionSlice(scratchSlice)); }

        // ---- Fluent Builder Setters ----

        public MutableLineItem setItemId(long v) { raw.setItemId(v); return this; }
        public MutableLineItem setSku(String v) { raw.setSku(v); return this; }
        public MutableLineItem setQuantity(int v) { raw.setQuantity(v); return this; }
        public MutableLineItem setPriceCents(long v) { raw.setPriceCents(v); return this; }
        public MutableLineItem setDescription(String v) { raw.setDescription(v); return this; }
    }

    // =========================================================================
    // 3. MutableOrderEnvelope (Message + Builder + OrBuilder)
    // =========================================================================

    public static final class MutableOrderEnvelope
            extends AbstractMutableCompatMessage<MutableOrderEnvelope>
            implements OrderEnvelopeOrBuilder {

        private static final MutableOrderEnvelope DEFAULT_INSTANCE = new MutableOrderEnvelope();

        private final RawOrderEnvelope raw = new RawOrderEnvelope();
        private final MutableUserProfile userWrapper = new MutableUserProfile(raw.user());
        private MutableLineItem[] itemWrappers = new MutableLineItem[128];
        private final Utf8Slice scratchSlice = new Utf8Slice();
        private final SliceConsumer payloadSetter = raw::setPayloadBytes;

        public MutableOrderEnvelope() {}

        public static MutableOrderEnvelope getDefaultInstance() {
            return DEFAULT_INSTANCE;
        }

        public static MutableOrderEnvelope newBuilder() {
            return new MutableOrderEnvelope();
        }

        public static MutableOrderEnvelope parseFrom(byte[] data) {
            MutableOrderEnvelope m = new MutableOrderEnvelope();
            m.raw.wrap(data, 0, data.length);
            return m;
        }

        public static MutableOrderEnvelope parseFrom(byte[] data, int off, int len) {
            MutableOrderEnvelope m = new MutableOrderEnvelope();
            m.raw.wrap(data, off, len);
            return m;
        }

        public static MutableOrderEnvelope parseFrom(ByteString data) throws InvalidProtocolBufferException {
            return new MutableOrderEnvelope().mergeFrom(data);
        }

        @Override
        public MutableOrderEnvelope getDefaultInstanceForType() {
            return DEFAULT_INSTANCE;
        }

        @Override
        protected void wrapRaw(byte[] data, int off, int len) {
            raw.wrap(data, off, len);
        }

        @Override
        protected void clearRaw() {
            raw.initScratch();
        }

        @Override
        protected boolean isEmptyRaw() {
            return raw.rawLength() == 0 && raw.isClean();
        }

        @Override
        protected boolean isCleanOrSameSizeRaw() {
            return raw.isClean() || raw.isSameSizeDirtyOnly();
        }

        @Override
        protected int rawLength() {
            return raw.rawLength();
        }

        @Override
        public int writeToBuffer(byte[] target, int targetOffset) {
            return raw.writeToBuffer(target, targetOffset);
        }

        @Override
        public Utf8Slice cachedEncodedView() {
            return raw.cachedEncodedView();
        }

        public int writeCachedToBuffer(byte[] target, int targetOffset) {
            return raw.writeCachedToBuffer(target, targetOffset);
        }

        public byte[] copyEncodedBytes() {
            return raw.copyEncodedBytes();
        }

        public long contentVersion() {
            return raw.contentVersion();
        }

        public boolean hasCachedEncoded() {
            return raw.hasCachedEncoded();
        }

        @Override
        protected byte[] toByteArrayRaw() {
            return raw.toByteArray();
        }

        @Override
        public boolean isClean() {
            return raw.isClean();
        }

        @Override
        public boolean isScanned() {
            return raw.isScanned();
        }

        @Override
        public void validateDeep() {
            raw.validateDeep();
        }

        @Override
        protected MutableOrderEnvelope newEmptyInstance() {
            return new MutableOrderEnvelope();
        }

        @Override
        protected void mergeFromTypedMessage(MessageLite other) {
            boolean userWasDecoded = raw.isUserDecoded();
            if (other instanceof OrderEnvelopeOrBuilder src) {
                if (src.getOrderId() != 0L) setOrderId(src.getOrderId());
                String buyer = src.getBuyerName();
                if (!buyer.isEmpty()) setBuyerName(buyer);
                if (src.getStatus() != 0) setStatus(src.getStatus());
                if (src.getUpdatedAtFixed64() != 0L) setUpdatedAtFixed64(src.getUpdatedAtFixed64());
                if (src.hasUser()) {
                    raw.ensureUserPresent();
                    getUserBuilder().mergeFromOrBuilder(src.getUserOrBuilder());
                }
                int n = src.getItemsCount();
                for (int i = 0; i < n; i++) {
                    addItemsBuilder().mergeFromOrBuilder(src.getItemsOrBuilder(i));
                }
                ByteString payload = src.getPayload();
                if (!payload.isEmpty()) setPayload(payload);
                String tok = src.getAuthToken();
                if (!tok.isEmpty()) setAuthToken(tok);
                String trace = src.getTraceId();
                if (!trace.isEmpty()) setTraceId(trace);
                if (src.getTotalCents() != 0L) setTotalCents(src.getTotalCents());
                byte[] unk = extractUnknowns(other);
                if (unk.length > 0) {
                    try {
                        mergeFrom(unk, 0, unk.length);
                    } catch (InvalidProtocolBufferException e) {
                        throw new IllegalArgumentException(e);
                    }
                    if (userWasDecoded || src.hasUser()) {
                        raw.user();
                    }
                }
                return;
            }
            byte[] bytes = other.toByteArray();
            if (bytes.length > 0) {
                try {
                    mergeFrom(bytes, 0, bytes.length);
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalArgumentException(e);
                }
                if (userWasDecoded) {
                    raw.user();
                }
            }
        }

        public RawOrderEnvelope raw() {
            return raw;
        }

        private MutableLineItem itemWrapperAt(int index, RawLineItem item) {
            if (index >= itemWrappers.length) {
                itemWrappers = Arrays.copyOf(itemWrappers, Math.max(index + 1, itemWrappers.length << 1));
            }
            MutableLineItem w = itemWrappers[index];
            if (w == null) {
                w = new MutableLineItem(item);
                itemWrappers[index] = w;
            } else {
                w.rebind(item);
            }
            return w;
        }

        // ---- OrderEnvelopeOrBuilder Getters ----

        @Override public long getOrderId() { return raw.getOrderId(); }
        @Override public String getBuyerName() { return raw.getBuyerName(); }
        @Override public ByteString getBuyerNameBytes() { return sliceToByteString(raw.getBuyerNameSlice()); }
        @Override public int getStatus() { return raw.getStatus(); }
        @Override public long getUpdatedAtFixed64() { return raw.getUpdatedAtFixed64(); }
        @Override public boolean hasUser() { return raw.hasUser(); }

        public MutableUserProfile getUser() {
            raw.user();
            return userWrapper;
        }

        @Override
        public UserProfileOrBuilder getUserOrBuilder() {
            return getUser();
        }

        public MutableUserProfile getUserBuilder() {
            raw.user();
            return userWrapper;
        }

        @Override
        public int getItemsCount() {
            return raw.getItemsCount();
        }

        public MutableLineItem getItems(int index) {
            return itemWrapperAt(index, raw.items(index));
        }

        @Override
        public LineItemOrBuilder getItemsOrBuilder(int index) {
            return getItems(index);
        }

        public MutableLineItem getItemsBuilder(int index) {
            return itemWrapperAt(index, raw.items(index));
        }

        @Override
        public List<? extends LineItemOrBuilder> getItemsOrBuilderList() {
            return new AbstractList<LineItemOrBuilder>() {
                @Override public LineItemOrBuilder get(int index) { return getItems(index); }
                @Override public int size() { return getItemsCount(); }
            };
        }

        @Override
        public ByteString getPayload() {
            return sliceToByteString(raw.getPayloadSlice(scratchSlice));
        }

        public int getPayloadLength() {
            return raw.getPayloadLength();
        }

        @Override public String getAuthToken() { return raw.getAuthToken(); }
        @Override public ByteString getAuthTokenBytes() { return sliceToByteString(raw.getAuthTokenSlice()); }
        @Override public String getTraceId() { return raw.getTraceId(); }
        @Override public ByteString getTraceIdBytes() { return sliceToByteString(raw.getTraceIdSlice()); }
        @Override public long getTotalCents() { return raw.getTotalCents(); }

        // ---- Fluent Builder Setters ----

        public MutableOrderEnvelope setOrderId(long v) { raw.setOrderId(v); return this; }
        public MutableOrderEnvelope setBuyerName(String v) { raw.setBuyerName(v); return this; }
        public MutableOrderEnvelope setStatus(int v) { raw.setStatus(v); return this; }
        public MutableOrderEnvelope setUpdatedAtFixed64(long v) { raw.setUpdatedAtFixed64(v); return this; }

        public MutableLineItem addItemsBuilder() {
            int idx = raw.getItemsCount();
            RawLineItem item = raw.addItem();
            return itemWrapperAt(idx, item);
        }

        public MutableOrderEnvelope setPayload(ByteString v) {
            extractByteString(v, payloadSetter);
            return this;
        }

        public MutableOrderEnvelope setPayloadBytes(byte[] bytes) {
            raw.setPayloadBytes(bytes, 0, bytes.length);
            return this;
        }

        public MutableOrderEnvelope setPayloadBytes(byte[] bytes, int off, int len) {
            raw.setPayloadBytes(bytes, off, len);
            return this;
        }

        public MutableOrderEnvelope setAuthToken(String v) { raw.setAuthToken(v); return this; }
        public MutableOrderEnvelope clearAuthToken() { raw.clearAuthToken(); return this; }
        public MutableOrderEnvelope setTraceId(String v) { raw.setTraceId(v); return this; }
        public MutableOrderEnvelope setTotalCents(long v) { raw.setTotalCents(v); return this; }
    }
}
