package io.lazyproto;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import com.google.protobuf.MessageLite;
import io.lazyproto.bench.proto.OrderEnvelope;
import io.lazyproto.bench.proto.UserProfile;
import io.lazyproto.model.MutableOrderProto.MutableLineItem;
import io.lazyproto.model.MutableOrderProto.MutableOrderEnvelope;
import io.lazyproto.model.MutableOrderProto.MutableUserProfile;
import io.lazyproto.model.OrderInterfaces.OrderEnvelopeOrBuilder;
import io.lazyproto.wire.Utf8Slice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full parity & contract verification for the non-thread-safe single-layer Java Compat mode
 * ({@link MutableOrderEnvelope}) against official {@code protoc 3.25.5} {@link OrderEnvelope}.
 */
public class MutableCompatParityTest {

    @Test
    @DisplayName("MutableCompat: Message/Builder/OrBuilder parity across A1-A6, B1-B4, unknown fields, and reuse")
    void testFullParityAgainstOfficialProtoc() throws Exception {
        byte[] complex = LazyProtoCorrectnessTest.createComplexOrderBytes(100, 4096);
        OrderEnvelope offOrig = OrderEnvelope.parseFrom(complex);

        // 1. Standard Message/Builder polymorphic usage (parseFrom -> toBuilder -> mutate -> build -> toByteArray)
        MutableOrderEnvelope m = MutableOrderEnvelope.parseFrom(complex);
        assertTrue(m instanceof Message);
        assertTrue(m instanceof Message.Builder);
        assertTrue(m instanceof OrderEnvelopeOrBuilder);
        assertSame(m, m.toBuilder(), "toBuilder() must return this with 0 alloc");
        assertSame(m, m.build(), "build() must return this with 0 alloc");

        // A1 partial read
        assertEquals(offOrig.getOrderId(), m.getOrderId());
        assertEquals(offOrig.getStatus(), m.getStatus());
        assertEquals(offOrig.getUser().getVipLevel(), m.getUserOrBuilder().getVipLevel());
        assertTrue(m.hasUser());
        assertEquals(offOrig.getBuyerNameBytes(), m.getBuyerNameBytes());
        assertEquals(offOrig.getPayload(), m.getPayload());

        // A2 unmodified passthrough (including unknown fields #50/#51)
        assertEquals(complex.length, m.getSerializedSize());
        assertArrayEquals(complex, m.toByteArray());
        assertEquals(ByteString.copyFrom(complex), m.toByteString());

        // writeTo(CodedOutputStream) and writeTo(OutputStream)
        byte[] cosBuf = new byte[m.getSerializedSize()];
        CodedOutputStream cos = CodedOutputStream.newInstance(cosBuf);
        m.writeTo(cos);
        cos.checkNoSpaceLeft();
        assertArrayEquals(complex, cosBuf);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        m.writeTo(baos);
        assertArrayEquals(complex, baos.toByteArray());

        // A3 + A4 + A5 + A6 mutations on reused single instance
        MutableOrderEnvelope reuse = MutableOrderEnvelope.newBuilder();
        byte[] outBuf = new byte[complex.length + 4096];

        // A3 fixed/same-size
        reuse.clear().mergeFrom(complex);
        reuse.toBuilder().setStatus(2).setUpdatedAtFixed64(1800000000123L);
        reuse.getUserBuilder().setScore(98.75);
        int a3Len = reuse.build().writeToBuffer(outBuf, 0);
        assertEquals(complex.length, a3Len);
        OrderEnvelope offA3 = offOrig.toBuilder()
                .setStatus(2)
                .setUpdatedAtFixed64(1800000000123L)
                .setUser(offOrig.getUser().toBuilder().setScore(98.75))
                .build();
        assertEquals(offA3, OrderEnvelope.parseFrom(java.util.Arrays.copyOf(outBuf, a3Len)));

        // A4 var-size string + nested city
        reuse.reuse(complex).setBuyerName("alexander_the_great_vip_buyer").setStatus(50000);
        reuse.getUserBuilder().setCity("SHANGHAI_PUDONG");
        int a4Len = reuse.build().writeToBuffer(outBuf, 0);
        OrderEnvelope decA4 = OrderEnvelope.parseFrom(java.util.Arrays.copyOf(outBuf, a4Len));
        assertEquals("alexander_the_great_vip_buyer", decA4.getBuyerName());
        assertEquals(50000, decA4.getStatus());
        assertEquals("SHANGHAI_PUDONG", decA4.getUser().getCity());
        assertEquals(2, decA4.getUnknownFields().asMap().size());

        // A5 mutate 1 of 100 items
        reuse.reuse(complex);
        reuse.getItemsBuilder(42).setQuantity(999).setDescription("UPDATED_ITEM_42_DESC");
        int a5Len = reuse.build().writeToBuffer(outBuf, 0);
        OrderEnvelope decA5 = OrderEnvelope.parseFrom(java.util.Arrays.copyOf(outBuf, a5Len));
        assertEquals(100, decA5.getItemsCount());
        assertEquals(999, decA5.getItems(42).getQuantity());
        assertEquals("UPDATED_ITEM_42_DESC", decA5.getItems(42).getDescription());
        assertEquals(offOrig.getItems(41), decA5.getItems(41));
        assertEquals(offOrig.getItems(43), decA5.getItems(43));

        // A6 redact auth_token + O5 cachedEncodedView fan-out + clone isolation
        reuse.reuse(complex).clearAuthToken();
        Utf8Slice v1 = reuse.cachedEncodedView();
        Utf8Slice v2 = reuse.cachedEncodedView();
        assertEquals(v1.length(), v2.length());
        assertSame(v1.array(), v2.array());
        MutableOrderEnvelope cloned = reuse.clone();
        reuse.setStatus(777); // mutating original must NOT corrupt cloned
        OrderEnvelope decCloned = OrderEnvelope.parseFrom(cloned.toByteArray());
        assertEquals("", decCloned.getAuthToken());
        assertEquals(offOrig.getStatus(), decCloned.getStatus());

        // B1 build from scratch (10 items) + ByteString payload + large->small isolation
        byte[] payload = new byte[64];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 3 + 1);
        reuse.clear()
                .setOrderId(9001L).setBuyerName("scratch_buyer").setStatus(1)
                .setUpdatedAtFixed64(1795497000123L).setPayload(ByteString.copyFrom(payload))
                .setAuthToken("tok").setTraceId("trc").setTotalCents(99000L);
        assertFalse(reuse.hasUser(), "hasUser must be false before mutating user on scratch instance");
        reuse.getUserBuilder().setUserId(88L).setCity("SH").setVipLevel(3).setScore(95.5).setEmail("a@b.c");
        assertTrue(reuse.hasUser());
        for (int i = 0; i < 10; i++) {
            reuse.addItemsBuilder().setItemId(100L + i).setSku("SKU-" + i).setQuantity(2).setPriceCents(500L).setDescription("D");
        }
        OrderEnvelope decB1 = OrderEnvelope.parseFrom(reuse.toByteArray());
        assertEquals(9001L, decB1.getOrderId());
        assertEquals("SH", decB1.getUser().getCity());
        assertEquals(10, decB1.getItemsCount());
        assertEquals("SKU-9", decB1.getItems(9).getSku());
        assertEquals(ByteString.copyFrom(payload), decB1.getPayload());

        // B2 full read parity vs official
        reuse.reuse(complex);
        assertEquals(JavaProtoJmhBenchmark.readOfficialBuilderFull(offOrig.toBuilder()),
                JavaProtoJmhBenchmark.readMutableCompatFull(reuse));

        // B3 full var-size mutate parity vs official (20 items)
        byte[] medium = LazyProtoCorrectnessTest.createComplexOrderBytes(20, 256);
        byte[] newPayload = new byte[128];
        for (int i = 0; i < newPayload.length; i++) newPayload[i] = (byte) (i * 7 + 3);
        OrderEnvelope.Builder offB3 = OrderEnvelope.parseFrom(medium).toBuilder();
        JavaProtoJmhBenchmark.mutateOfficialBuilderFull(offB3, newPayload);
        reuse.reuse(medium);
        JavaProtoJmhBenchmark.mutateMutableCompatFull(reuse, newPayload);
        assertEquals(offB3.build(), OrderEnvelope.parseFrom(reuse.toByteArray()));

        // Standalone nested MutableUserProfile
        MutableUserProfile u = MutableUserProfile.newBuilder().setUserId(7L).setCity("SZ").setVipLevel(5).build();
        assertEquals("SZ", MutableUserProfile.parseFrom(u.toByteArray()).getCity());
    }

    @Test
    @DisplayName("Issue #11-1, #11-2, #11-4, #11-5: Bound child reset, view aliasing, mergeFrom semantics, and GC pinning")
    void testIssue11RuntimeRegressions() throws Exception {
        // Issue #1: exact repro bytes -> user.user_id=11, user.city="OLD", item[0].sku="SKU", item[0].qty=1
        byte[] parentBytes = hex("080718032a07080b12034f4c443209080d1203534b551801");
        byte[] cityNewBytes = io.lazyproto.bench.proto.UserProfile.newBuilder().setCity("NEW").build().toByteArray();

        for (boolean preCache : new boolean[] {false, true}) {
            // (a) user.clear()
            MutableOrderEnvelope m1 = MutableOrderEnvelope.parseFrom(parentBytes);
            if (preCache) m1.cachedEncodedView();
            m1.getUserBuilder().clear();
            OrderEnvelope d1 = OrderEnvelope.parseFrom(m1.toByteArray());
            assertTrue(d1.hasUser());
            assertEquals(0L, d1.getUser().getUserId());
            assertEquals("", d1.getUser().getCity());
            assertArrayEquals(m1.toByteArray(), m1.copyEncodedBytes());

            // (b) user.mergeFrom(city="NEW")
            MutableOrderEnvelope m2 = MutableOrderEnvelope.parseFrom(parentBytes);
            if (preCache) m2.cachedEncodedView();
            m2.getUserBuilder().mergeFrom(cityNewBytes);
            OrderEnvelope d2 = OrderEnvelope.parseFrom(m2.toByteArray());
            assertEquals(11L, d2.getUser().getUserId());
            assertEquals("NEW", d2.getUser().getCity());
            assertArrayEquals(m2.toByteArray(), m2.copyEncodedBytes());

            // (c) user.reuse(city="NEW")
            MutableOrderEnvelope m3 = MutableOrderEnvelope.parseFrom(parentBytes);
            if (preCache) m3.cachedEncodedView();
            m3.getUserBuilder().reuse(cityNewBytes);
            OrderEnvelope d3 = OrderEnvelope.parseFrom(m3.toByteArray());
            assertEquals(0L, d3.getUser().getUserId());
            assertEquals("NEW", d3.getUser().getCity());
            assertArrayEquals(m3.toByteArray(), m3.copyEncodedBytes());

            // (d) items[0].clear()
            MutableOrderEnvelope m4 = MutableOrderEnvelope.parseFrom(parentBytes);
            if (preCache) m4.cachedEncodedView();
            m4.getItemsBuilder(0).clear();
            OrderEnvelope d4 = OrderEnvelope.parseFrom(m4.toByteArray());
            assertEquals(1, d4.getItemsCount());
            assertEquals("", d4.getItems(0).getSku());
            assertEquals(0, d4.getItems(0).getQuantity());
            assertArrayEquals(m4.toByteArray(), m4.copyEncodedBytes());
        }

        // Core RawOrderEnvelope public child wrap/initScratch also updates parent
        io.lazyproto.core.RawOrderEnvelope raw = new io.lazyproto.core.RawOrderEnvelope().wrap(parentBytes, 0, parentBytes.length);
        raw.cachedEncodedView();
        raw.user().wrap(new byte[] {8, 2}, 0, 2);
        OrderEnvelope dRaw = OrderEnvelope.parseFrom(raw.copyEncodedBytes());
        assertEquals(2L, dRaw.getUser().getUserId());
        assertEquals("", dRaw.getUser().getCity());

        // Issue #2: cachedEncodedView() on submessages must NOT be clobbered by getCityBytes()/getSkuBytes()
        MutableUserProfile up = MutableUserProfile.newBuilder().setUserId(11L).setCity("CITY").setVipLevel(3).build();
        Utf8Slice uView = up.cachedEncodedView();
        byte[] uExpected = java.util.Arrays.copyOfRange(uView.array(), uView.offset(), uView.offset() + uView.length());
        assertEquals("CITY", up.getCityBytes().toStringUtf8());
        assertArrayEquals(uExpected, java.util.Arrays.copyOfRange(uView.array(), uView.offset(), uView.offset() + uView.length()));

        MutableOrderEnvelope mItem = MutableOrderEnvelope.parseFrom(parentBytes);
        Utf8Slice iView = mItem.getItems(0).cachedEncodedView();
        byte[] iExpected = java.util.Arrays.copyOfRange(iView.array(), iView.offset(), iView.offset() + iView.length());
        assertEquals("SKU", mItem.getItems(0).getSkuBytes().toStringUtf8());
        assertArrayEquals(iExpected, java.util.Arrays.copyOfRange(iView.array(), iView.offset(), iView.offset() + iView.length()));

        // Issue #4a: CodedInputStream.newInstance(byte[]) without explicit limit (getBytesUntilLimit() == -1)
        byte[] status7 = new byte[] {0x18, 0x07};
        MutableOrderEnvelope mCis = MutableOrderEnvelope.newBuilder();
        mCis.mergeFrom(com.google.protobuf.CodedInputStream.newInstance(status7));
        assertEquals(7, mCis.getStatus());

        // Issue #4b: mergeFrom(Message) with explicit zero on wire (0x18 0x00) must NOT overwrite status=7
        MutableOrderEnvelope zeroSrc = MutableOrderEnvelope.parseFrom(new byte[] {0x18, 0x00});
        mCis.mergeFrom((Message) zeroSrc);
        assertEquals(7, mCis.getStatus());
        assertEquals(7, OrderEnvelope.parseFrom(mCis.toByteArray()).getStatus());

        // Issue #4c: self-merge duplicates repeated items (matching official protobuf-java)
        MutableOrderEnvelope mSelf = MutableOrderEnvelope.parseFrom(parentBytes);
        assertEquals(1, mSelf.getItemsCount());
        mSelf.mergeFrom((Message) mSelf);
        assertEquals(2, mSelf.getItemsCount());
        OrderEnvelope dSelf = OrderEnvelope.parseFrom(mSelf.toByteArray());
        assertEquals(2, dSelf.getItemsCount());
        assertEquals("SKU", dSelf.getItems(0).getSku());
        assertEquals("SKU", dSelf.getItems(1).getSku());

        // Issue #5: sliceExtractor must not retain historical large backing array after clear() / small reuse()
        byte[] bigPayload = new byte[65536];
        ByteString bigWire = OrderEnvelope.newBuilder().setPayload(ByteString.copyFrom(bigPayload)).build().toByteString();
        MutableOrderEnvelope mPin = MutableOrderEnvelope.newBuilder();
        mPin.mergeFrom(bigWire);
        assertEquals(65536, mPin.getPayloadLength());
        mPin.clear();
        java.lang.reflect.Field extField = io.lazyproto.runtime.AbstractMutableCompatMessage.class.getDeclaredField("sliceExtractor");
        extField.setAccessible(true);
        Object ext = extField.get(mPin);
        java.lang.reflect.Field bufField = ext.getClass().getDeclaredField("buf");
        bufField.setAccessible(true);
        assertNull(bufField.get(ext), "sliceExtractor must clear buf reference immediately after extraction");
    }

    @Test
    @DisplayName("Issue #13-1 & #13-2: Mode 2 empty submessage presence and submessage unknown-field preservation on mergeFrom")
    void testIssue13Mode2EmptySubmessagePresenceAndSubmessageUnknowns() throws Exception {
        // #13-1: Explicit empty user submessage (2a 00) merged from Mutable source via both Message & MessageLite
        byte[] emptyUserWire = hex("2a00");
        MutableOrderEnvelope emptyUserSrc = MutableOrderEnvelope.parseFrom(emptyUserWire);
        assertTrue(emptyUserSrc.hasUser());

        MutableOrderEnvelope dstMsg = MutableOrderEnvelope.newBuilder();
        dstMsg.mergeFrom((Message) emptyUserSrc);
        assertTrue(dstMsg.hasUser(), "mergeFrom(Message) must preserve explicit empty user presence");
        assertArrayEquals(emptyUserWire, dstMsg.toByteArray());

        MutableOrderEnvelope dstLite = MutableOrderEnvelope.newBuilder();
        dstLite.mergeFrom((MessageLite) emptyUserSrc);
        assertTrue(dstLite.hasUser(), "mergeFrom(MessageLite) must preserve explicit empty user presence");
        assertArrayEquals(emptyUserWire, dstLite.toByteArray());

        // Merging empty user into a target that ALREADY has a populated user must NOT clear existing fields
        MutableOrderEnvelope existing = MutableOrderEnvelope.newBuilder();
        existing.getUserBuilder().setCity("SH").setVipLevel(3);
        existing.mergeFrom((Message) emptyUserSrc);
        assertTrue(existing.hasUser());
        assertEquals("SH", existing.getUser().getCity());
        assertEquals(3, existing.getUser().getVipLevel());

        // Control: official source
        OrderEnvelope offEmptyUser = OrderEnvelope.parseFrom(emptyUserWire);
        MutableOrderEnvelope dstOff = MutableOrderEnvelope.newBuilder();
        dstOff.mergeFrom((Message) offEmptyUser);
        assertTrue(dstOff.hasUser());
        assertArrayEquals(emptyUserWire, dstOff.toByteArray());

        // #13-2a: Standalone MutableUserProfile mergeFrom preserves unknown fields (both Message & MessageLite)
        byte[] userWithUnk = hex("08073001"); // user_id=7, unknown field 6=1
        MutableUserProfile srcUser = MutableUserProfile.parseFrom(userWithUnk);

        MutableUserProfile dstUserMsg = MutableUserProfile.newBuilder();
        dstUserMsg.mergeFrom((Message) srcUser);
        assertArrayEquals(userWithUnk, dstUserMsg.toByteArray());

        MutableUserProfile dstUserLite = MutableUserProfile.newBuilder();
        dstUserLite.mergeFrom((MessageLite) srcUser);
        assertArrayEquals(userWithUnk, dstUserLite.toByteArray());

        // Target already has known field + existing unknown field 7=2 (38 02)
        MutableUserProfile dstUserNonEmpty = MutableUserProfile.parseFrom(hex("1202424a3802")); // city="BJ", unk 7=2
        dstUserNonEmpty.mergeFrom((Message) srcUser);
        UserProfile decUser = UserProfile.parseFrom(dstUserNonEmpty.toByteArray());
        assertEquals(7L, decUser.getUserId());
        assertEquals("BJ", decUser.getCity());
        assertEquals(1L, decUser.getUnknownFields().getField(6).getVarintList().get(0));
        assertEquals(2L, decUser.getUnknownFields().getField(7).getVarintList().get(0));

        // #13-2b: Standalone MutableLineItem mergeFrom preserves unknown fields
        byte[] itemWithUnk = hex("08033005"); // item_id=3, unknown field 6=5
        MutableLineItem srcItem = MutableLineItem.parseFrom(itemWithUnk);
        MutableLineItem dstItemMsg = MutableLineItem.newBuilder();
        dstItemMsg.mergeFrom((Message) srcItem);
        assertArrayEquals(itemWithUnk, dstItemMsg.toByteArray());
        MutableLineItem dstItemLite = MutableLineItem.newBuilder();
        dstItemLite.mergeFrom((MessageLite) srcItem);
        assertArrayEquals(itemWithUnk, dstItemLite.toByteArray());

        // #13-2c: Root MutableOrderEnvelope recursive merge of user + items preserves submessage unknowns
        // root1: user={city="BJ", unk 7=2}, items[0]={sku="A", unk 7=9}
        // root2: user={user_id=7, unk 6=1}, items[0]={item_id=3, unk 6=5}
        byte[] root1Wire = hex("2a061202424a380232051201413809");
        byte[] root2Wire = hex("2a0408073001320408033005");

        MutableOrderEnvelope mRoot = MutableOrderEnvelope.parseFrom(root1Wire);
        mRoot.mergeFrom((Message) MutableOrderEnvelope.parseFrom(root2Wire));
        OrderEnvelope actualMerged = OrderEnvelope.parseFrom(mRoot.toByteArray());

        OrderEnvelope expectedMerged = OrderEnvelope.parseFrom(root1Wire).toBuilder()
                .mergeFrom(OrderEnvelope.parseFrom(root2Wire))
                .build();
        assertEquals(expectedMerged, actualMerged,
                "Root Mode 2 recursive merge must match official protobuf-java including nested unknowns");

        // #14-1: Retained child user builder edited AFTER merging root unknown must NOT drop root fields/unknowns
        // Target: 08 07 2a 02 08 0b (order_id=7, user.user_id=11)
        // Source: 2a 02 18 03 58 01 (user.vip=3, root unknown field 11=1)
        byte[] tWire = hex("08072a02080b");
        byte[] sWire = hex("2a0218035801");
        OrderEnvelope.Builder offRef = OrderEnvelope.parseFrom(tWire).toBuilder();
        UserProfile.Builder offChild = offRef.getUserBuilder();
        offRef.mergeFrom(OrderEnvelope.parseFrom(sWire));
        offChild.setUserId(12);
        OrderEnvelope expectedRetained = offRef.build();

        for (boolean useMessageLite : new boolean[] {false, true}) {
            for (boolean primeCache : new boolean[] {false, true}) {
                MutableOrderEnvelope target = MutableOrderEnvelope.parseFrom(tWire);
                MutableUserProfile retainedChild = target.getUserBuilder();
                if (primeCache) {
                    assertTrue(target.cachedEncodedView().length() > 0);
                }
                MutableOrderEnvelope src = MutableOrderEnvelope.parseFrom(sWire);
                if (useMessageLite) {
                    target.mergeFrom((MessageLite) src);
                } else {
                    target.mergeFrom((Message) src);
                }
                retainedChild.setUserId(12);

                byte[] freshOut = target.toByteArray();
                Utf8Slice cachedView = target.cachedEncodedView();
                byte[] cachedOut = new byte[cachedView.length()];
                System.arraycopy(cachedView.array(), cachedView.offset(), cachedOut, 0, cachedOut.length);

                assertEquals(expectedRetained, OrderEnvelope.parseFrom(freshOut),
                        "Fresh output mismatch (lite=" + useMessageLite + ", primeCache=" + primeCache + ")");
                assertEquals(expectedRetained, OrderEnvelope.parseFrom(cachedOut),
                        "Cached output mismatch (lite=" + useMessageLite + ", primeCache=" + primeCache + ")");
            }
        }

        // Also verify when source has ONLY root unknown (no user) and retained child is mutated afterward
        MutableOrderEnvelope targetOnlyUnk = MutableOrderEnvelope.parseFrom(tWire);
        MutableUserProfile retainedOnlyUnk = targetOnlyUnk.getUserBuilder();
        targetOnlyUnk.mergeFrom((Message) MutableOrderEnvelope.parseFrom(hex("5801")));
        retainedOnlyUnk.setUserId(12);
        OrderEnvelope decOnlyUnk = OrderEnvelope.parseFrom(targetOnlyUnk.toByteArray());
        assertEquals(7L, decOnlyUnk.getOrderId());
        assertEquals(12L, decOnlyUnk.getUser().getUserId());
        assertEquals(1L, decOnlyUnk.getUnknownFields().getField(11).getVarintList().get(0));
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
