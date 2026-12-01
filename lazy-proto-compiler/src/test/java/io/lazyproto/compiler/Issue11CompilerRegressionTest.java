package io.lazyproto.compiler;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse;
import io.lazyproto.core.LazyCoreMessage;
import io.lazyproto.core.WireTape;
import io.lazyproto.wire.Utf8Slice;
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
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compiler & generated-code regressions for Issue #11:
 * <ul>
 *   <li>#6: Compile-time rejection of unsupported proto2 features ({@code required}, explicit {@code [default = ...]},
 *       non-zero first enum value, {@code extensions}).</li>
 *   <li>#7: Proto2 closed enum handling (singular, oneof, packed &amp; unpacked repeated, PRESERVE vs DROP).</li>
 *   <li>#8: {@code decodeAllEager()} followed by {@code set*()} / {@code clear*()} / {@code get*Slice()}.</li>
 *   <li>#9: {@code unknown_fields=drop} with zero getter calls and nested child messages.</li>
 *   <li>#11: Exception safety of repeated packed scalar decoding on truncated wire chunks.</li>
 * </ul>
 */
public class Issue11CompilerRegressionTest {

    private static Path protocBin;
    private static Path coreClassesRoot;

    @BeforeAll
    static void locateToolchain() throws Exception {
        protocBin = Path.of(System.getProperty("lazyproto.protoc"));
        assertTrue(Files.isExecutable(protocBin), "protoc binary must be executable: " + protocBin);
        coreClassesRoot = Path.of(WireTape.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    // =========================================================================
    // Issue #11-6: Compile-time fail-fast rejection of unsupported proto2 features
    // =========================================================================

    @Test
    @DisplayName("Issue #11-6: Compiler rejects proto2 required, explicit default, non-zero enum first value, and extensions")
    void testProto2UnsupportedFeaturesRejectedAtCompileTime(@TempDir Path tmp) throws Exception {
        // (a) required field
        CodeGeneratorResponse reqResp = generateFromProtoText(tmp.resolve("req"), "p2_required.proto", """
                syntax = "proto2";
                package issue11.p2req;
                message ReqMsg {
                  required int32 a = 1;
                }
                """, "target=java_core");
        assertTrue(reqResp.hasError(), "Expected compile-time error for proto2 required");
        assertTrue(reqResp.getError().contains("required"), "Error should mention required: " + reqResp.getError());

        // (b) explicit [default = ...]
        CodeGeneratorResponse defResp = generateFromProtoText(tmp.resolve("def"), "p2_default.proto", """
                syntax = "proto2";
                package issue11.p2def;
                message DefMsg {
                  optional int32 a = 1 [default = 7];
                }
                """, "target=java_core");
        assertTrue(defResp.hasError(), "Expected compile-time error for proto2 explicit default");
        assertTrue(defResp.getError().contains("default"), "Error should mention default: " + defResp.getError());

        // (c) non-zero first enum value
        CodeGeneratorResponse enumResp = generateFromProtoText(tmp.resolve("nz"), "p2_nonzero_enum.proto", """
                syntax = "proto2";
                package issue11.p2nz;
                enum NonZero {
                  ONE = 1;
                  TWO = 2;
                }
                message NzMsg {
                  optional NonZero e = 1;
                }
                """, "target=java_core");
        assertTrue(enumResp.hasError(), "Expected compile-time error for proto2 non-zero first enum");
        assertTrue(enumResp.getError().contains("non-zero"), "Error should mention non-zero: " + enumResp.getError());

        // (d) extensions
        CodeGeneratorResponse extResp = generateFromProtoText(tmp.resolve("ext"), "p2_ext.proto", """
                syntax = "proto2";
                package issue11.p2ext;
                message ExtMsg {
                  optional int32 a = 1;
                  extensions 100 to 199;
                }
                """, "target=java_core");
        assertTrue(extResp.hasError(), "Expected compile-time error for proto2 extensions");
        assertTrue(extResp.getError().contains("extensions"), "Error should mention extensions: " + extResp.getError());

        // Verify cpp20 target also rejects via shared DescriptorIrBuilder
        CodeGeneratorResponse cppReqResp = generateFromProtoText(tmp.resolve("cpp_req"), "p2_required_cpp.proto", """
                syntax = "proto2";
                package issue11.p2reqcpp;
                message ReqMsg {
                  required int32 a = 1;
                }
                """, "target=cpp20");
        assertTrue(cppReqResp.hasError(), "cpp20 target must also reject proto2 required");
    }

    // =========================================================================
    // Issue #11-7: Proto2 closed enum filtering & unknown preservation / drop
    // =========================================================================

    @Test
    @DisplayName("Issue #11-7: Proto2 closed enum ignores undeclared values in singular, oneof, packed & unpacked repeated")
    void testProto2ClosedEnumSemantics(@TempDir Path tmp) throws Exception {
        String proto = """
                syntax = "proto2";
                package issue11.closed;
                option java_package = "io.lazyproto.test.issue11.closed";
                option java_multiple_files = true;

                enum ClosedE {
                  E_ZERO = 0;
                  E_ONE = 1;
                  E_TWO = 2;
                }

                message ClosedMsg {
                  optional ClosedE e = 1;
                  repeated ClosedE rep_unpacked = 2;
                  repeated ClosedE rep_packed = 3 [packed = true];
                  oneof pick {
                    ClosedE oe = 4;
                    int32 oi = 5;
                  }
                }
                """;

        // 1. PRESERVE mode
        try (URLClassLoader cl = generateAndCompileJavaCore(tmp.resolve("preserve"), "closed.proto", proto,
                "target=java_core,unknown_fields=preserve")) {
            Class<?> msgCls = cl.loadClass("io.lazyproto.test.issue11.closed.ClosedMsg");
            Class<?> enumCls = cl.loadClass("io.lazyproto.test.issue11.closed.ClosedE");

            // (a) Singular: e=1 followed by undeclared e=99 -> must keep e=1 (NOT overwrite with 99 or 0)
            // 08 01 08 63
            byte[] singWire = new byte[] {0x08, 0x01, 0x08, 0x63};
            Object m = msgCls.getDeclaredConstructor().newInstance();
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, singWire, 0, singWire.length);
            assertEquals(true, invoke(m, "hasE"));
            assertEquals(1, invoke(m, "getEValue"));
            assertEquals(Enum.valueOf(enumCls.asSubclass(Enum.class), "E_ONE"), invoke(m, "getE"));
            // Raw wire preserved (99 stays as unknown)
            assertArrayEquals(singWire, (byte[]) invoke(m, "toByteArray"));

            // (b) Singular: ONLY undeclared e=99 -> hasE() == false, getEValue() == 0, wire preserved
            byte[] onlyUnknown = new byte[] {0x08, 0x63};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, onlyUnknown, 0, onlyUnknown.length);
            assertEquals(false, invoke(m, "hasE"));
            assertEquals(0, invoke(m, "getEValue"));
            assertArrayEquals(onlyUnknown, (byte[]) invoke(m, "toByteArray"));

            // (c) Oneof: oi=7 (28 07) followed by undeclared oe=99 (20 63) -> must NOT switch oneof away from oi!
            byte[] oneofWire = new byte[] {0x28, 0x07, 0x20, 0x63};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, oneofWire, 0, oneofWire.length);
            assertEquals(true, invoke(m, "hasOi"));
            assertEquals(7, invoke(m, "getOi"));
            assertEquals(false, invoke(m, "hasOe"));
            assertEquals("OI", invoke(m, "getPickCase").toString());

            // (d) Unpacked repeated: field 2 = [1, 99, 2] -> repUnpacked = [1, 2]
            // 10 01 10 63 10 02
            byte[] unpackedWire = new byte[] {0x10, 0x01, 0x10, 0x63, 0x10, 0x02};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, unpackedWire, 0, unpackedWire.length);
            assertEquals(2, invoke(m, "getRepUnpackedCount"));
            assertEquals(1, invoke(m, "getRepUnpackedValue", new Class<?>[] {int.class}, 0));
            assertEquals(2, invoke(m, "getRepUnpackedValue", new Class<?>[] {int.class}, 1));

            // (e) Packed repeated: field 3 = [1, 99, 2] -> repPacked = [1, 2]; on mutation 99 is preserved as unknown
            // 1a 03 01 63 02
            byte[] packedWire = new byte[] {0x1A, 0x03, 0x01, 0x63, 0x02};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, packedWire, 0, packedWire.length);
            assertEquals(2, invoke(m, "getRepPackedCount"));
            assertEquals(1, invoke(m, "getRepPackedValue", new Class<?>[] {int.class}, 0));
            assertEquals(2, invoke(m, "getRepPackedValue", new Class<?>[] {int.class}, 1));
            invoke(m, "addRepPackedValue", new Class<?>[] {int.class}, 0);
            byte[] resPacked = (byte[]) invoke(m, "toByteArray");
            // Re-wrap: known values are [1, 2, 0] and unknown 0x18 0x63 was preserved!
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, resPacked, 0, resPacked.length);
            assertEquals(3, invoke(m, "getRepPackedCount"));
            assertEquals(1, invoke(m, "getRepPackedValue", new Class<?>[] {int.class}, 0));
            assertEquals(2, invoke(m, "getRepPackedValue", new Class<?>[] {int.class}, 1));
            assertEquals(0, invoke(m, "getRepPackedValue", new Class<?>[] {int.class}, 2));
            assertTrue(containsSubsequence(resPacked, new byte[] {0x18, 0x63}),
                    "PRESERVE mode must keep filtered packed closed enum 99 as unknown varint 0x18 0x63");
        }

        // 2. DROP mode: undeclared enum values must be stripped on serialization
        try (URLClassLoader cl = generateAndCompileJavaCore(tmp.resolve("drop"), "closed.proto", proto,
                "target=java_core,unknown_fields=drop")) {
            Class<?> msgCls = cl.loadClass("io.lazyproto.test.issue11.closed.ClosedMsg");
            Object m = msgCls.getDeclaredConstructor().newInstance();
            byte[] singWire = new byte[] {0x08, 0x01, 0x08, 0x63};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, singWire, 0, singWire.length);
            byte[] dropped = (byte[]) invoke(m, "toByteArray");
            assertArrayEquals(new byte[] {0x08, 0x01}, dropped, "DROP mode must drop undeclared closed enum 0x08 0x63");
        }
    }

    // =========================================================================
    // Issue #11-8: decodeAllEager() followed by set* / clear* / get*Slice()
    // =========================================================================

    @Test
    @DisplayName("Issue #11-8: JavaCore decodeAllEager followed by set/clear/slice preserves sibling fields")
    void testDecodeAllEagerThenMutate(@TempDir Path tmp) throws Exception {
        String proto = """
                syntax = "proto3";
                package issue11.eager;
                option java_package = "io.lazyproto.test.issue11.eager";
                option java_multiple_files = true;

                message Pair {
                  int32 a = 1;
                  int32 b = 2;
                  string name = 3;
                }
                """;
        try (URLClassLoader cl = generateAndCompileJavaCore(tmp.resolve("eager"), "pair.proto", proto,
                "target=java_core")) {
            Class<?> pairCls = cl.loadClass("io.lazyproto.test.issue11.eager.Pair");
            Object p = pairCls.getDeclaredConstructor().newInstance();

            // 08 01 10 02 1a 02 68 69  -> a=1, b=2, name="hi"
            byte[] wire = new byte[] {0x08, 0x01, 0x10, 0x02, 0x1A, 0x02, 'h', 'i'};

            // (a) decodeAllEager -> setA(3) -> b and name must survive!
            invoke(p, "decodeAllEager", new Class<?>[] {byte[].class, int.class, int.class}, wire, 0, wire.length);
            assertEquals(1, invoke(p, "getA"));
            assertEquals(2, invoke(p, "getB"));
            Utf8Slice slice = (Utf8Slice) invoke(p, "getNameSlice");
            assertEquals("hi", slice.toString());

            invoke(p, "setA", new Class<?>[] {int.class}, 3);
            byte[] out1 = (byte[]) invoke(p, "toByteArray");
            Object check1 = pairCls.getDeclaredConstructor().newInstance();
            invoke(check1, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, out1, 0, out1.length);
            assertEquals(3, invoke(check1, "getA"));
            assertEquals(2, invoke(check1, "getB"));
            assertEquals("hi", invoke(check1, "getName"));

            // (b) decodeAllEager -> clearA() -> a==0, b==2, name=="hi" must survive!
            invoke(p, "decodeAllEager", new Class<?>[] {byte[].class, int.class, int.class}, wire, 0, wire.length);
            invoke(p, "clearA");
            byte[] out2 = (byte[]) invoke(p, "toByteArray");
            Object check2 = pairCls.getDeclaredConstructor().newInstance();
            invoke(check2, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, out2, 0, out2.length);
            assertEquals(0, invoke(check2, "getA"));
            assertEquals(2, invoke(check2, "getB"));
            assertEquals("hi", invoke(check2, "getName"));
        }
    }

    // =========================================================================
    // Issue #11-9: unknown_fields=drop on zero-getter path & nested submessages
    // =========================================================================

    @Test
    @DisplayName("Issue #11-9: unknown_fields=drop strips top-level and nested unknowns even with zero getter calls")
    void testUnknownFieldsDropWithoutGetters(@TempDir Path tmp) throws Exception {
        String proto = """
                syntax = "proto3";
                package issue11.drop;
                option java_package = "io.lazyproto.test.issue11.drop";
                option java_multiple_files = true;

                message Child {
                  int32 x = 1;
                }

                message Parent {
                  int32 a = 1;
                  Child child = 2;
                  repeated Child items = 3;
                }
                """;
        try (URLClassLoader cl = generateAndCompileJavaCore(tmp.resolve("drop"), "drop.proto", proto,
                "target=java_core,unknown_fields=drop")) {
            Class<?> parentCls = cl.loadClass("io.lazyproto.test.issue11.drop.Parent");
            Object p = parentCls.getDeclaredConstructor().newInstance();

            // 1. Top-level unknown field 99: 08 01 | 98 06 02  (a=1, unknown field 99=2)
            byte[] topUnknown = new byte[] {0x08, 0x01, (byte) 0x98, 0x06, 0x02};
            invoke(p, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, topUnknown, 0, topUnknown.length);
            // Zero getters called! Direct toByteArray() must strip unknown field 99
            byte[] stripped1 = (byte[]) invoke(p, "toByteArray");
            assertArrayEquals(new byte[] {0x08, 0x01}, stripped1,
                    "Direct toByteArray() under unknown_fields=drop must strip top-level unknown field");

            // 2. Nested child + repeated child unknown fields, with ZERO getters called!
            // child = {x=5, unknown field 2=9} -> 08 05 10 09 (len 4)
            // parent = {a=1, child=..., items[0]=...}
            byte[] nestedUnknown = new byte[] {
                    0x08, 0x01,
                    0x12, 0x04, 0x08, 0x05, 0x10, 0x09,
                    0x1A, 0x04, 0x08, 0x07, 0x10, 0x0B
            };
            invoke(p, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, nestedUnknown, 0, nestedUnknown.length);
            byte[] stripped2 = (byte[]) invoke(p, "toByteArray");
            byte[] expected2 = new byte[] {
                    0x08, 0x01,
                    0x12, 0x02, 0x08, 0x05,
                    0x1A, 0x02, 0x08, 0x07
            };
            assertArrayEquals(expected2, stripped2,
                    "Direct toByteArray() under unknown_fields=drop must recursively strip nested unknowns");
        }
    }

    // =========================================================================
    // Issue #11-11: Packed repeated scalar decode exception safety (Java)
    // =========================================================================

    @Test
    @DisplayName("Issue #11-11: Truncated packed repeated int32 throws on every call (never caches partial decoded state)")
    void testPackedRepeatedDecodeExceptionSafety(@TempDir Path tmp) throws Exception {
        String proto = """
                syntax = "proto3";
                package issue11.packed;
                option java_package = "io.lazyproto.test.issue11.packed";
                option java_multiple_files = true;

                message PackedMsg {
                  repeated int32 n = 1;
                }
                """;
        try (URLClassLoader cl = generateAndCompileJavaCore(tmp.resolve("packed"), "packed.proto", proto,
                "target=java_core")) {
            Class<?> msgCls = cl.loadClass("io.lazyproto.test.issue11.packed.PackedMsg");
            Object m = msgCls.getDeclaredConstructor().newInstance();

            // Case 1: 0a 01 80 (1-byte truncated varint inside packed field 1)
            byte[] trunc1 = new byte[] {0x0A, 0x01, (byte) 0x80};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, trunc1, 0, trunc1.length);
            assertThrowsRuntime(() -> invoke(m, "getNCount"));
            assertThrowsRuntime(() -> invoke(m, "getNCount"));
            assertThrowsRuntime(() -> invoke(m, "validateDeep"));

            // Case 2: 0a 02 01 80 (valid value 1 followed by truncated varint)
            byte[] trunc2 = new byte[] {0x0A, 0x02, 0x01, (byte) 0x80};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, trunc2, 0, trunc2.length);
            assertThrowsRuntime(() -> invoke(m, "getNCount"));
            assertThrowsRuntime(() -> invoke(m, "getNCount"));
            assertThrowsRuntime(() -> invoke(m, "getN", new Class<?>[] {int.class}, 0));

            // Recovery on re-wrap with valid wire: 0a 02 05 06 -> [5, 6]
            byte[] valid = new byte[] {0x0A, 0x02, 0x05, 0x06};
            invoke(m, "wrap", new Class<?>[] {byte[].class, int.class, int.class}, valid, 0, valid.length);
            assertEquals(2, invoke(m, "getNCount"));
            assertEquals(5, invoke(m, "getN", new Class<?>[] {int.class}, 0));
            assertEquals(6, invoke(m, "getN", new Class<?>[] {int.class}, 1));
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertThrowsRuntime(ThrowingRunnable r) {
        InvocationTargetException ite = assertThrows(InvocationTargetException.class, r::run);
        assertInstanceOf(RuntimeException.class, ite.getCause(),
                "Expected RuntimeException cause, got: " + ite.getCause());
    }

    private static boolean containsSubsequence(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private CodeGeneratorResponse generateFromProtoText(
            Path workDir, String fileName, String protoContent, String parameter) throws Exception {
        Files.createDirectories(workDir);
        Path protoFile = workDir.resolve(fileName);
        Files.writeString(protoFile, protoContent, StandardCharsets.UTF_8);
        Path descFile = workDir.resolve("desc.pb");
        runProtoc("--proto_path=" + workDir, "--include_imports", "--descriptor_set_out=" + descFile, protoFile.toString());

        FileDescriptorSet fds = FileDescriptorSet.parseFrom(Files.readAllBytes(descFile));
        CodeGeneratorRequest req = CodeGeneratorRequest.newBuilder()
                .setParameter(parameter)
                .addAllProtoFile(fds.getFileList())
                .addFileToGenerate(fileName)
                .build();
        return ProtocGenLazyProtoMain.generate(req);
    }

    private URLClassLoader generateAndCompileJavaCore(
            Path workDir, String fileName, String protoContent, String parameter) throws Exception {
        CodeGeneratorResponse resp = generateFromProtoText(workDir, fileName, protoContent, parameter);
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
            List<String> opts = List.of("-cp", coreClassesRoot.toString(), "-d", outDir.toString(), "--release", "21");
            boolean ok = compiler.getTask(null, fm, diags, opts, null, units).call();
            if (!ok) {
                StringBuilder msg = new StringBuilder("Compilation failed:\n");
                for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
                    msg.append(d).append('\n');
                }
                fail(msg.toString());
            }
        }
        return outDir;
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
}
