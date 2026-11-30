package io.lazyproto.compiler;

import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse;
import io.lazyproto.bench.open.proto.KeyValue;
import io.lazyproto.bench.open.proto.Media;
import io.lazyproto.bench.open.proto.MediaContent;
import io.lazyproto.bench.open.proto.OtelExportTraceRequest;
import io.lazyproto.bench.open.proto.OtelResource;
import io.lazyproto.bench.open.proto.OtelResourceSpans;
import io.lazyproto.bench.open.proto.OtelScope;
import io.lazyproto.bench.open.proto.OtelScopeSpans;
import io.lazyproto.bench.open.proto.OtelSpan;
import io.lazyproto.bench.open.proto.PulsarMessageMetadata;
import io.lazyproto.bench.proto.LineItem;
import io.lazyproto.bench.proto.OrderEnvelope;
import io.lazyproto.bench.proto.UserProfile;
import io.lazyproto.core.LazyCoreMessage;
import io.lazyproto.core.WireTape;
import io.lazyproto.test.common.official.SharedMeta;
import io.lazyproto.test.common.official.SharedStatus;
import io.lazyproto.test.kitchensink.official.EmptyMsg;
import io.lazyproto.test.kitchensink.official.KeywordFields;
import io.lazyproto.test.kitchensink.official.KitchenSink;
import io.lazyproto.test.kitchensink.official.LeafDetail;
import io.lazyproto.test.kitchensink.official.TopColor;
import io.lazyproto.test.kitchensink.official.TreeNode;
import io.lazyproto.test.kitchensink.official.WideMessage;
import io.lazyproto.test.p2.official.Proto2Record;
import io.lazyproto.wire.Utf8Slice;
import io.lazyproto.wire.WireFormat;
import io.lazyproto.wire.WireWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of {@code protoc-gen-lazyproto} (Java Core target):
 * <ol>
 *   <li>Invokes real {@code protoc 3.25.5} (both via descriptor set and via real {@code --plugin} IPC).</li>
 *   <li>Compiles generated sources with ONLY {@code lazy-proto-core} on classpath (proving 0 protobuf deps).</li>
 *   <li>Differential-tests generated classes against official {@code protoc} across {@code order_envelope.proto},
 *       {@code open_benchmarks.proto}, and {@code kitchen_sink.proto} (all 15 scalars, optional, oneof, packed/unpacked,
 *       maps, cyclic messages, &gt;64 fields, high tags, unknown fields, and stateful fuzzing).</li>
 * </ol>
 */
public class JavaCoreCodegenEndToEndTest {

    private static Path protocBin;
    private static Path repoProtoDir;
    private static Path testProtoDir;
    private static Path coreClassesRoot;

    @BeforeAll
    static void locateToolchain() throws Exception {
        protocBin = Path.of(System.getProperty("lazyproto.protoc"));
        repoProtoDir = Path.of(System.getProperty("lazyproto.repo.proto"));
        testProtoDir = Path.of(System.getProperty("lazyproto.test.proto"));
        assertTrue(Files.isExecutable(protocBin), "protoc binary must be executable: " + protocBin);
        coreClassesRoot = Path.of(WireTape.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    // =========================================================================
    // 1. Real protoc --plugin IPC + Configurable Naming / Single-File Tests
    // =========================================================================

    @Test
    @DisplayName("Real protoc --plugin=protoc-gen-lazyproto IPC generates zero-dep compilable code with custom prefix/suffix/package")
    void testRealProtocPluginInvocationAndConfigurableOptions(@TempDir Path tmp) throws Exception {
        Path pluginScript = createProtocPluginLauncher(tmp);
        Path genDir = tmp.resolve("gen-src");
        Files.createDirectories(genDir);

        String opts = "target=java_core,java_package_suffix=.customgen,class_prefix=Gen,class_suffix=Core,java_multiple_files=false,outer_class_suffix=Bundle";
        runProtoc(
                "--plugin=protoc-gen-lazyproto=" + pluginScript,
                "--proto_path=" + repoProtoDir,
                "--lazyproto_out=" + opts + ":" + genDir,
                repoProtoDir.resolve("order_envelope.proto").toString()
        );

        Path outerFile = genDir.resolve("io/lazyproto/bench/proto/customgen/OfficialOrderProtoBundle.java");
        assertTrue(Files.exists(outerFile), "Expected single outer file: " + outerFile);
        String src = Files.readString(outerFile);
        assertFalse(src.contains("com.google.protobuf"), "Generated Java Core must NOT reference com.google.protobuf");
        assertTrue(src.contains("public static final class GenOrderEnvelopeCore"));
        assertTrue(src.contains("public static final class GenUserProfileCore"));
        assertTrue(src.contains("public static final class GenLineItemCore"));

        // Compile with ONLY lazy-proto-core on classpath!
        Path classesDir = compileWithCoreOnly(List.of(outerFile), tmp.resolve("classes"));
        try (URLClassLoader cl = new URLClassLoader(
                new URL[] { classesDir.toUri().toURL(), coreClassesRoot.toUri().toURL() },
                ClassLoader.getPlatformClassLoader())) {
            Class<?> envCls = cl.loadClass("io.lazyproto.bench.proto.customgen.OfficialOrderProtoBundle$GenOrderEnvelopeCore");
            Object env = envCls.getDeclaredConstructor().newInstance();
            invoke(env, "initScratch");
            invoke(env, "setOrderId", new Class<?>[]{long.class}, 987654321L);
            invoke(env, "setBuyerName", new Class<?>[]{String.class}, "alice-上海");
            byte[] wire = (byte[]) invoke(env, "toByteArray");

            OrderEnvelope dec = OrderEnvelope.parseFrom(wire);
            assertEquals(987654321L, dec.getOrderId());
            assertEquals("alice-上海", dec.getBuyerName());
        }
    }

    // =========================================================================
    // 2. OrderEnvelope Parity (FP0, FP1, FP2, Unknown Preserve vs Drop, Split Sub)
    // =========================================================================

    @Test
    @DisplayName("Generated OrderEnvelope matches official protoc across FP0/FP1/FP2, unknown_fields=preserve|drop, and split submessages")
    void testOrderEnvelopeParityAndUnknownFieldsMode(@TempDir Path tmp) throws Exception {
        // Build preserve & drop variants
        ClassLoader preserveCl = generateAndCompile(tmp.resolve("preserve"),
                List.of(repoProtoDir.resolve("order_envelope.proto")),
                "target=java_core,java_package_suffix=.genpreserve,class_prefix=Raw,unknown_fields=preserve");
        ClassLoader dropCl = generateAndCompile(tmp.resolve("drop"),
                List.of(repoProtoDir.resolve("order_envelope.proto")),
                "target=java_core,java_package_suffix=.gendrop,class_prefix=Raw,unknown_fields=drop");

        OrderEnvelope official = OrderEnvelope.newBuilder()
                .setOrderId(10001L)
                .setBuyerName("bob")
                .setStatus(-42)
                .setUpdatedAtFixed64(0x1122334455667788L)
                .setUser(UserProfile.newBuilder().setUserId(77L).setCity("Tokyo").setVipLevel(5).setScore(99.5).setEmail("a@b.c"))
                .addItems(LineItem.newBuilder().setItemId(1).setSku("SKU-01").setQuantity(3).setPriceCents(1999).setDescription("desc1"))
                .addItems(LineItem.newBuilder().setItemId(2).setSku("SKU-02").setQuantity(-7).setPriceCents(2999).setDescription("desc2"))
                .setPayload(ByteString.copyFrom(new byte[]{1, 2, 3, 4, 5}))
                .setAuthToken("secret-token")
                .setTraceId("trace-001")
                .setTotalCents(8888L)
                .setUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(50, UnknownFieldSet.Field.newBuilder().addVarint(12345L).build())
                        .build())
                .build();
        byte[] wire = official.toByteArray();

        // Preserve mode
        Class<?> envCls = preserveCl.loadClass("io.lazyproto.bench.proto.genpreserve.RawOrderEnvelope");
        LazyCoreMessage env = (LazyCoreMessage) envCls.getDeclaredConstructor().newInstance();
        env.wrap(wire, 0, wire.length);
        assertFalse(env.isScanned());
        assertEquals(10001L, invoke(env, "getOrderId"));
        assertTrue(env.isClean());
        // FP0 passthrough preserves unknown field 50
        assertArrayEquals(wire, env.toByteArray());

        // FP1 same-size patch (fixed64 + negative int32 -> negative int32 + nested city same len + item[1] sku same len)
        invoke(env, "setUpdatedAtFixed64", new Class<?>[]{long.class}, 0xAABBCCDDEEFF0011L);
        invoke(env, "setStatus", new Class<?>[]{int.class}, -99);
        Object user = invoke(env, "user");
        invoke(user, "setCity", new Class<?>[]{String.class}, "Paris");
        Object item1 = invoke(env, "items", new Class<?>[]{int.class}, 1);
        invoke(item1, "setSku", new Class<?>[]{String.class}, "SKU-99");
        assertTrue(env.isSameSizeDirtyOnly(), "Same-size edits across root + user + item[1] must trigger FP1");
        byte[] fp1Bytes = env.toByteArray();
        assertEquals(wire.length, fp1Bytes.length);
        OrderEnvelope fp1Dec = OrderEnvelope.parseFrom(fp1Bytes);
        assertEquals(0xAABBCCDDEEFF0011L, fp1Dec.getUpdatedAtFixed64());
        assertEquals(-99, fp1Dec.getStatus());
        assertEquals("Paris", fp1Dec.getUser().getCity());
        assertEquals("SKU-99", fp1Dec.getItems(1).getSku());
        assertTrue(fp1Dec.getUnknownFields().hasField(50), "FP1 must preserve unknown field 50");

        // FP2 var-size + clear auth_token + add item
        invoke(env, "clearAuthToken");
        invoke(env, "setBuyerName", new Class<?>[]{String.class}, "charlie-long-name");
        Object newItem = invoke(env, "addItems");
        invoke(newItem, "setItemId", new Class<?>[]{long.class}, 3L);
        invoke(newItem, "setSku", new Class<?>[]{String.class}, "SKU-03");
        assertFalse(env.isSameSizeDirtyOnly());
        OrderEnvelope fp2Dec = OrderEnvelope.parseFrom(env.toByteArray());
        assertEquals("", fp2Dec.getAuthToken());
        assertEquals("charlie-long-name", fp2Dec.getBuyerName());
        assertEquals(3, fp2Dec.getItemsCount());
        assertEquals("SKU-03", fp2Dec.getItems(2).getSku());
        assertTrue(fp2Dec.getUnknownFields().hasField(50), "FP2 preserve mode keeps unknown field 50");

        // Split submessage segments on wire (field 5 appears twice)
        byte[] seg1 = OrderEnvelope.newBuilder().setUser(UserProfile.newBuilder().setUserId(11L).setCity("Old")).build().toByteArray();
        byte[] seg2 = OrderEnvelope.newBuilder().setUser(UserProfile.newBuilder().setCity("NewCity").setVipLevel(9)).build().toByteArray();
        byte[] mergedWire = concat(seg1, seg2);
        env.wrap(mergedWire, 0, mergedWire.length);
        Object splitUser = invoke(env, "user");
        assertEquals(11L, invoke(splitUser, "getUserId"));
        assertEquals("NewCity", invoke(splitUser, "getCity"));
        assertEquals(9, invoke(splitUser, "getVipLevel"));
        invoke(splitUser, "setVipLevel", new Class<?>[]{int.class}, 10);
        assertFalse(env.isSameSizeDirtyOnly(), "Mutating multi-segment submessage must not use FP1");
        OrderEnvelope splitDec = OrderEnvelope.parseFrom(env.toByteArray());
        assertEquals(11L, splitDec.getUser().getUserId());
        assertEquals("NewCity", splitDec.getUser().getCity());
        assertEquals(10, splitDec.getUser().getVipLevel());

        // Drop mode removes unknown field 50
        Class<?> dropCls = dropCl.loadClass("io.lazyproto.bench.proto.gendrop.RawOrderEnvelope");
        LazyCoreMessage dropEnv = (LazyCoreMessage) dropCls.getDeclaredConstructor().newInstance();
        dropEnv.wrap(wire, 0, wire.length);
        assertEquals(10001L, invoke(dropEnv, "getOrderId")); // trigger scan
        assertFalse(dropEnv.isClean(), "Drop mode marks unknown field deleted");
        OrderEnvelope dropDec = OrderEnvelope.parseFrom(dropEnv.toByteArray());
        assertFalse(dropDec.getUnknownFields().hasField(50), "Drop mode must strip unknown field 50");
        assertEquals(official.toBuilder().setUnknownFields(UnknownFieldSet.getDefaultInstance()).build(), dropDec);
    }

    // =========================================================================
    // 3. Open Benchmarks Schema (MediaContent, Pulsar, 4-level Deep OTel)
    // =========================================================================

    @Test
    @DisplayName("Generated open_benchmarks.proto classes (MediaContent, Pulsar, 4-level OTel) match official protoc")
    void testOpenBenchmarksSchemaParity(@TempDir Path tmp) throws Exception {
        ClassLoader cl = generateAndCompile(tmp,
                List.of(repoProtoDir.resolve("open_benchmarks.proto")),
                "target=java_core,java_package_suffix=.lazy,class_prefix=Lazy");

        // 4-level deep OpenTelemetry trace PII redaction
        OtelExportTraceRequest officialOtel = OtelExportTraceRequest.newBuilder()
                .addResourceSpans(OtelResourceSpans.newBuilder()
                        .setResource(OtelResource.newBuilder()
                                .addAttributes(KeyValue.newBuilder().setKey("service.name").setValue("checkout")))
                        .addScopeSpans(OtelScopeSpans.newBuilder()
                                .setScope(OtelScope.newBuilder().setName("otel.http").setVersion("1.2"))
                                .addSpans(OtelSpan.newBuilder()
                                        .setName("POST /pay")
                                        .setStartTimeUnixNano(1000L)
                                        .setEndTimeUnixNano(2500L)
                                        .addAttributes(KeyValue.newBuilder().setKey("user.email").setValue("alice@example.com"))
                                        .addAttributes(KeyValue.newBuilder().setKey("http.status").setValue("200")))))
                .build();
        byte[] otelWire = officialOtel.toByteArray();

        Class<?> otelCls = cl.loadClass("io.lazyproto.bench.open.proto.lazy.LazyOtelExportTraceRequest");
        LazyCoreMessage otel = (LazyCoreMessage) otelCls.getDeclaredConstructor().newInstance();
        otel.wrap(otelWire, 0, otelWire.length);

        Object rs0 = invoke(otel, "resourceSpans", new Class<?>[]{int.class}, 0);
        Object ss0 = invoke(rs0, "scopeSpans", new Class<?>[]{int.class}, 0);
        Object sp0 = invoke(ss0, "spans", new Class<?>[]{int.class}, 0);
        Object attr0 = invoke(sp0, "attributes", new Class<?>[]{int.class}, 0);
        assertEquals("user.email", invoke(attr0, "getKey"));
        invoke(attr0, "setValue", new Class<?>[]{String.class}, "[REDACTED]");
        Object res = invoke(rs0, "resource");
        Object addedAttr = invoke(res, "addAttributes");
        invoke(addedAttr, "setKey", new Class<?>[]{String.class}, "env");
        invoke(addedAttr, "setValue", new Class<?>[]{String.class}, "prod");

        OtelExportTraceRequest decOtel = OtelExportTraceRequest.parseFrom(otel.toByteArray());
        assertEquals("[REDACTED]", decOtel.getResourceSpans(0).getScopeSpans(0).getSpans(0).getAttributes(0).getValue());
        assertEquals("200", decOtel.getResourceSpans(0).getScopeSpans(0).getSpans(0).getAttributes(1).getValue());
        assertEquals(2, decOtel.getResourceSpans(0).getResource().getAttributesCount());
        assertEquals("prod", decOtel.getResourceSpans(0).getResource().getAttributes(1).getValue());

        // MediaContent with nested enum + repeated string
        MediaContent mcOff = MediaContent.newBuilder()
                .setMedia(Media.newBuilder()
                        .setUri("http://example.com")
                        .setTitle("old-title")
                        .setPlayer(Media.Player.FLASH)
                        .addPerson("Alice")
                        .addPerson("Bob"))
                .build();
        Class<?> mcCls = cl.loadClass("io.lazyproto.bench.open.proto.lazy.LazyMediaContent");
        LazyCoreMessage mc = (LazyCoreMessage) mcCls.getDeclaredConstructor().newInstance();
        mc.wrap(mcOff.toByteArray(), 0, mcOff.toByteArray().length);
        Object media = invoke(mc, "media");
        assertEquals("FLASH", invoke(media, "getPlayer").toString());
        assertEquals("Alice", invoke(media, "getPerson", new Class<?>[]{int.class}, 0));
        invoke(media, "setPerson", new Class<?>[]{int.class, String.class}, 1, "Boz"); // same length -> FP1!
        assertTrue(mc.isSameSizeDirtyOnly(), "Same-size repeated string edit inside child must hit FP1");
        MediaContent mcDec = MediaContent.parseFrom(mc.toByteArray());
        assertEquals("Boz", mcDec.getMedia().getPerson(1));
        assertEquals(Media.Player.FLASH, mcDec.getMedia().getPlayer());

        // Pulsar metadata
        PulsarMessageMetadata pmOff = PulsarMessageMetadata.newBuilder()
                .setProducerName("p1")
                .setSequenceId(42L)
                .setDeliverAtTime(-100L)
                .build();
        Class<?> pmCls = cl.loadClass("io.lazyproto.bench.open.proto.lazy.LazyPulsarMessageMetadata");
        LazyCoreMessage pm = (LazyCoreMessage) pmCls.getDeclaredConstructor().newInstance();
        pm.wrap(pmOff.toByteArray(), 0, pmOff.toByteArray().length);
        invoke(pm, "setReplicatedFrom", new Class<?>[]{String.class}, "us-west");
        PulsarMessageMetadata pmDec = PulsarMessageMetadata.parseFrom(pm.toByteArray());
        assertEquals("us-west", pmDec.getReplicatedFrom());
        assertEquals(-100L, pmDec.getDeliverAtTime());
    }

    // =========================================================================
    // 4. Kitchen-Sink Full Feature Parity + Stateful Differential Fuzzing
    // =========================================================================

    @Test
    @DisplayName("KitchenSink covers all 15 scalars, optional, oneof, packed/unpacked, maps, cycles, >64 fields, high tags, keywords, and eager leaf")
    void testKitchenSinkAllFeaturesAndDifferentialFuzz(@TempDir Path tmp) throws Exception {
        ClassLoader cl = generateAndCompile(tmp,
                List.of(testProtoDir.resolve("kitchen_sink.proto")),
                "target=java_core,java_package=io.lazyproto.test.kitchensink.gen");

        // --- A. All 15 scalars + edge values + proto3 optional zeros + high tags ---
        Class<?> ksCls = cl.loadClass("io.lazyproto.test.kitchensink.gen.KitchenSink");
        LazyCoreMessage ks = (LazyCoreMessage) ksCls.getDeclaredConstructor().newInstance();
        ks.initScratch();

        invoke(ks, "setVInt32", new Class<?>[]{int.class}, Integer.MIN_VALUE);
        invoke(ks, "setVInt64", new Class<?>[]{long.class}, Long.MIN_VALUE);
        invoke(ks, "setVUint32", new Class<?>[]{int.class}, -1); // 0xFFFFFFFF unsigned!
        invoke(ks, "setVUint64", new Class<?>[]{long.class}, -1L);
        invoke(ks, "setVSint32", new Class<?>[]{int.class}, Integer.MIN_VALUE);
        invoke(ks, "setVSint64", new Class<?>[]{long.class}, Long.MIN_VALUE);
        invoke(ks, "setVFixed32", new Class<?>[]{int.class}, 0xDEADBEEF);
        invoke(ks, "setVFixed64", new Class<?>[]{long.class}, 0x0123456789ABCDEFL);
        invoke(ks, "setVSfixed32", new Class<?>[]{int.class}, -123456);
        invoke(ks, "setVSfixed64", new Class<?>[]{long.class}, -9876543210L);
        invoke(ks, "setVBool", new Class<?>[]{boolean.class}, true);
        invoke(ks, "setVFloat", new Class<?>[]{float.class}, -3.25f);
        invoke(ks, "setVDouble", new Class<?>[]{double.class}, Double.POSITIVE_INFINITY);
        invoke(ks, "setVString", new Class<?>[]{String.class}, "Hello 世界 🚀");
        invoke(ks, "setVBytes", new Class<?>[]{byte[].class}, (Object) new byte[]{0, 1, -1, 127});
        invoke(ks, "setVTopEnumValue", new Class<?>[]{int.class}, 999); // unknown open proto3 enum
        invoke(ks, "setVNestedEnumValue", new Class<?>[]{int.class}, 2);

        // Proto3 optional explicitly set to ZERO / EMPTY values!
        invoke(ks, "setOptInt32", new Class<?>[]{int.class}, 0);
        invoke(ks, "setOptString", new Class<?>[]{String.class}, "");
        invoke(ks, "setOptBool", new Class<?>[]{boolean.class}, false);
        invoke(ks, "setOptBytes", new Class<?>[]{byte[].class}, (Object) new byte[0]);

        // High field numbers (multi-byte tags up to 536870911)
        invoke(ks, "setHighTagField", new Class<?>[]{long.class}, 7777777L);
        invoke(ks, "setMaxTagField", new Class<?>[]{String.class}, "max-field-num");

        // Packed & unpacked repeated primitives
        invoke(ks, "addRepInt32Packed", new Class<?>[]{int.class}, -1);
        invoke(ks, "addRepInt32Packed", new Class<?>[]{int.class}, 0);
        invoke(ks, "addRepInt32Packed", new Class<?>[]{int.class}, Integer.MAX_VALUE);
        invoke(ks, "addRepInt32Unpacked", new Class<?>[]{int.class}, -5);
        invoke(ks, "addRepInt32Unpacked", new Class<?>[]{int.class}, 42);
        invoke(ks, "addRepSint64", new Class<?>[]{long.class}, Long.MIN_VALUE);
        invoke(ks, "addRepSint64", new Class<?>[]{long.class}, 1234567890123L);
        invoke(ks, "addRepFixed64", new Class<?>[]{long.class}, 999L);
        invoke(ks, "addRepFloat", new Class<?>[]{float.class}, 1.5f);
        invoke(ks, "addRepDouble", new Class<?>[]{double.class}, -2.75d);
        invoke(ks, "addRepBool", new Class<?>[]{boolean.class}, true);
        invoke(ks, "addRepBool", new Class<?>[]{boolean.class}, false);
        invoke(ks, "addRepEnumValue", new Class<?>[]{int.class}, 1);
        invoke(ks, "addRepEnumValue", new Class<?>[]{int.class}, 3);
        invoke(ks, "addRepString", new Class<?>[]{String.class}, "alpha");
        invoke(ks, "addRepString", new Class<?>[]{String.class}, "beta");
        invoke(ks, "addRepBytes", new Class<?>[]{byte[].class}, (Object) new byte[]{9, 8});

        // Maps
        invoke(ks, "putMapStrInt64", new Class<?>[]{String.class, long.class}, "k1", 100L);
        invoke(ks, "putMapStrInt64", new Class<?>[]{String.class, long.class}, "k2", -200L);
        invoke(ks, "putMapStrInt64", new Class<?>[]{String.class, long.class}, "k1", 300L); // overwrite!
        invoke(ks, "putMapInt32Str", new Class<?>[]{int.class, String.class}, 7, "seven");
        Object mapValMsg = invoke(ks, "putMapStrMsg", new Class<?>[]{String.class}, "m1");
        invoke(mapValMsg, "setCode", new Class<?>[]{int.class}, 404);
        invoke(mapValMsg, "setLabel", new Class<?>[]{String.class}, "not-found");

        // Empty submessage (explicit presence)
        invoke(ks, "mutableEmptyMsg");

        // Cyclic TreeNode 4 levels deep
        Object root = invoke(ks, "tree");
        invoke(root, "setId", new Class<?>[]{int.class}, 1);
        Object left = invoke(root, "left");
        invoke(left, "setId", new Class<?>[]{int.class}, 2);
        Object leftRight = invoke(left, "right");
        invoke(leftRight, "setId", new Class<?>[]{int.class}, 3);
        invoke(leftRight, "setName", new Class<?>[]{String.class}, "deep-leaf");

        byte[] ksWire = ks.toByteArray();
        KitchenSink offDec = KitchenSink.parseFrom(ksWire);

        assertEquals(Integer.MIN_VALUE, offDec.getVInt32());
        assertEquals(Long.MIN_VALUE, offDec.getVInt64());
        assertEquals(-1, offDec.getVUint32());
        assertEquals(-1L, offDec.getVUint64());
        assertEquals(Integer.MIN_VALUE, offDec.getVSint32());
        assertEquals(Long.MIN_VALUE, offDec.getVSint64());
        assertEquals(0xDEADBEEF, offDec.getVFixed32());
        assertEquals(0x0123456789ABCDEFL, offDec.getVFixed64());
        assertEquals(-123456, offDec.getVSfixed32());
        assertEquals(-9876543210L, offDec.getVSfixed64());
        assertTrue(offDec.getVBool());
        assertEquals(-3.25f, offDec.getVFloat());
        assertEquals(Double.POSITIVE_INFINITY, offDec.getVDouble());
        assertEquals("Hello 世界 🚀", offDec.getVString());
        assertArrayEquals(new byte[]{0, 1, -1, 127}, offDec.getVBytes().toByteArray());
        assertEquals(999, offDec.getVTopEnumValue());
        assertEquals(KitchenSink.NestedMode.MODE_SAFE, offDec.getVNestedEnum());

        // Verify explicit optional presence of zero/empty values!
        assertTrue(offDec.hasOptInt32());
        assertEquals(0, offDec.getOptInt32());
        assertTrue(offDec.hasOptString());
        assertEquals("", offDec.getOptString());
        assertTrue(offDec.hasOptBool());
        assertFalse(offDec.getOptBool());
        assertTrue(offDec.hasOptBytes());
        assertEquals(0, offDec.getOptBytes().size());

        assertEquals(7777777L, offDec.getHighTagField());
        assertEquals("max-field-num", offDec.getMaxTagField());

        assertEquals(List.of(-1, 0, Integer.MAX_VALUE), offDec.getRepInt32PackedList());
        assertEquals(List.of(-5, 42), offDec.getRepInt32UnpackedList());
        assertEquals(List.of(Long.MIN_VALUE, 1234567890123L), offDec.getRepSint64List());
        assertEquals(List.of(999L), offDec.getRepFixed64List());
        assertEquals(List.of(1.5f), offDec.getRepFloatList());
        assertEquals(List.of(-2.75d), offDec.getRepDoubleList());
        assertEquals(List.of(true, false), offDec.getRepBoolList());
        assertEquals(List.of(TopColor.COLOR_RED, TopColor.COLOR_BLUE), offDec.getRepEnumList());
        assertEquals(List.of("alpha", "beta"), offDec.getRepStringList());
        assertArrayEquals(new byte[]{9, 8}, offDec.getRepBytes(0).toByteArray());

        assertEquals(2, offDec.getMapStrInt64Count());
        assertEquals(300L, offDec.getMapStrInt64OrThrow("k1"));
        assertEquals(-200L, offDec.getMapStrInt64OrThrow("k2"));
        assertEquals("seven", offDec.getMapInt32StrOrThrow(7));
        assertEquals(404, offDec.getMapStrMsgOrThrow("m1").getCode());
        assertEquals("not-found", offDec.getMapStrMsgOrThrow("m1").getLabel());

        assertTrue(offDec.hasEmptyMsg());
        assertEquals(1, offDec.getTree().getId());
        assertEquals(2, offDec.getTree().getLeft().getId());
        assertEquals(3, offDec.getTree().getLeft().getRight().getId());
        assertEquals("deep-leaf", offDec.getTree().getLeft().getRight().getName());

        // --- B. Roundtrip read back + oneof transitions + wire-level oneof shadowing ---
        ks.wrap(ksWire, 0, ksWire.length);
        assertEquals(Integer.MIN_VALUE, invoke(ks, "getVSint32"));
        assertEquals(-1, invoke(ks, "getVUint32"));
        assertTrue((boolean) invoke(ks, "hasOptInt32"));
        assertEquals(0, invoke(ks, "getOptInt32"));
        assertEquals(300L, invoke(ks, "getMapStrInt64", new Class<?>[]{String.class}, "k1"));
        assertEquals(2, invoke(ks, "getMapStrInt64Count"));
        invoke(ks, "removeMapStrInt64", new Class<?>[]{String.class}, "k2");
        assertEquals(1, invoke(ks, "getMapStrInt64Count"));
        assertFalse((boolean) invoke(ks, "containsMapStrInt64", new Class<?>[]{String.class}, "k2"));

        // Oneof transitions: int -> str -> msg -> enum -> clear
        invoke(ks, "setChoiceInt", new Class<?>[]{int.class}, 0); // explicit presence in oneof!
        assertEquals("CHOICE_INT", invoke(ks, "getChoiceCase").toString());
        assertEquals(KitchenSink.ChoiceCase.CHOICE_INT, KitchenSink.parseFrom(ks.toByteArray()).getChoiceCase());
        invoke(ks, "setChoiceStr", new Class<?>[]{String.class}, "chosen");
        assertEquals("CHOICE_STR", invoke(ks, "getChoiceCase").toString());
        assertFalse((boolean) invoke(ks, "hasChoiceInt"));
        assertEquals("chosen", KitchenSink.parseFrom(ks.toByteArray()).getChoiceStr());
        Object cMsg = invoke(ks, "mutableChoiceMsg");
        invoke(cMsg, "setCode", new Class<?>[]{int.class}, 55);
        assertEquals("CHOICE_MSG", invoke(ks, "getChoiceCase").toString());
        assertEquals(55, KitchenSink.parseFrom(ks.toByteArray()).getChoiceMsg().getCode());
        invoke(ks, "clearChoice");
        assertEquals("CHOICE_NOT_SET", invoke(ks, "getChoiceCase").toString());
        assertEquals(KitchenSink.ChoiceCase.CHOICE_NOT_SET, KitchenSink.parseFrom(ks.toByteArray()).getChoiceCase());

        // Wire-level oneof shadowing (choice_int followed by choice_str on wire)
        byte[] w1 = KitchenSink.newBuilder().setChoiceInt(123).build().toByteArray();
        byte[] w2 = KitchenSink.newBuilder().setChoiceStr("winner").build().toByteArray();
        byte[] oneofShadowWire = concat(w1, w2);
        ks.wrap(oneofShadowWire, 0, oneofShadowWire.length);
        assertEquals("CHOICE_STR", invoke(ks, "getChoiceCase").toString());
        assertEquals("winner", invoke(ks, "getChoiceStr"));
        assertFalse((boolean) invoke(ks, "hasChoiceInt"));
        invoke(ks, "setChoiceStr", new Class<?>[]{String.class}, "win222"); // same length, but shadowed!
        assertFalse(ks.isSameSizeDirtyOnly(), "Shadowed oneof entry must disable FP1");
        assertEquals("win222", KitchenSink.parseFrom(ks.toByteArray()).getChoiceStr());

        // --- C. Mixed packed + unpacked wire chunks for repeated int32 ---
        byte[] mixedPacked = new byte[32];
        WireWriter ww = new WireWriter(mixedPacked, 0);
        // Unpacked element 10
        ww.writeTag(40, WireFormat.WIRETYPE_VARINT);
        ww.writeVarint32(10);
        // Packed chunk [20, -30]
        int payloadLen = WireWriter.varint32Size(20) + WireWriter.varint32Size(-30);
        ww.writeTag(40, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        ww.writeUInt32(payloadLen);
        ww.writeVarint32(20);
        ww.writeVarint32(-30);
        byte[] mixedWire = Arrays.copyOf(mixedPacked, ww.position());
        ks.wrap(mixedWire, 0, mixedWire.length);
        assertEquals(3, invoke(ks, "getRepInt32PackedCount"));
        assertEquals(10, invoke(ks, "getRepInt32Packed", new Class<?>[]{int.class}, 0));
        assertEquals(20, invoke(ks, "getRepInt32Packed", new Class<?>[]{int.class}, 1));
        assertEquals(-30, invoke(ks, "getRepInt32Packed", new Class<?>[]{int.class}, 2));
        invoke(ks, "setRepInt32Packed", new Class<?>[]{int.class, int.class}, 1, 99);
        assertEquals(List.of(10, 99, -30), KitchenSink.parseFrom(ks.toByteArray()).getRepInt32PackedList());

        // --- D. Duplicate map keys on wire (last-one-wins) ---
        byte[] mDup1 = KitchenSink.newBuilder().putMapStrInt64("dup", 1L).putMapStrInt64("keep", 2L).build().toByteArray();
        byte[] mDup2 = KitchenSink.newBuilder().putMapStrInt64("dup", 99L).build().toByteArray();
        byte[] mDupWire = concat(mDup1, mDup2);
        ks.wrap(mDupWire, 0, mDupWire.length);
        assertEquals(2, invoke(ks, "getMapStrInt64Count"));
        assertEquals(99L, invoke(ks, "getMapStrInt64", new Class<?>[]{String.class}, "dup"));
        assertEquals(2L, invoke(ks, "getMapStrInt64", new Class<?>[]{String.class}, "keep"));

        // --- E. >64 fields WideMessage (BitMaskKind.LONG_ARRAY) ---
        WideMessage wideOff = WideMessage.newBuilder()
                .setF01(1).setF32(32).setF64(64).setF65(65)
                .setF66("wide-string")
                .setF67(0xCAFEBABE12345678L)
                .setF68(3.14159)
                .setF69(true)
                .setF70(LeafDetail.newBuilder().setCode(70).setLabel("tail"))
                .build();
        byte[] wideWire = wideOff.toByteArray();
        Class<?> wideCls = cl.loadClass("io.lazyproto.test.kitchensink.gen.WideMessage");
        LazyCoreMessage wide = (LazyCoreMessage) wideCls.getDeclaredConstructor().newInstance();
        wide.wrap(wideWire, 0, wideWire.length);
        assertEquals(65, invoke(wide, "getF65"));
        assertEquals("wide-string", invoke(wide, "getF66"));
        assertEquals(70, invoke(invoke(wide, "f70"), "getCode"));
        // FP1 on field > 64!
        invoke(wide, "setF67", new Class<?>[]{long.class}, 0x1111222233334444L);
        assertTrue(wide.isSameSizeDirtyOnly(), "Fixed64 edit at slot > 64 must hit FP1");
        WideMessage wideFp1 = WideMessage.parseFrom(wide.toByteArray());
        assertEquals(0x1111222233334444L, wideFp1.getF67());
        assertEquals(65, wideFp1.getF65());
        // FP2 on field > 64!
        invoke(wide, "setF66", new Class<?>[]{String.class}, "much-longer-wide-string");
        invoke(invoke(wide, "f70"), "setLabel", new Class<?>[]{String.class}, "updated-tail");
        WideMessage wideFp2 = WideMessage.parseFrom(wide.toByteArray());
        assertEquals("much-longer-wide-string", wideFp2.getF66());
        assertEquals("updated-tail", wideFp2.getF70().getLabel());

        // --- F. KeywordFields + EmptyMsg + Eager Leaf Decoder ---
        KeywordFields kwOff = KeywordFields.newBuilder().setClass_("MyClass").setDefault(42).setReturn(true).build();
        Class<?> kwCls = cl.loadClass("io.lazyproto.test.kitchensink.gen.KeywordFields");
        LazyCoreMessage kw = (LazyCoreMessage) kwCls.getDeclaredConstructor().newInstance();
        kw.wrap(kwOff.toByteArray(), 0, kwOff.toByteArray().length);
        assertEquals("MyClass", invoke(kw, "getClass_"));
        assertEquals(42, invoke(kw, "getDefault"));
        assertEquals(true, invoke(kw, "getReturn"));

        Class<?> leafCls = cl.loadClass("io.lazyproto.test.kitchensink.gen.LeafDetail");
        LazyCoreMessage leaf = (LazyCoreMessage) leafCls.getDeclaredConstructor().newInstance();
        byte[] leafWire = LeafDetail.newBuilder().setCode(-7).setLabel("eager").setWeight(4.5).setActive(true).build().toByteArray();
        invoke(leaf, "decodeAllEager", new Class<?>[]{byte[].class, int.class, int.class}, leafWire, 0, leafWire.length);
        assertEquals(-7, invoke(leaf, "getCode"));
        assertEquals("eager", invoke(leaf, "getLabel"));
        assertEquals(4.5, (double) invoke(leaf, "getWeight"), 0.0);
        assertEquals(true, invoke(leaf, "getActive"));

        Class<?> emptyCls = cl.loadClass("io.lazyproto.test.kitchensink.gen.EmptyMsg");
        LazyCoreMessage empty = (LazyCoreMessage) emptyCls.getDeclaredConstructor().newInstance();
        empty.initScratch();
        assertEquals(0, empty.toByteArray().length);
        assertEquals(EmptyMsg.getDefaultInstance(), EmptyMsg.parseFrom(empty.toByteArray()));

        // --- G. Randomized Stateful Differential Fuzzer (150 iterations on KitchenSink) ---
        Random rng = new Random(20261129L);
        LazyCoreMessage fuzzed = (LazyCoreMessage) ksCls.getDeclaredConstructor().newInstance();
        for (int iter = 0; iter < 150; iter++) {
            KitchenSink.Builder ref = KitchenSink.newBuilder();
            if (rng.nextBoolean()) {
                // Start from random pre-existing wire message
                if (rng.nextBoolean()) ref.setVInt32(rng.nextInt());
                if (rng.nextBoolean()) ref.setVSint64(rng.nextLong());
                if (rng.nextBoolean()) ref.setVFixed32(rng.nextInt());
                if (rng.nextBoolean()) ref.setVString("init-" + rng.nextInt(100));
                if (rng.nextBoolean()) ref.setOptInt32(rng.nextInt(5) - 2);
                if (rng.nextBoolean()) ref.setChoiceInt(rng.nextInt(50));
                for (int r = 0; r < rng.nextInt(4); r++) ref.addRepInt32Packed(rng.nextInt(200) - 100);
                for (int r = 0; r < rng.nextInt(3); r++) ref.addRepString("s" + r);
                for (int r = 0; r < rng.nextInt(3); r++) ref.putMapStrInt64("k" + r, rng.nextLong());
                byte[] initWire = ref.build().toByteArray();
                fuzzed.wrap(initWire, 0, initWire.length);
            } else {
                fuzzed.initScratch();
            }

            int ops = 1 + rng.nextInt(8);
            for (int op = 0; op < ops; op++) {
                int action = rng.nextInt(14);
                switch (action) {
                    case 0 -> {
                        int v = rng.nextBoolean() ? 0 : rng.nextInt();
                        ref.setVInt32(v);
                        invoke(fuzzed, "setVInt32", new Class<?>[]{int.class}, v);
                    }
                    case 1 -> {
                        int v = rng.nextInt();
                        ref.setVUint32(v);
                        invoke(fuzzed, "setVUint32", new Class<?>[]{int.class}, v);
                    }
                    case 2 -> {
                        int v = rng.nextInt();
                        ref.setVSint32(v);
                        invoke(fuzzed, "setVSint32", new Class<?>[]{int.class}, v);
                    }
                    case 3 -> {
                        String s = rng.nextBoolean() ? "" : "str_" + rng.nextInt(1000);
                        ref.setVString(s);
                        invoke(fuzzed, "setVString", new Class<?>[]{String.class}, s);
                    }
                    case 4 -> {
                        if (rng.nextBoolean()) {
                            int v = rng.nextInt(3) - 1;
                            ref.setOptInt32(v);
                            invoke(fuzzed, "setOptInt32", new Class<?>[]{int.class}, v);
                        } else {
                            ref.clearOptInt32();
                            invoke(fuzzed, "clearOptInt32");
                        }
                    }
                    case 5 -> {
                        int v = rng.nextInt(100);
                        ref.setChoiceInt(v);
                        invoke(fuzzed, "setChoiceInt", new Class<?>[]{int.class}, v);
                    }
                    case 6 -> {
                        String s = "oo_" + rng.nextInt(100);
                        ref.setChoiceStr(s);
                        invoke(fuzzed, "setChoiceStr", new Class<?>[]{String.class}, s);
                    }
                    case 7 -> {
                        int code = rng.nextInt(500);
                        ref.getChoiceMsgBuilder().setCode(code);
                        invoke(invoke(fuzzed, "mutableChoiceMsg"), "setCode", new Class<?>[]{int.class}, code);
                    }
                    case 8 -> {
                        ref.clearChoice();
                        invoke(fuzzed, "clearChoice");
                    }
                    case 9 -> {
                        int v = rng.nextInt(500) - 250;
                        ref.addRepInt32Packed(v);
                        invoke(fuzzed, "addRepInt32Packed", new Class<?>[]{int.class}, v);
                    }
                    case 10 -> {
                        ref.clearRepInt32Packed();
                        invoke(fuzzed, "clearRepInt32Packed");
                    }
                    case 11 -> {
                        String k = "k" + rng.nextInt(4);
                        long v = rng.nextLong();
                        ref.putMapStrInt64(k, v);
                        invoke(fuzzed, "putMapStrInt64", new Class<?>[]{String.class, long.class}, k, v);
                    }
                    case 12 -> {
                        String k = "k" + rng.nextInt(4);
                        ref.removeMapStrInt64(k);
                        invoke(fuzzed, "removeMapStrInt64", new Class<?>[]{String.class}, k);
                    }
                    case 13 -> {
                        String s = "item-" + rng.nextInt(20);
                        ref.addRepString(s);
                        invoke(fuzzed, "addRepString", new Class<?>[]{String.class}, s);
                    }
                }
            }
            byte[] actualBytes = fuzzed.toByteArray();
            KitchenSink actualDec = KitchenSink.parseFrom(actualBytes);
            KitchenSink expected = ref.build();
            assertEquals(expected, actualDec, "Fuzz mismatch at iter=" + iter);
        }
    }

    // =========================================================================
    // 5. Proto2 Explicit Presence, Cross-File Imports, Detached Child & ValidateDeep
    // =========================================================================

    @Test
    @DisplayName("Proto2 syntax, cross-file imports across packages, detached child isolation, and validateDeep")
    void testProto2CrossFileImportsDetachedChildAndValidation(@TempDir Path tmp) throws Exception {
        ClassLoader cl = generateAndCompile(tmp,
                List.of(testProtoDir.resolve("common_dep.proto"), testProtoDir.resolve("proto2_sample.proto")),
                "target=java_core,java_package_suffix=.lazycore,class_prefix=Lp");

        Class<?> recCls = cl.loadClass("io.lazyproto.test.p2.official.lazycore.LpProto2Record");
        LazyCoreMessage rec = (LazyCoreMessage) recCls.getDeclaredConstructor().newInstance();
        rec.initScratch();

        // Proto2 explicit presence: setting 0 / "" / false MUST emit on wire and have hasXxx() == true
        invoke(rec, "setCount", new Class<?>[]{int.class}, 0);
        invoke(rec, "setNote", new Class<?>[]{String.class}, "");
        invoke(rec, "setEnabled", new Class<?>[]{boolean.class}, false);
        invoke(rec, "addUnpackedIds", new Class<?>[]{int.class}, 10);
        invoke(rec, "addUnpackedIds", new Class<?>[]{int.class}, 20);
        invoke(rec, "addPackedIds", new Class<?>[]{int.class}, 30);
        invoke(rec, "addPackedIds", new Class<?>[]{int.class}, 40);
        Object meta = invoke(rec, "meta");
        invoke(meta, "setRegion", new Class<?>[]{String.class}, "ap-east");
        invoke(meta, "setVersion", new Class<?>[]{long.class}, 7L);
        invoke(rec, "setStatusValue", new Class<?>[]{int.class}, SharedStatus.SHARED_OK_VALUE);

        byte[] p2Wire = rec.toByteArray();
        Proto2Record off = Proto2Record.parseFrom(p2Wire);
        assertTrue(off.hasCount());
        assertEquals(0, off.getCount());
        assertTrue(off.hasNote());
        assertEquals("", off.getNote());
        assertTrue(off.hasEnabled());
        assertFalse(off.getEnabled());
        assertEquals(List.of(10, 20), off.getUnpackedIdsList());
        assertEquals(List.of(30, 40), off.getPackedIdsList());
        assertEquals("ap-east", off.getMeta().getRegion());
        assertEquals(7L, off.getMeta().getVersion());
        assertEquals(SharedStatus.SHARED_OK, off.getStatus());

        // Detached child isolation + clear-then-repopulate on singular submessage
        rec.wrap(p2Wire, 0, p2Wire.length);
        Object staleMeta = invoke(rec, "meta");
        invoke(rec, "clearMeta");
        assertFalse((boolean) invoke(rec, "hasMeta"));
        invoke(staleMeta, "setRegion", new Class<?>[]{String.class}, "CORRUPT");
        assertFalse((boolean) invoke(rec, "hasMeta"), "Mutating detached child must NOT revive cleared parent field");
        assertFalse(Proto2Record.parseFrom(rec.toByteArray()).hasMeta());

        // Now re-populate cleared submessage
        Object freshMeta = invoke(rec, "meta");
        invoke(freshMeta, "setRegion", new Class<?>[]{String.class}, "eu-central");
        Proto2Record repop = Proto2Record.parseFrom(rec.toByteArray());
        assertTrue(repop.hasMeta());
        assertEquals("eu-central", repop.getMeta().getRegion());
        assertEquals(0L, repop.getMeta().getVersion(), "Old cleared wire version must NOT leak into repopulated submessage");

        // validateDeep catches malformed nested submessage
        byte[] badNested = new byte[] { 0x32, 0x02, 0x0A, 0x10 }; // field 6 (meta) with truncated inner string len=16
        rec.wrap(badNested, 0, badNested.length);
        assertThrows(IllegalArgumentException.class, rec::validateDeep);

        // Reuse loop with reusable output buffer (steady-state stability)
        byte[] outBuf = new byte[512];
        for (int i = 0; i < 200; i++) {
            rec.wrap(p2Wire, 0, p2Wire.length);
            invoke(rec, "setCount", new Class<?>[]{int.class}, i);
            int written = rec.writeToBuffer(outBuf, 0);
            assertEquals(i, Proto2Record.parseFrom(Arrays.copyOf(outBuf, written)).getCount());
        }
    }

    // =========================================================================
    // Test Harness Helpers
    // =========================================================================

    private ClassLoader generateAndCompile(Path workDir, List<Path> protoFiles, String options) throws Exception {
        Files.createDirectories(workDir);
        Path descFile = workDir.resolve("schema.pb");
        List<String> cmd = new ArrayList<>();
        cmd.add("--proto_path=" + repoProtoDir);
        cmd.add("--proto_path=" + testProtoDir);
        cmd.add("--include_imports");
        cmd.add("--descriptor_set_out=" + descFile);
        for (Path p : protoFiles) {
            cmd.add(p.toString());
        }
        runProtoc(cmd.toArray(String[]::new));

        FileDescriptorSet fds = FileDescriptorSet.parseFrom(Files.readAllBytes(descFile));
        CodeGeneratorRequest.Builder req = CodeGeneratorRequest.newBuilder()
                .setParameter(options)
                .addAllProtoFile(fds.getFileList());
        for (Path p : protoFiles) {
            req.addFileToGenerate(p.getFileName().toString());
        }

        CodeGeneratorResponse resp = ProtocGenLazyProtoMain.generate(req.build());
        assertFalse(resp.hasError(), "Codegen error: " + resp.getError());
        assertFalse(resp.getFileList().isEmpty(), "Expected generated files");

        Path srcDir = workDir.resolve("src");
        List<Path> written = new ArrayList<>();
        for (CodeGeneratorResponse.File f : resp.getFileList()) {
            assertFalse(f.getContent().contains("com.google.protobuf"),
                    "Generated Java Core file must have ZERO com.google.protobuf references: " + f.getName());
            Path out = srcDir.resolve(f.getName());
            Files.createDirectories(out.getParent());
            Files.writeString(out, f.getContent(), StandardCharsets.UTF_8);
            written.add(out);
        }

        Path classesDir = compileWithCoreOnly(written, workDir.resolve("classes"));
        return new URLClassLoader(
                new URL[] { classesDir.toUri().toURL(), coreClassesRoot.toUri().toURL() },
                LazyCoreMessage.class.getClassLoader());
    }

    private Path compileWithCoreOnly(List<Path> javaFiles, Path outDir) throws IOException {
        Files.createDirectories(outDir);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler required");
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diags, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaFiles);
            // CRITICAL: Only lazy-proto-core is on -classpath (NO protobuf-java!)
            List<String> opts = List.of("-cp", coreClassesRoot.toString(), "-d", outDir.toString(), "--release", "21");
            boolean ok = compiler.getTask(null, fm, diags, opts, null, units).call();
            if (!ok) {
                StringBuilder msg = new StringBuilder("Compilation of generated Java Core sources failed:\n");
                for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
                    msg.append(d).append('\n');
                }
                fail(msg.toString());
            }
        }
        return outDir;
    }

    private Path createProtocPluginLauncher(Path dir) throws IOException {
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        Path script = dir.resolve("protoc-gen-lazyproto.sh");
        String body = "#!/usr/bin/env sh\nexec \"" + javaExe + "\" -cp \"" + cp + "\" "
                + ProtocGenLazyProtoMain.class.getName() + " \"$@\"\n";
        Files.writeString(script, body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script, EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE));
        return script;
    }

    private void runProtoc(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(protocBin.toString());
        cmd.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        p.getInputStream().transferTo(bos);
        int rc = p.waitFor();
        assertEquals(0, rc, "protoc failed (rc=" + rc + "): " + bos.toString(StandardCharsets.UTF_8));
    }

    private static Object invoke(Object target, String method) throws Exception {
        Method m = target.getClass().getMethod(method);
        return m.invoke(target);
    }

    private static Object invoke(Object target, String method, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = target.getClass().getMethod(method, paramTypes);
        return m.invoke(target, args);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
