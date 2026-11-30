package io.lazyproto.compiler;

import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.UnknownFieldSet;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse;
import io.lazyproto.bench.open.proto.KeyValue;
import io.lazyproto.bench.open.proto.OtelExportTraceRequest;
import io.lazyproto.bench.open.proto.OtelResource;
import io.lazyproto.bench.open.proto.OtelResourceSpans;
import io.lazyproto.bench.open.proto.OtelScope;
import io.lazyproto.bench.open.proto.OtelScopeSpans;
import io.lazyproto.bench.open.proto.OtelSpan;
import io.lazyproto.bench.proto.LineItem;
import io.lazyproto.bench.proto.OrderEnvelope;
import io.lazyproto.bench.proto.UserProfile;
import io.lazyproto.core.WireTape;
import io.lazyproto.runtime.AbstractLazyBuilder;
import io.lazyproto.runtime.AbstractLazyMessage;
import io.lazyproto.test.common.official.SharedStatus;
import io.lazyproto.test.kitchensink.official.KitchenSink;
import io.lazyproto.test.kitchensink.official.LeafDetail;
import io.lazyproto.test.kitchensink.official.TopColor;
import io.lazyproto.test.kitchensink.official.WideMessage;
import io.lazyproto.test.p2.official.Proto2Record;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of {@code protoc-gen-lazyproto} Java Compatibility Layer target
 * ({@code target=java_compat}): Architecture v3 {@code ImmutableWireBase + External COW WireOverlay +
 * Message / Builder / OrBuilder}, snapshot isolation across bound nested child builders,
 * FP0/FP1/FP2/FP3, {@code >64} fields, oneof, maps, packed/unpacked, cycles, and proto2 imports.
 */
public class JavaCompatCodegenEndToEndTest {

    private static Path protocBin;
    private static Path repoProtoDir;
    private static Path testProtoDir;
    private static Path coreClassesRoot;
    private static Path compatClassesRoot;
    private static Path protobufJar;

    @BeforeAll
    static void locateToolchain() throws Exception {
        protocBin = Path.of(System.getProperty("lazyproto.protoc"));
        repoProtoDir = Path.of(System.getProperty("lazyproto.repo.proto"));
        testProtoDir = Path.of(System.getProperty("lazyproto.test.proto"));
        coreClassesRoot = Path.of(WireTape.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        compatClassesRoot = Path.of(AbstractLazyMessage.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        protobufJar = Path.of(Message.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    @Test
    @DisplayName("Generated Java Compat OrderEnvelope satisfies Message/Builder/OrBuilder, COW snapshot isolation, FP0/FP1/FP2, and reuse()")
    void testOrderEnvelopeCompatAndCowIsolation(@TempDir Path tmp) throws Exception {
        ClassLoader cl = generateAndCompileCompat(tmp.resolve("preserve"),
                List.of(repoProtoDir.resolve("order_envelope.proto")),
                "target=java_compat,java_package_suffix=.compatgen,class_prefix=Compat");

        OrderEnvelope official = OrderEnvelope.newBuilder()
                .setOrderId(10001L)
                .setBuyerName("bob")
                .setStatus(-42)
                .setUpdatedAtFixed64(0x1122334455667788L)
                .setUser(UserProfile.newBuilder().setUserId(77L).setCity("Tokyo").setVipLevel(5).setScore(99.5))
                .addItems(LineItem.newBuilder().setItemId(1).setSku("SKU-01").setQuantity(3))
                .addItems(LineItem.newBuilder().setItemId(2).setSku("SKU-02").setQuantity(-7))
                .setAuthToken("secret")
                .setTotalCents(8888L)
                .setUnknownFields(UnknownFieldSet.newBuilder()
                        .addField(50, UnknownFieldSet.Field.newBuilder().addVarint(12345L).build())
                        .build())
                .build();
        byte[] wire = official.toByteArray();

        Class<?> envCls = cl.loadClass("io.lazyproto.bench.proto.compatgen.CompatOrderEnvelope");
        Class<?> orBldCls = cl.loadClass("io.lazyproto.bench.proto.compatgen.CompatOrderEnvelopeOrBuilder");
        AbstractLazyMessage<?, ?, ?> snap0 = (AbstractLazyMessage<?, ?, ?>) envCls
                .getMethod("parseFrom", byte[].class).invoke(null, (Object) wire);

        assertTrue(Message.class.isInstance(snap0));
        assertTrue(orBldCls.isInstance(snap0));
        assertTrue(MessageOrBuilder.class.isInstance(snap0));
        assertFalse(snap0.isScanned());
        assertTrue(snap0.isClean());
        assertArrayEquals(wire, snap0.toByteArray()); // FP0

        // Bound nested child builder mutations + FP1 + COW isolation after build()
        AbstractLazyBuilder<?, ?, ?, ?> b = (AbstractLazyBuilder<?, ?, ?, ?>) snap0.toBuilder();
        Object userB = invoke(b, "getUserBuilder");
        Object item1B = invoke(b, "getItemsBuilder", new Class<?>[]{int.class}, 1);

        invoke(b, "setUpdatedAtFixed64", new Class<?>[]{long.class}, 0xAABBCCDDEEFF0011L);
        invoke(b, "setStatus", new Class<?>[]{int.class}, -99);
        invoke(userB, "setCity", new Class<?>[]{String.class}, "Paris");
        invoke(item1B, "setSku", new Class<?>[]{String.class}, "SKU-99");

        AbstractLazyMessage<?, ?, ?> snap1 = (AbstractLazyMessage<?, ?, ?>) b.build();
        assertTrue(snap1.isSameSizeDirtyOnly(), "Same-size edits across root + bound user + bound item[1] must hit FP1");
        byte[] fp1Bytes = snap1.toByteArray();
        assertEquals(wire.length, fp1Bytes.length);

        // Mutate SAME builder AND SAME bound child cursors AFTER build() -> snap1 MUST NOT change!
        invoke(b, "clearAuthToken");
        invoke(userB, "setCity", new Class<?>[]{String.class}, "London-Longer");
        invoke(item1B, "setSku", new Class<?>[]{String.class}, "SKU-CHANGED-LONG");
        Object addedB = invoke(b, "addItemsBuilder");
        invoke(addedB, "setItemId", new Class<?>[]{long.class}, 3L);
        invoke(addedB, "setSku", new Class<?>[]{String.class}, "SKU-03");
        AbstractLazyMessage<?, ?, ?> snap2 = (AbstractLazyMessage<?, ?, ?>) b.build();

        // Verify snap0 untouched
        assertEquals("Tokyo", invoke(invoke(snap0, "getUser"), "getCity"));
        assertEquals("SKU-02", invoke(invoke(snap0, "getItems", new Class<?>[]{int.class}, 1), "getSku"));
        assertEquals("secret", invoke(snap0, "getAuthToken"));

        // Verify snap1 untouched (strict COW isolation!)
        assertEquals("Paris", invoke(invoke(snap1, "getUser"), "getCity"));
        assertEquals("SKU-99", invoke(invoke(snap1, "getItems", new Class<?>[]{int.class}, 1), "getSku"));
        assertEquals("secret", invoke(snap1, "getAuthToken"));
        assertEquals(2, invoke(snap1, "getItemsCount"));
        OrderEnvelope dec1 = OrderEnvelope.parseFrom(snap1.toByteArray());
        assertEquals("Paris", dec1.getUser().getCity());
        assertEquals("SKU-99", dec1.getItems(1).getSku());
        assertTrue(dec1.getUnknownFields().hasField(50));

        // Verify snap2 reflects new mutations
        OrderEnvelope dec2 = OrderEnvelope.parseFrom(snap2.toByteArray());
        assertEquals("London-Longer", dec2.getUser().getCity());
        assertEquals("SKU-CHANGED-LONG", dec2.getItems(1).getSku());
        assertEquals("", dec2.getAuthToken());
        assertEquals(3, dec2.getItemsCount());
        assertEquals("SKU-03", dec2.getItems(2).getSku());
        assertTrue(dec2.getUnknownFields().hasField(50));

        // Reuse loop via Builder.reuse()
        AbstractLazyBuilder<?, ?, ?, ?> reuseB = (AbstractLazyBuilder<?, ?, ?, ?>) envCls.getMethod("newBuilder").invoke(null);
        byte[] outBuf = new byte[512];
        for (int i = 0; i < 50; i++) {
            reuseB.reuse(wire);
            invoke(reuseB, "setStatus", new Class<?>[]{int.class}, i + 1);
            int len = reuseB.writeToBuffer(outBuf, 0);
            assertEquals(i + 1, OrderEnvelope.parseFrom(Arrays.copyOf(outBuf, len)).getStatus());
        }
    }

    @Test
    @DisplayName("Generated Java Compat supports 4-level deep OTel bound builders, KitchenSink (all 15 types, oneof, maps, >64 fields, cycles), and Proto2 imports")
    void testDeepOtelKitchenSinkAndProto2Compat(@TempDir Path tmp) throws Exception {
        ClassLoader cl = generateAndCompileCompat(tmp,
                List.of(
                        repoProtoDir.resolve("open_benchmarks.proto"),
                        testProtoDir.resolve("kitchen_sink.proto"),
                        testProtoDir.resolve("common_dep.proto"),
                        testProtoDir.resolve("proto2_sample.proto")
                ),
                "target=java_compat,java_package_suffix=.compatgen");

        // 1. 4-level deep OpenTelemetry COW bound builders
        OtelExportTraceRequest otelOff = OtelExportTraceRequest.newBuilder()
                .addResourceSpans(OtelResourceSpans.newBuilder()
                        .setResource(OtelResource.newBuilder().addAttributes(KeyValue.newBuilder().setKey("service.name").setValue("pay")))
                        .addScopeSpans(OtelScopeSpans.newBuilder()
                                .setScope(OtelScope.newBuilder().setName("http"))
                                .addSpans(OtelSpan.newBuilder()
                                        .setName("POST")
                                        .addAttributes(KeyValue.newBuilder().setKey("email").setValue("a@b.com")))))
                .build();
        Class<?> otelCls = cl.loadClass("io.lazyproto.bench.open.proto.compatgen.OtelExportTraceRequest");
        AbstractLazyMessage<?, ?, ?> otel0 = (AbstractLazyMessage<?, ?, ?>) otelCls
                .getMethod("parseFrom", byte[].class).invoke(null, (Object) otelOff.toByteArray());
        AbstractLazyBuilder<?, ?, ?, ?> ob = (AbstractLazyBuilder<?, ?, ?, ?>) otel0.toBuilder();
        Object rs0 = invoke(ob, "getResourceSpansBuilder", new Class<?>[]{int.class}, 0);
        Object ss0 = invoke(rs0, "getScopeSpansBuilder", new Class<?>[]{int.class}, 0);
        Object sp0 = invoke(ss0, "getSpansBuilder", new Class<?>[]{int.class}, 0);
        Object at0 = invoke(sp0, "getAttributesBuilder", new Class<?>[]{int.class}, 0);
        invoke(at0, "setValue", new Class<?>[]{String.class}, "[REDACTED]");
        AbstractLazyMessage<?, ?, ?> otel1 = (AbstractLazyMessage<?, ?, ?>) ob.build();
        // Mutate deep cursor after build -> otel1 must stay isolated!
        invoke(at0, "setValue", new Class<?>[]{String.class}, "AFTER-BUILD");
        AbstractLazyMessage<?, ?, ?> otel2 = (AbstractLazyMessage<?, ?, ?>) ob.build();
        assertEquals("a@b.com", OtelExportTraceRequest.parseFrom(otel0.toByteArray()).getResourceSpans(0).getScopeSpans(0).getSpans(0).getAttributes(0).getValue());
        assertEquals("[REDACTED]", OtelExportTraceRequest.parseFrom(otel1.toByteArray()).getResourceSpans(0).getScopeSpans(0).getSpans(0).getAttributes(0).getValue());
        assertEquals("AFTER-BUILD", OtelExportTraceRequest.parseFrom(otel2.toByteArray()).getResourceSpans(0).getScopeSpans(0).getSpans(0).getAttributes(0).getValue());

        // 2. KitchenSink all features
        Class<?> ksCls = cl.loadClass("io.lazyproto.test.kitchensink.official.compatgen.KitchenSink");
        Class<?> leafCls = cl.loadClass("io.lazyproto.test.kitchensink.official.compatgen.LeafDetail");
        AbstractLazyBuilder<?, ?, ?, ?> kb = (AbstractLazyBuilder<?, ?, ?, ?>) ksCls.getMethod("newBuilder").invoke(null);

        invoke(kb, "setVInt32", new Class<?>[]{int.class}, Integer.MIN_VALUE);
        invoke(kb, "setVUint32", new Class<?>[]{int.class}, -1);
        invoke(kb, "setVSint32", new Class<?>[]{int.class}, Integer.MIN_VALUE);
        invoke(kb, "setVSint64", new Class<?>[]{long.class}, Long.MIN_VALUE);
        invoke(kb, "setVFixed64", new Class<?>[]{long.class}, 0x0123456789ABCDEFL);
        invoke(kb, "setVBool", new Class<?>[]{boolean.class}, true);
        invoke(kb, "setVFloat", new Class<?>[]{float.class}, -2.5f);
        invoke(kb, "setVDouble", new Class<?>[]{double.class}, 3.14);
        invoke(kb, "setVString", new Class<?>[]{String.class}, "Compat-世界");
        invoke(kb, "setVBytes", new Class<?>[]{ByteString.class}, ByteString.copyFrom(new byte[]{1, 2, 3}));
        invoke(kb, "setOptInt32", new Class<?>[]{int.class}, 0);
        invoke(kb, "setOptString", new Class<?>[]{String.class}, "");
        invoke(kb, "setChoiceStr", new Class<?>[]{String.class}, "oneof-val");
        invoke(kb, "addRepInt32Packed", new Class<?>[]{int.class}, -10);
        invoke(kb, "addRepInt32Packed", new Class<?>[]{int.class}, 20);
        invoke(kb, "addRepInt32Unpacked", new Class<?>[]{int.class}, 7);
        invoke(kb, "addRepString", new Class<?>[]{String.class}, "alpha");
        invoke(kb, "addRepString", new Class<?>[]{String.class}, "beta");
        invoke(kb, "putMapStrInt64", new Class<?>[]{String.class, long.class}, "k1", 100L);
        invoke(kb, "putMapStrInt64", new Class<?>[]{String.class, long.class}, "k1", 200L);
        invoke(kb, "putMapStrInt64", new Class<?>[]{String.class, long.class}, "k2", -5L);
        Object leafValB = leafCls.getMethod("newBuilder").invoke(null);
        invoke(leafValB, "setCode", new Class<?>[]{int.class}, 200);
        invoke(leafValB, "setLabel", new Class<?>[]{String.class}, "ok");
        Object leafVal = invoke(leafValB, "build");
        invoke(kb, "putMapStrMsg", new Class<?>[]{String.class, leafCls}, "m1", leafVal);
        invoke(kb, "setHighTagField", new Class<?>[]{long.class}, 999999L);
        invoke(kb, "setMaxTagField", new Class<?>[]{String.class}, "max-compat");
        // Cyclic TreeNode nested builders
        Object treeB = invoke(kb, "getTreeBuilder");
        invoke(treeB, "setId", new Class<?>[]{int.class}, 1);
        Object leftB = invoke(treeB, "getLeftBuilder");
        invoke(leftB, "setId", new Class<?>[]{int.class}, 2);
        invoke(invoke(leftB, "getRightBuilder"), "setName", new Class<?>[]{String.class}, "deep-compat");

        AbstractLazyMessage<?, ?, ?> ksSnap = (AbstractLazyMessage<?, ?, ?>) kb.build();
        KitchenSink offKs = KitchenSink.parseFrom(ksSnap.toByteArray());
        assertEquals(Integer.MIN_VALUE, offKs.getVInt32());
        assertEquals(-1, offKs.getVUint32());
        assertEquals(Integer.MIN_VALUE, offKs.getVSint32());
        assertEquals(Long.MIN_VALUE, offKs.getVSint64());
        assertEquals("Compat-世界", offKs.getVString());
        assertTrue(offKs.hasOptInt32() && offKs.getOptInt32() == 0);
        assertTrue(offKs.hasOptString() && offKs.getOptString().isEmpty());
        assertEquals("oneof-val", offKs.getChoiceStr());
        assertEquals(List.of(-10, 20), offKs.getRepInt32PackedList());
        assertEquals(List.of(7), offKs.getRepInt32UnpackedList());
        assertEquals(List.of("alpha", "beta"), offKs.getRepStringList());
        assertEquals(200L, offKs.getMapStrInt64OrThrow("k1"));
        assertEquals(-5L, offKs.getMapStrInt64OrThrow("k2"));
        assertEquals(200, offKs.getMapStrMsgOrThrow("m1").getCode());
        assertEquals("deep-compat", offKs.getTree().getLeft().getRight().getName());
        assertEquals("max-compat", offKs.getMaxTagField());

        // Verify roundtrip parse + Map read + repeated list + oneof switch
        AbstractLazyMessage<?, ?, ?> ksParsed = (AbstractLazyMessage<?, ?, ?>) ksCls
                .getMethod("parseFrom", byte[].class).invoke(null, (Object) ksSnap.toByteArray());
        Map<?, ?> mapView = (Map<?, ?>) invoke(ksParsed, "getMapStrInt64Map");
        assertEquals(2, mapView.size());
        assertEquals(200L, mapView.get("k1"));
        assertEquals(List.of("alpha", "beta"), invoke(ksParsed, "getRepStringList"));
        AbstractLazyBuilder<?, ?, ?, ?> kb2 = (AbstractLazyBuilder<?, ?, ?, ?>) ksParsed.toBuilder();
        invoke(kb2, "setChoiceInt", new Class<?>[]{int.class}, 42);
        invoke(kb2, "removeMapStrInt64", new Class<?>[]{String.class}, "k2");
        KitchenSink offKs2 = KitchenSink.parseFrom(((AbstractLazyMessage<?, ?, ?>) kb2.build()).toByteArray());
        assertEquals(KitchenSink.ChoiceCase.CHOICE_INT, offKs2.getChoiceCase());
        assertEquals(42, offKs2.getChoiceInt());
        assertEquals(1, offKs2.getMapStrInt64Count());

        // 3. >64 fields WideMessage (FP1 + FP2 on Compat Overlay!)
        WideMessage wideOff = WideMessage.newBuilder()
                .setF01(1).setF65(65).setF66("wide-compat").setF67(0x1111222233334444L)
                .setF70(LeafDetail.newBuilder().setCode(70)).build();
        Class<?> wideCls = cl.loadClass("io.lazyproto.test.kitchensink.official.compatgen.WideMessage");
        AbstractLazyMessage<?, ?, ?> wide0 = (AbstractLazyMessage<?, ?, ?>) wideCls
                .getMethod("parseFrom", byte[].class).invoke(null, (Object) wideOff.toByteArray());
        AbstractLazyBuilder<?, ?, ?, ?> wb = (AbstractLazyBuilder<?, ?, ?, ?>) wide0.toBuilder();
        invoke(wb, "setF67", new Class<?>[]{long.class}, 0x5555666677778888L);
        AbstractLazyMessage<?, ?, ?> wide1 = (AbstractLazyMessage<?, ?, ?>) wb.build();
        assertTrue(wide1.isSameSizeDirtyOnly(), "Compat WideMessage slot >64 fixed64 edit must hit FP1");
        assertEquals(0x5555666677778888L, WideMessage.parseFrom(wide1.toByteArray()).getF67());
        invoke(wb, "setF66", new Class<?>[]{String.class}, "much-longer-wide-compat");
        assertEquals("much-longer-wide-compat", WideMessage.parseFrom(((AbstractLazyMessage<?, ?, ?>) wb.build()).toByteArray()).getF66());

        // 4. Proto2 explicit presence + cross-file import
        Class<?> p2Cls = cl.loadClass("io.lazyproto.test.p2.official.compatgen.Proto2Record");
        AbstractLazyBuilder<?, ?, ?, ?> p2b = (AbstractLazyBuilder<?, ?, ?, ?>) p2Cls.getMethod("newBuilder").invoke(null);
        invoke(p2b, "setCount", new Class<?>[]{int.class}, 0);
        invoke(p2b, "setNote", new Class<?>[]{String.class}, "");
        invoke(p2b, "addUnpackedIds", new Class<?>[]{int.class}, 10);
        invoke(p2b, "addPackedIds", new Class<?>[]{int.class}, 20);
        invoke(invoke(p2b, "getMetaBuilder"), "setRegion", new Class<?>[]{String.class}, "ap-south");
        invoke(p2b, "setStatusValue", new Class<?>[]{int.class}, SharedStatus.SHARED_OK_VALUE);
        Proto2Record p2Dec = Proto2Record.parseFrom(((AbstractLazyMessage<?, ?, ?>) p2b.build()).toByteArray());
        assertTrue(p2Dec.hasCount() && p2Dec.getCount() == 0);
        assertTrue(p2Dec.hasNote() && p2Dec.getNote().isEmpty());
        assertEquals("ap-south", p2Dec.getMeta().getRegion());
        assertEquals(SharedStatus.SHARED_OK, p2Dec.getStatus());
    }

    private ClassLoader generateAndCompileCompat(Path workDir, List<Path> protoFiles, String options) throws Exception {
        Files.createDirectories(workDir);
        Path descFile = workDir.resolve("schema.pb");
        List<String> cmd = new ArrayList<>();
        cmd.add(protocBin.toString());
        cmd.add("--proto_path=" + repoProtoDir);
        cmd.add("--proto_path=" + testProtoDir);
        cmd.add("--include_imports");
        cmd.add("--descriptor_set_out=" + descFile);
        for (Path p : protoFiles) cmd.add(p.toString());
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        proc.getInputStream().transferTo(bos);
        assertEquals(0, proc.waitFor(), bos.toString(StandardCharsets.UTF_8));

        FileDescriptorSet fds = FileDescriptorSet.parseFrom(Files.readAllBytes(descFile));
        CodeGeneratorRequest.Builder req = CodeGeneratorRequest.newBuilder()
                .setParameter(options)
                .addAllProtoFile(fds.getFileList());
        for (Path p : protoFiles) req.addFileToGenerate(p.getFileName().toString());

        CodeGeneratorResponse resp = ProtocGenLazyProtoMain.generate(req.build());
        assertFalse(resp.hasError(), "Compat codegen error: " + resp.getError());

        Path srcDir = workDir.resolve("src");
        List<Path> written = new ArrayList<>();
        for (CodeGeneratorResponse.File f : resp.getFileList()) {
            Path out = srcDir.resolve(f.getName());
            Files.createDirectories(out.getParent());
            Files.writeString(out, f.getContent(), StandardCharsets.UTF_8);
            written.add(out);
        }

        Path classesDir = workDir.resolve("classes");
        Files.createDirectories(classesDir);
        String cp = String.join(File.pathSeparator,
                coreClassesRoot.toString(),
                compatClassesRoot.toString(),
                protobufJar.toString());
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diags, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(written);
            boolean ok = compiler.getTask(null, fm, diags, List.of("-cp", cp, "-d", classesDir.toString(), "--release", "21"), null, units).call();
            if (!ok) {
                StringBuilder msg = new StringBuilder("Compilation of generated Java Compat sources failed:\n");
                for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) msg.append(d).append('\n');
                fail(msg.toString());
            }
        }
        return new URLClassLoader(
                new URL[] { classesDir.toUri().toURL() },
                AbstractLazyMessage.class.getClassLoader());
    }

    private static Object invoke(Object target, String method) throws Exception {
        Method m = target.getClass().getMethod(method);
        return m.invoke(target);
    }

    private static Object invoke(Object target, String method, Class<?>[] paramTypes, Object... args) throws Exception {
        Method m = target.getClass().getMethod(method, paramTypes);
        return m.invoke(target, args);
    }
}
