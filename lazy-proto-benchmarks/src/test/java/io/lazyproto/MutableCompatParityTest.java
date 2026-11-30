package io.lazyproto;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.Message;
import io.lazyproto.bench.proto.OrderEnvelope;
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
}
