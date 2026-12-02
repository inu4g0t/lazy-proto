package io.lazyproto.compiler;

import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of {@code protoc-gen-lazyproto} C++20 target ({@code target=cpp20}):
 * generates headers for {@code order_envelope.proto}, {@code open_benchmarks.proto},
 * {@code kitchen_sink.proto}, {@code common_dep.proto}, and {@code proto2_sample.proto},
 * verifies ZERO {@code google::protobuf} references, compiles with {@code g++ -std=c++20 -Wall -Wextra -Werror}
 * AND {@code -fsanitize=address,undefined}, and runs full differential parity checks against {@code libprotobuf}.
 */
public class Cpp20CodegenEndToEndTest {

    private static Path systemProtoc;
    private static Path repoProtoDir;
    private static Path testProtoDir;
    private static Path cppIncludeDir;
    private static boolean hasGxx;
    private static boolean hasGxxAndLibProtobuf;

    @BeforeAll
    static void detectCppToolchain() {
        repoProtoDir = Path.of(System.getProperty("lazyproto.repo.proto"));
        testProtoDir = Path.of(System.getProperty("lazyproto.test.proto"));
        cppIncludeDir = Path.of(System.getProperty("lazyproto.cpp.include"));
        systemProtoc = Path.of("/usr/bin/protoc");
        hasGxx = canRun("g++", "--version");
        hasGxxAndLibProtobuf = hasGxx && Files.isExecutable(systemProtoc);
    }

    @Test
    @DisplayName("Generated C++20 headers compile cleanly (-Wall -Wextra -Werror + ASan/UBSan) and match official libprotobuf")
    void testCpp20CodegenEndToEndAndAsanParity(@TempDir Path tmp) throws Exception {
        // Always test header generation & zero-protobuf-dependency invariant (works even without g++)
        Path descFile = tmp.resolve("all.pb");
        Path protocForDesc = Files.isExecutable(systemProtoc)
                ? systemProtoc
                : Path.of(System.getProperty("lazyproto.protoc"));
        runCmd(protocForDesc.toString(),
                "--proto_path=" + repoProtoDir,
                "--proto_path=" + testProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + descFile,
                repoProtoDir.resolve("order_envelope.proto").toString(),
                repoProtoDir.resolve("open_benchmarks.proto").toString(),
                testProtoDir.resolve("kitchen_sink.proto").toString(),
                testProtoDir.resolve("common_dep.proto").toString(),
                testProtoDir.resolve("proto2_sample.proto").toString());

        FileDescriptorSet fds = FileDescriptorSet.parseFrom(Files.readAllBytes(descFile));
        CodeGeneratorRequest req = CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace_suffix=lazy,class_suffix=View")
                .addAllProtoFile(fds.getFileList())
                .addFileToGenerate("order_envelope.proto")
                .addFileToGenerate("open_benchmarks.proto")
                .addFileToGenerate("kitchen_sink.proto")
                .addFileToGenerate("common_dep.proto")
                .addFileToGenerate("proto2_sample.proto")
                .build();

        CodeGeneratorResponse resp = ProtocGenLazyProtoMain.generate(req);
        assertFalse(resp.hasError(), "C++20 codegen error: " + resp.getError());
        assertEquals(5, resp.getFileCount());

        Path genLazyDir = tmp.resolve("gen-lazy");
        Files.createDirectories(genLazyDir);
        for (CodeGeneratorResponse.File f : resp.getFileList()) {
            assertFalse(f.getContent().contains("google::protobuf"),
                    "Generated C++20 header must have ZERO google::protobuf references: " + f.getName());
            Path out = genLazyDir.resolve(f.getName());
            Files.createDirectories(out.getParent());
            Files.writeString(out, f.getContent(), StandardCharsets.UTF_8);
        }

        // Skip native g++ compilation only on environments lacking g++ / libprotobuf
        Assumptions.assumeTrue(hasGxxAndLibProtobuf, "g++ / system libprotobuf not available");

        // Generate official libprotobuf C++ sources matching system libprotobuf version
        Path genPbDir = tmp.resolve("gen-pb");
        Files.createDirectories(genPbDir);
        runCmd(systemProtoc.toString(),
                "--proto_path=" + repoProtoDir,
                "--proto_path=" + testProtoDir,
                "--cpp_out=" + genPbDir,
                repoProtoDir.resolve("order_envelope.proto").toString(),
                repoProtoDir.resolve("open_benchmarks.proto").toString(),
                testProtoDir.resolve("kitchen_sink.proto").toString(),
                testProtoDir.resolve("common_dep.proto").toString(),
                testProtoDir.resolve("proto2_sample.proto").toString());

        Path harness = tmp.resolve("cpp20_codegen_test.cpp");
        Files.writeString(harness, buildCppTestHarness(), StandardCharsets.UTF_8);

        List<String> pbCc = List.of(
                genPbDir.resolve("order_envelope.pb.cc").toString(),
                genPbDir.resolve("open_benchmarks.pb.cc").toString(),
                genPbDir.resolve("kitchen_sink.pb.cc").toString(),
                genPbDir.resolve("common_dep.pb.cc").toString(),
                genPbDir.resolve("proto2_sample.pb.cc").toString()
        );

        // Compile 1: Strict -O2 -Wall -Wextra -Werror (zero warnings in generated headers!)
        Path binOpt = tmp.resolve("test_opt");
        List<String> optCmd = new ArrayList<>(List.of(
                "g++", "-O2", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                "-I" + cppIncludeDir, "-I" + genLazyDir, "-I" + genPbDir,
                harness.toString()));
        optCmd.addAll(pbCc);
        optCmd.addAll(List.of("-lprotobuf", "-o", binOpt.toString()));
        runCmd(optCmd.toArray(String[]::new));
        runCmd(binOpt.toString());

        // Compile 2: ASan + strict non-recoverable UBSan (proves zero dangling string_view / arena realloc / UB!)
        Path binAsan = tmp.resolve("test_asan");
        List<String> asanCmd = new ArrayList<>(List.of(
                "g++", "-O1", "-g", "-std=c++20", "-Wall", "-Wextra",
                "-fsanitize=address,undefined", "-fno-sanitize-recover=undefined", "-fno-omit-frame-pointer",
                "-I" + cppIncludeDir, "-I" + genLazyDir, "-I" + genPbDir,
                harness.toString()));
        asanCmd.addAll(pbCc);
        asanCmd.addAll(List.of("-lprotobuf", "-o", binAsan.toString()));
        runCmd(asanCmd.toArray(String[]::new));
        runCmd(binAsan.toString());
    }

    @Test
    @DisplayName("Issue #11 C++ regressions: nested forward refs, helper collisions (#12), eager+mutate (#8), drop unknowns (#9), packed throw (#11), strict UBSan (#13)")
    void testIssue11CppRegressions(@TempDir Path tmp) throws Exception {
        String protoSrc = """
                syntax = "proto3";
                package issue11.cpp;

                // Issue #12a: nested sibling forward reference (A -> B declared after A)
                message Outer {
                  message A {
                    B b = 1;
                    Status s = 2;
                  }
                  message B {
                    int32 val = 1;
                  }
                  enum Status {
                    STATUS_UNSPECIFIED = 0;
                    STATUS_OK = 1;
                  }
                  A a = 1;
                }

                // Issue #12a: cross-top-level nested reference (First -> Second.Inner)
                message First {
                  Second.Inner inner = 1;
                }
                message Second {
                  message Inner {
                    string tag = 1;
                  }
                }

                // Issue #12b: field names colliding with internal C++ helper names
                message HelperCollision {
                  int32 ensure_scanned = 1;
                  int32 reset_state = 2;
                  int32 arena_const = 3;
                  int32 strip_unknowns_deep = 4;
                }

                // Issue #13-5: flat nested naming collision (__lp_ in user type name + message/enum collision)
                message OuterCollision {
                  message A {
                    message B {
                      int32 x = 1;
                    }
                    enum E {
                      E_ZERO = 0;
                      E_ONE = 1;
                    }
                  }
                  message A__lp_B {
                    int32 y = 1;
                  }
                  message A__lp_E {
                    int32 z = 1;
                  }
                  A.B ab = 1;
                  A__lp_B alb = 2;
                  A.E ae = 3;
                  A__lp_E ale = 4;
                }

                // Issues #8, #9, #11
                message Pair {
                  int32 a = 1;
                  int32 b = 2;
                  string name = 3;
                }
                message DropChild {
                  int32 x = 1;
                }
                message DropParent {
                  int32 a = 1;
                  DropChild child = 2;
                  repeated DropChild items = 3;
                }
                message PackedMsg {
                  repeated int32 n = 1;
                }
                """;

        Path protoFile = tmp.resolve("issue11_cpp.proto");
        Files.writeString(protoFile, protoSrc, StandardCharsets.UTF_8);
        Path descFile = tmp.resolve("issue11_cpp.pb");
        Path protocForDesc = Files.isExecutable(systemProtoc)
                ? systemProtoc
                : Path.of(System.getProperty("lazyproto.protoc"));
        runCmd(protocForDesc.toString(),
                "--proto_path=" + tmp,
                "--include_imports",
                "--descriptor_set_out=" + descFile,
                protoFile.toString());

        FileDescriptorSet fds = FileDescriptorSet.parseFrom(Files.readAllBytes(descFile));

        // 1. Default (preserve) header
        CodeGeneratorResponse respPreserve = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace_suffix=lazy,class_suffix=View")
                .addAllProtoFile(fds.getFileList())
                .addFileToGenerate("issue11_cpp.proto")
                .build());
        assertFalse(respPreserve.hasError(), "C++20 preserve codegen error: " + respPreserve.getError());
        Path genPreserve = tmp.resolve("gen-preserve");
        Files.createDirectories(genPreserve);
        for (CodeGeneratorResponse.File f : respPreserve.getFileList()) {
            Files.writeString(genPreserve.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        // 2. Drop unknown fields header (separate namespace suffix to include both in one TU)
        CodeGeneratorResponse respDrop = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace_suffix=dropns,class_suffix=View,unknown_fields=drop")
                .addAllProtoFile(fds.getFileList())
                .addFileToGenerate("issue11_cpp.proto")
                .build());
        assertFalse(respDrop.hasError(), "C++20 drop codegen error: " + respDrop.getError());
        Path genDrop = tmp.resolve("gen-drop");
        Files.createDirectories(genDrop);
        for (CodeGeneratorResponse.File f : respDrop.getFileList()) {
            Files.writeString(genDrop.resolve("drop_" + f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        Assumptions.assumeTrue(hasGxx, "g++ not available");

        Path harness = tmp.resolve("issue11_cpp_test.cpp");
        Files.writeString(harness, """
                #include <cassert>
                #include <cstdint>
                #include <iostream>
                #include <stdexcept>
                #include <string>
                #include <type_traits>
                #include "issue11_cpp.lazy.hpp"
                #include "drop_issue11_cpp.lazy.hpp"

                template <typename T>
                concept HasConstToString = requires(const T& v) { v.to_string(); };
                template <typename T>
                concept HasConstMaxSize = requires(const T& v) { v.max_serialized_size(); };
                template <typename T>
                concept HasConstWriteToBuffer = requires(const T& v, uint8_t* b) { v.write_to_buffer(b, 0); };

                // Issue #13-6: DROP mode serialization entrypoints must NOT be const (no const_cast UB on true const objects)
                static_assert(!HasConstToString<issue11::cpp::dropns::DropParentView>,
                              "DROP mode to_string() must be non-const");
                static_assert(!HasConstMaxSize<issue11::cpp::dropns::DropParentView>,
                              "DROP mode max_serialized_size() must be non-const");
                static_assert(!HasConstWriteToBuffer<issue11::cpp::dropns::DropParentView>,
                              "DROP mode write_to_buffer() must be non-const");
                // PRESERVE mode remains const
                static_assert(HasConstToString<issue11::cpp::lazy::PairView>,
                              "PRESERVE mode to_string() must remain const");
                static_assert(HasConstMaxSize<issue11::cpp::lazy::PairView>,
                              "PRESERVE mode max_serialized_size() must remain const");
                // Issue #13-5: Colliding nested names must map to distinct C++ types
                static_assert(!std::is_same_v<issue11::cpp::lazy::OuterCollisionView::A::B,
                                              issue11::cpp::lazy::OuterCollisionView::A__lp_B>,
                              "OuterCollision.A.B and OuterCollision.A__lp_B must be distinct C++ types");
                static_assert(!std::is_same_v<issue11::cpp::lazy::OuterCollisionView::A::E,
                                              issue11::cpp::lazy::OuterCollisionView::A__lp_E>,
                              "OuterCollision.A.E and OuterCollision.A__lp_E must be distinct C++ types");

                #define CHECK(expr) do { if (!(expr)) { \\
                    std::cerr << "CHECK FAILED at line " << __LINE__ << ": " #expr << "\\n"; return 1; \\
                } } while (0)

                int main() {
                    // #12a: Nested sibling forward ref & cross-top-level nested ref
                    {
                        issue11::cpp::lazy::OuterView o;
                        o.init_scratch();
                        o.a().b().set_val(42);
                        o.a().set_s(issue11::cpp::lazy::OuterView::Status::STATUS_OK);
                        std::string w = o.to_string();
                        issue11::cpp::lazy::OuterView o2;
                        o2.wrap(w);
                        CHECK(o2.a().b().val() == 42);
                        CHECK(o2.a().s() == issue11::cpp::lazy::OuterView::Status::STATUS_OK);

                        issue11::cpp::lazy::FirstView f;
                        f.init_scratch();
                        f.inner().set_tag("cross-nested");
                        std::string fw = f.to_string();
                        issue11::cpp::lazy::FirstView f2;
                        f2.wrap(fw);
                        CHECK(f2.inner().tag() == "cross-nested");
                    }

                    // #13-5: Flat nested name collision round-trip
                    {
                        issue11::cpp::lazy::OuterCollisionView oc;
                        oc.init_scratch();
                        oc.ab().set_x(11);
                        oc.alb().set_y(22);
                        oc.set_ae(issue11::cpp::lazy::OuterCollisionView::A::E::E_ONE);
                        oc.ale().set_z(33);
                        std::string w = oc.to_string();
                        issue11::cpp::lazy::OuterCollisionView oc2;
                        oc2.wrap(w);
                        CHECK(oc2.ab().x() == 11);
                        CHECK(oc2.alb().y() == 22);
                        CHECK(oc2.ae() == issue11::cpp::lazy::OuterCollisionView::A::E::E_ONE);
                        CHECK(oc2.ale().z() == 33);
                    }

                    // #13-6: DROP mode default-constructed empty instance + repeated child max_extra_serialized_size_mut
                    {
                        issue11::cpp::dropns::DropParentView empty_dp;
                        CHECK(empty_dp.max_serialized_size() == 0);
                        CHECK(empty_dp.to_string().empty());
                        empty_dp.add_items().set_x(99);
                        std::string out_mut = empty_dp.to_string();
                        issue11::cpp::dropns::DropParentView check_dp;
                        check_dp.wrap(out_mut);
                        CHECK(check_dp.items_count() == 1 && check_dp.items(0).x() == 99);
                    }

                    // #12b: Internal helper name collision fields
                    {
                        issue11::cpp::lazy::HelperCollisionView hc;
                        hc.init_scratch();
                        hc.set_ensure_scanned(1).set_reset_state(2).set_arena_const(3).set_strip_unknowns_deep(4);
                        std::string w = hc.to_string();
                        issue11::cpp::lazy::HelperCollisionView hc2;
                        hc2.wrap(w);
                        CHECK(hc2.ensure_scanned_() == 1);
                        CHECK(hc2.reset_state_() == 2);
                        CHECK(hc2.arena_const_() == 3);
                        CHECK(hc2.strip_unknowns_deep_() == 4);
                    }

                    // #8: decode_all_eager followed by set_a / clear_a
                    {
                        const uint8_t wire[] = {0x08, 0x01, 0x10, 0x02, 0x1A, 0x02, 'h', 'i'};
                        issue11::cpp::lazy::PairView p;
                        p.decode_all_eager(wire, 0, sizeof(wire));
                        CHECK(p.a() == 1 && p.b() == 2 && p.name() == "hi");
                        p.set_a(3);
                        std::string out1 = p.to_string();
                        issue11::cpp::lazy::PairView c1;
                        c1.wrap(out1);
                        CHECK(c1.a() == 3 && c1.b() == 2 && c1.name() == "hi");

                        p.decode_all_eager(wire, 0, sizeof(wire));
                        p.clear_a();
                        std::string out2 = p.to_string();
                        issue11::cpp::lazy::PairView c2;
                        c2.wrap(out2);
                        CHECK(c2.a() == 0 && c2.b() == 2 && c2.name() == "hi");
                    }

                    // #9: unknown_fields=drop on zero-getter path + nested submessages
                    {
                        const uint8_t top_unk[] = {0x08, 0x01, 0x98, 0x06, 0x02};
                        issue11::cpp::dropns::DropParentView dp;
                        dp.wrap(top_unk, 0, sizeof(top_unk));
                        std::string s1 = dp.to_string(); // zero getters called!
                        CHECK(s1.size() == 2 && static_cast<uint8_t>(s1[0]) == 0x08 && static_cast<uint8_t>(s1[1]) == 0x01);

                        const uint8_t nested_unk[] = {
                            0x08, 0x01,
                            0x12, 0x04, 0x08, 0x05, 0x10, 0x09,
                            0x1A, 0x04, 0x08, 0x07, 0x10, 0x0B
                        };
                        dp.wrap(nested_unk, 0, sizeof(nested_unk));
                        std::string s2 = dp.to_string(); // zero getters called!
                        const uint8_t exp2[] = {
                            0x08, 0x01,
                            0x12, 0x02, 0x08, 0x05,
                            0x1A, 0x02, 0x08, 0x07
                        };
                        CHECK(s2.size() == sizeof(exp2));
                        for (size_t i = 0; i < sizeof(exp2); ++i) {
                            CHECK(static_cast<uint8_t>(s2[i]) == exp2[i]);
                        }
                    }

                    // #11: Packed repeated scalar decode exception safety
                    {
                        const uint8_t trunc[] = {0x0A, 0x02, 0x01, 0x80};
                        issue11::cpp::lazy::PackedMsgView pm;
                        pm.wrap(trunc, 0, sizeof(trunc));
                        bool threw1 = false, threw2 = false;
                        try { (void)pm.n_count(); } catch (const std::runtime_error&) { threw1 = true; }
                        try { (void)pm.n_count(); } catch (const std::runtime_error&) { threw2 = true; }
                        CHECK(threw1 && threw2);

                        const uint8_t valid[] = {0x0A, 0x02, 0x05, 0x06};
                        pm.wrap(valid, 0, sizeof(valid));
                        CHECK(pm.n_count() == 2 && pm.n(0) == 5 && pm.n(1) == 6);
                    }

                    std::cout << "[Issue #11 C++20 Regressions] ALL PASSED!\\n";
                    return 0;
                }
                """, StandardCharsets.UTF_8);

        // Compile 1: Strict -O2 -Wall -Wextra -Werror
        Path binOpt = tmp.resolve("issue11_opt");
        runCmd("g++", "-O2", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                "-I" + cppIncludeDir, "-I" + genPreserve, "-I" + genDrop,
                harness.toString(), "-o", binOpt.toString());
        runCmd(binOpt.toString());

        // Compile 2: ASan + strict non-recoverable UBSan
        Path binAsan = tmp.resolve("issue11_asan");
        runCmd("g++", "-O1", "-g", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                "-fsanitize=address,undefined", "-fno-sanitize-recover=undefined", "-fno-omit-frame-pointer",
                "-I" + cppIncludeDir, "-I" + genPreserve, "-I" + genDrop,
                harness.toString(), "-o", binAsan.toString());
        runCmd(binAsan.toString());

        // Issue #13: Verify recoverable UB actually terminates with non-zero exit code under our flags
        Path ubProbe = tmp.resolve("ub_probe.cpp");
        Files.writeString(ubProbe, """
                #include <climits>
                #include <iostream>
                int main() {
                    volatile int x = INT_MAX;
                    int y = x + 1;
                    std::cout << y << "\\n";
                    return 0;
                }
                """, StandardCharsets.UTF_8);
        Path ubBin = tmp.resolve("ub_probe");
        runCmd("g++", "-O1", "-g", "-std=c++20",
                "-fsanitize=address,undefined", "-fno-sanitize-recover=undefined",
                ubProbe.toString(), "-o", ubBin.toString());
        CmdResult ubRes = runCmdRaw(ubBin.toString());
        assertNotEquals(0, ubRes.exitCode(), "Strict UBSan must abort with non-zero exit on signed overflow");
        assertTrue(ubRes.output().contains("runtime error") || ubRes.output().contains("signed integer overflow"),
                "Expected UBSan diagnostic in output: " + ubRes.output());

        // Issue #14-2 & #15: Cross-batch C++ type naming stability (top-level + nested) AND top-level vs nested collision
        Path batchProtoDir = tmp.resolve("batch-protos");
        Files.createDirectories(batchProtoDir);
        Path aProto = batchProtoDir.resolve("a.proto");
        Path bProto = batchProtoDir.resolve("b.proto");
        Path consumerProto = batchProtoDir.resolve("consumer.proto");
        Files.writeString(aProto, """
                syntax = "proto3";
                package a;
                message X { int32 n = 1; }
                message Outer { message Inner { int32 v = 1; } }
                """, StandardCharsets.UTF_8);
        Files.writeString(bProto, """
                syntax = "proto3";
                package b;
                message X { int32 n = 1; }
                message Outer { message Inner { int32 v = 1; } }
                """, StandardCharsets.UTF_8);
        Files.writeString(consumerProto, """
                syntax = "proto3";
                package c;
                import "b.proto";
                message Consumer {
                  b.X x = 1;
                  b.Outer.Inner inner = 2;
                }
                """, StandardCharsets.UTF_8);

        Path batch1Desc = tmp.resolve("batch1.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + batch1Desc,
                aProto.toString(), bProto.toString());
        FileDescriptorSet fds1 = FileDescriptorSet.parseFrom(Files.readAllBytes(batch1Desc));
        CodeGeneratorResponse resp1 = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace=demo,class_suffix=View")
                .addAllProtoFile(fds1.getFileList())
                .addFileToGenerate("a.proto")
                .addFileToGenerate("b.proto")
                .build());
        assertFalse(resp1.hasError(), "Batch 1 codegen error: " + resp1.getError());

        Path batchGenDir = tmp.resolve("batch-gen");
        Files.createDirectories(batchGenDir);
        for (CodeGeneratorResponse.File f : resp1.getFileList()) {
            Files.writeString(batchGenDir.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        // Batch 2: consumer.proto ONLY (descriptor has consumer.proto + b.proto, NO a.proto)
        Path batch2Desc = tmp.resolve("batch2.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + batch2Desc,
                consumerProto.toString());
        FileDescriptorSet fds2 = FileDescriptorSet.parseFrom(Files.readAllBytes(batch2Desc));
        CodeGeneratorResponse resp2 = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace=demo,class_suffix=View")
                .addAllProtoFile(fds2.getFileList())
                .addFileToGenerate("consumer.proto")
                .build());
        assertFalse(resp2.hasError(), "Batch 2 codegen error: " + resp2.getError());
        for (CodeGeneratorResponse.File f : resp2.getFileList()) {
            Files.writeString(batchGenDir.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        // Issue #15: Top-level vs nested collision (exact repro with class_suffix=View + empty-package/empty-suffix case)
        Path topNestedProto = batchProtoDir.resolve("top_nested.proto");
        Files.writeString(topNestedProto, """
                syntax = "proto3";
                package issue15.topnested;
                message Outer {
                  message AView { int32 a = 1; }
                  AView av = 1;
                }
                message OuterView__lp_A { int32 b = 1; }
                """, StandardCharsets.UTF_8);
        Path topNestedDesc = tmp.resolve("top_nested.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + topNestedDesc,
                topNestedProto.toString());
        CodeGeneratorResponse respTopNested = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace_suffix=lazy,class_suffix=View")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(topNestedDesc)).getFileList())
                .addFileToGenerate("top_nested.proto")
                .build());
        assertFalse(respTopNested.hasError(), "top_nested codegen error: " + respTopNested.getError());
        for (CodeGeneratorResponse.File f : respTopNested.getFileList()) {
            Files.writeString(batchGenDir.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        Path globalNoSuffixProto = batchProtoDir.resolve("global_nosuffix.proto");
        Files.writeString(globalNoSuffixProto, """
                syntax = "proto3";
                message GlobalOuter {
                  message A { int32 a = 1; }
                  A sub = 1;
                }
                message GlobalOuter__lp_A { int32 b = 1; }
                """, StandardCharsets.UTF_8);
        Path globalNoSuffixDesc = tmp.resolve("global_nosuffix.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + globalNoSuffixDesc,
                globalNoSuffixProto.toString());
        CodeGeneratorResponse respGlobal = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(globalNoSuffixDesc)).getFileList())
                .addFileToGenerate("global_nosuffix.proto")
                .build());
        assertFalse(respGlobal.hasError(), "global_nosuffix codegen error: " + respGlobal.getError());
        for (CodeGeneratorResponse.File f : respGlobal.getFileList()) {
            Files.writeString(batchGenDir.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        Path consumerMain = tmp.resolve("consumer_test.cpp");
        Files.writeString(consumerMain, """
                #include <iostream>
                #include <type_traits>
                #include "consumer.lazy.hpp"
                #include "top_nested.lazy.hpp"
                #include "global_nosuffix.lazy.hpp"

                static_assert(!std::is_same_v<issue15::topnested::lazy::OuterView::AView,
                                              issue15::topnested::lazy::OuterView__lp_AView>,
                              "Top-level OuterView__lp_AView and nested OuterView::AView must be distinct");
                static_assert(!std::is_same_v<lazyproto::GlobalOuter::A, lazyproto::GlobalOuter__lp_A>,
                              "Default-ns top-level GlobalOuter__lp_A and nested GlobalOuter::A must be distinct");

                int main() {
                    // Cross-batch consumer (top-level + nested from b.proto)
                    demo::ConsumerView c;
                    c.init_scratch();
                    c.x().set_n(77);
                    c.inner().set_v(88);
                    std::string wire = c.to_string();
                    demo::ConsumerView c2;
                    c2.wrap(wire);
                    if (c2.x().n() != 77 || c2.inner().v() != 88) return 1;

                    // Issue #15 top-level vs nested (namespaced + class_suffix=View)
                    issue15::topnested::lazy::OuterView o;
                    o.init_scratch();
                    o.av().set_a(123);
                    std::string ow = o.to_string();
                    issue15::topnested::lazy::OuterView o2;
                    o2.wrap(ow);
                    if (o2.av().a() != 123) return 2;

                    issue15::topnested::lazy::OuterView__lp_AView top;
                    top.init_scratch();
                    top.set_b(456);
                    std::string tw = top.to_string();
                    issue15::topnested::lazy::OuterView__lp_AView top2;
                    top2.wrap(tw);
                    if (top2.b() != 456) return 3;

                    // Default-ns (no package, no suffix) top-level vs nested
                    lazyproto::GlobalOuter go;
                    go.init_scratch();
                    go.sub().set_a(11);
                    std::string gow = go.to_string();
                    lazyproto::GlobalOuter go2;
                    go2.wrap(gow);
                    if (go2.sub().a() != 11) return 4;

                    lazyproto::GlobalOuter__lp_A gt;
                    gt.init_scratch();
                    gt.set_b(22);
                    std::string gtw = gt.to_string();
                    lazyproto::GlobalOuter__lp_A gt2;
                    gt2.wrap(gtw);
                    if (gt2.b() != 22) return 5;

                    return 0;
                }
                """, StandardCharsets.UTF_8);
        Path consumerBin = tmp.resolve("consumer_bin");
        runCmd("g++", "-O2", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                "-I" + cppIncludeDir, "-I" + batchGenDir,
                consumerMain.toString(), "-o", consumerBin.toString());
        runCmd(consumerBin.toString());

        // Issue #16-1: Default namespace (::lazyproto) top-level message/enum named `gen_nested` + nested types
        Path genNestedMsgProto = batchProtoDir.resolve("gen_nested_msg.proto");
        Files.writeString(genNestedMsgProto, """
                syntax = "proto3";
                message gen_nested { int32 id = 1; }
                message GnOuter {
                  message A { int32 value = 1; }
                  A child = 1;
                }
                """, StandardCharsets.UTF_8);
        Path genNestedMsgDesc = tmp.resolve("gen_nested_msg.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + genNestedMsgDesc,
                genNestedMsgProto.toString());
        CodeGeneratorResponse respGnMsg = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(genNestedMsgDesc)).getFileList())
                .addFileToGenerate("gen_nested_msg.proto")
                .build());
        assertFalse(respGnMsg.hasError(), "gen_nested_msg codegen error: " + respGnMsg.getError());
        for (CodeGeneratorResponse.File f : respGnMsg.getFileList()) {
            Files.writeString(batchGenDir.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        Path genNestedEnumProto = batchProtoDir.resolve("gen_nested_enum.proto");
        Files.writeString(genNestedEnumProto, """
                syntax = "proto3";
                enum gen_nested {
                  GN_ZERO = 0;
                  GN_ONE = 1;
                }
                message GnEnumOuter {
                  message B { gen_nested e = 1; }
                  B child = 1;
                }
                """, StandardCharsets.UTF_8);
        Path genNestedEnumDesc = tmp.resolve("gen_nested_enum.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + genNestedEnumDesc,
                genNestedEnumProto.toString());
        CodeGeneratorResponse respGnEnum = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(genNestedEnumDesc)).getFileList())
                .addFileToGenerate("gen_nested_enum.proto")
                .build());
        assertFalse(respGnEnum.hasError(), "gen_nested_enum codegen error: " + respGnEnum.getError());
        Path gnEnumDir = tmp.resolve("gn-enum-gen");
        Files.createDirectories(gnEnumDir);
        for (CodeGeneratorResponse.File f : respGnEnum.getFileList()) {
            Files.writeString(gnEnumDir.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
        }

        // Issue #16-2: Same schema, same namespace, different class_suffix & class_prefix coexisting in ONE TU
        Path variantsProto = batchProtoDir.resolve("suffix_variants.proto");
        Files.writeString(variantsProto, """
                syntax = "proto3";
                package demo;
                message VariantOuter {
                  enum Kind {
                    KIND_ZERO = 0;
                    KIND_OK = 1;
                  }
                  message A {
                    int32 value = 1;
                    Kind kind = 2;
                  }
                  A child = 1;
                }
                """, StandardCharsets.UTF_8);
        Path variantsDesc = tmp.resolve("suffix_variants.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + variantsDesc,
                variantsProto.toString());
        FileDescriptorSet fdsVar = FileDescriptorSet.parseFrom(Files.readAllBytes(variantsDesc));

        for (String[] cfg : new String[][] {
                {"one", "target=cpp20,class_suffix=One"},
                {"two", "target=cpp20,class_suffix=Two"},
                {"prea", "target=cpp20,class_prefix=PreA"},
                {"preb", "target=cpp20,class_prefix=PreB"}
        }) {
            CodeGeneratorResponse rv = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                    .setParameter(cfg[1])
                    .addAllProtoFile(fdsVar.getFileList())
                    .addFileToGenerate("suffix_variants.proto")
                    .build());
            assertFalse(rv.hasError(), "Variant " + cfg[0] + " codegen error: " + rv.getError());
            Path sub = batchGenDir.resolve(cfg[0]);
            Files.createDirectories(sub);
            for (CodeGeneratorResponse.File f : rv.getFileList()) {
                Files.writeString(sub.resolve(f.getName()), f.getContent(), StandardCharsets.UTF_8);
            }
        }

        // Compile & run Issue #16-1 (message gen_nested) + Issue #16-2 (4 prefix/suffix variants in ONE TU)
        Path issue16Main = tmp.resolve("issue16_test.cpp");
        Files.writeString(issue16Main, """
                #include <type_traits>
                #include "gen_nested_msg.lazy.hpp"
                #include "one/suffix_variants.lazy.hpp"
                #include "two/suffix_variants.lazy.hpp"
                #include "prea/suffix_variants.lazy.hpp"
                #include "preb/suffix_variants.lazy.hpp"

                static_assert(!std::is_same_v<demo::VariantOuterOne::A, demo::VariantOuterTwo::A>);
                static_assert(!std::is_same_v<demo::VariantOuterOne::Kind, demo::VariantOuterTwo::Kind>);
                static_assert(!std::is_same_v<demo::PreAVariantOuter::A, demo::PreBVariantOuter::A>);
                static_assert(!std::is_same_v<demo::PreAVariantOuter::Kind, demo::PreBVariantOuter::Kind>);

                int main() {
                    lazyproto::gen_nested gn;
                    gn.init_scratch().set_id(7);
                    std::string gnw = gn.to_string();
                    lazyproto::gen_nested gn2;
                    gn2.wrap(gnw);
                    if (gn2.id() != 7) return 1;

                    lazyproto::GnOuter go;
                    go.init_scratch();
                    go.child().set_value(9);
                    std::string gow = go.to_string();
                    lazyproto::GnOuter go2;
                    go2.wrap(gow);
                    if (go2.child().value() != 9) return 2;

                    demo::VariantOuterOne one;
                    demo::VariantOuterTwo two;
                    demo::PreAVariantOuter pa;
                    demo::PreBVariantOuter pb;
                    one.init_scratch();
                    two.init_scratch();
                    pa.init_scratch();
                    pb.init_scratch();
                    one.child().set_value(1).set_kind(demo::VariantOuterOne::Kind::KIND_OK);
                    two.child().set_value(2).set_kind(demo::VariantOuterTwo::Kind::KIND_OK);
                    pa.child().set_value(3).set_kind(demo::PreAVariantOuter::Kind::KIND_OK);
                    pb.child().set_value(4).set_kind(demo::PreBVariantOuter::Kind::KIND_OK);

                    std::string w1 = one.to_string(), w2 = two.to_string(), w3 = pa.to_string(), w4 = pb.to_string();
                    demo::VariantOuterOne c1; c1.wrap(w1);
                    demo::VariantOuterTwo c2; c2.wrap(w2);
                    demo::PreAVariantOuter c3; c3.wrap(w3);
                    demo::PreBVariantOuter c4; c4.wrap(w4);
                    if (c1.child().value() != 1 || c2.child().value() != 2 || c3.child().value() != 3 || c4.child().value() != 4) return 3;
                    return 0;
                }
                """, StandardCharsets.UTF_8);
        Path issue16Bin = tmp.resolve("issue16_bin");
        runCmd("g++", "-O2", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                "-I" + cppIncludeDir, "-I" + batchGenDir,
                issue16Main.toString(), "-o", issue16Bin.toString());
        runCmd(issue16Bin.toString());

        // Separate TU for Issue #16-1 top-level enum named `gen_nested`
        Path gnEnumMain = tmp.resolve("gn_enum_test.cpp");
        Files.writeString(gnEnumMain, """
                #include "gen_nested_enum.lazy.hpp"
                int main() {
                    lazyproto::GnEnumOuter o;
                    o.init_scratch();
                    o.child().set_e(lazyproto::gen_nested::GN_ONE);
                    std::string w = o.to_string();
                    lazyproto::GnEnumOuter o2;
                    o2.wrap(w);
                    return o2.child().e() == lazyproto::gen_nested::GN_ONE ? 0 : 1;
                }
                """, StandardCharsets.UTF_8);
        Path gnEnumBin = tmp.resolve("gn_enum_bin");
        runCmd("g++", "-O2", "-std=c++20", "-Wall", "-Wextra", "-Werror",
                "-I" + cppIncludeDir, "-I" + gnEnumDir,
                gnEnumMain.toString(), "-o", gnEnumBin.toString());
        runCmd(gnEnumBin.toString());

        // Issue #17: Reserved C++20 internal namespace boundary (`lazyproto::detail` & `lazyproto::detail::*` & `lazyproto::detail` top-level type)
        // (a) package lazyproto.detail with message gen_nested + nested type
        Path reservedPkgProto = batchProtoDir.resolve("reserved_pkg.proto");
        Files.writeString(reservedPkgProto, """
                syntax = "proto3";
                package lazyproto.detail;
                message gen_nested { int32 id = 1; }
                message Outer { message A { int32 value = 1; } A child = 1; }
                """, StandardCharsets.UTF_8);
        Path reservedPkgDesc = tmp.resolve("reserved_pkg.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + reservedPkgDesc,
                reservedPkgProto.toString());
        FileDescriptorSet fdsResPkg = FileDescriptorSet.parseFrom(Files.readAllBytes(reservedPkgDesc));

        CodeGeneratorResponse resPkgErr = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20")
                .addAllProtoFile(fdsResPkg.getFileList())
                .addFileToGenerate("reserved_pkg.proto")
                .build());
        assertTrue(resPkgErr.hasError(), "package lazyproto.detail must be rejected at compile time");
        assertTrue(resPkgErr.getError().contains("lazyproto::detail"), "Unexpected error: " + resPkgErr.getError());

        // Same proto redirected to non-reserved cpp_namespace MUST succeed and compile cleanly!
        CodeGeneratorResponse resPkgRedirectOk = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace=safe_ns")
                .addAllProtoFile(fdsResPkg.getFileList())
                .addFileToGenerate("reserved_pkg.proto")
                .build());
        assertFalse(resPkgRedirectOk.hasError(), "Redirecting away from lazyproto::detail must succeed: " + resPkgRedirectOk.getError());

        // (b) Explicit cpp_namespace=lazyproto::detail & cpp_namespace=lazyproto::detail::sub
        CodeGeneratorResponse resExplicitNs = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace=lazyproto::detail")
                .addAllProtoFile(fdsVar.getFileList())
                .addFileToGenerate("suffix_variants.proto")
                .build());
        assertTrue(resExplicitNs.hasError(), "cpp_namespace=lazyproto::detail must be rejected");

        CodeGeneratorResponse resSubNs = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace=lazyproto::detail::sub")
                .addAllProtoFile(fdsVar.getFileList())
                .addFileToGenerate("suffix_variants.proto")
                .build());
        assertTrue(resSubNs.hasError(), "cpp_namespace=lazyproto::detail::sub must be rejected");

        // (c) cpp_namespace_suffix=detail on package lazyproto
        Path lpPkgProto = batchProtoDir.resolve("lp_pkg.proto");
        Files.writeString(lpPkgProto, "syntax = \"proto3\";\npackage lazyproto;\nenum gen_nested { GN0 = 0; }\n", StandardCharsets.UTF_8);
        Path lpPkgDesc = tmp.resolve("lp_pkg.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + lpPkgDesc,
                lpPkgProto.toString());
        CodeGeneratorResponse resSuffixDetail = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20,cpp_namespace_suffix=detail")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(lpPkgDesc)).getFileList())
                .addFileToGenerate("lp_pkg.proto")
                .build());
        assertTrue(resSuffixDetail.hasError(), "package lazyproto + cpp_namespace_suffix=detail must be rejected");

        // (d) Default namespace (lazyproto) top-level message/enum named `detail`
        Path detailMsgProto = batchProtoDir.resolve("detail_msg.proto");
        Files.writeString(detailMsgProto, "syntax = \"proto3\";\nmessage detail { int32 x = 1; }\n", StandardCharsets.UTF_8);
        Path detailMsgDesc = tmp.resolve("detail_msg.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + detailMsgDesc,
                detailMsgProto.toString());
        CodeGeneratorResponse resDetailMsg = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(detailMsgDesc)).getFileList())
                .addFileToGenerate("detail_msg.proto")
                .build());
        assertTrue(resDetailMsg.hasError(), "Top-level message detail in default namespace lazyproto must be rejected");

        Path detailEnumProto = batchProtoDir.resolve("detail_enum.proto");
        Files.writeString(detailEnumProto, "syntax = \"proto3\";\nenum detail { D0 = 0; }\n", StandardCharsets.UTF_8);
        Path detailEnumDesc = tmp.resolve("detail_enum.pb");
        runCmd(protocForDesc.toString(),
                "--proto_path=" + batchProtoDir,
                "--include_imports",
                "--descriptor_set_out=" + detailEnumDesc,
                detailEnumProto.toString());
        CodeGeneratorResponse resDetailEnum = ProtocGenLazyProtoMain.generate(CodeGeneratorRequest.newBuilder()
                .setParameter("target=cpp20")
                .addAllProtoFile(FileDescriptorSet.parseFrom(Files.readAllBytes(detailEnumDesc)).getFileList())
                .addFileToGenerate("detail_enum.proto")
                .build());
        assertTrue(resDetailEnum.hasError(), "Top-level enum detail in default namespace lazyproto must be rejected");
    }

    private static String buildCppTestHarness() {
        return """
                #include "order_envelope.lazy.hpp"
                #include "open_benchmarks.lazy.hpp"
                #include "kitchen_sink.lazy.hpp"
                #include "proto2_sample.lazy.hpp"

                #include "order_envelope.pb.h"
                #include "open_benchmarks.pb.h"
                #include "kitchen_sink.pb.h"
                #include "proto2_sample.pb.h"

                #include <cmath>
                #include <cstdint>
                #include <iostream>
                #include <limits>
                #include <stdexcept>
                #include <string>

                #define CHECK(cond) do { if (!(cond)) { std::cerr << "CHECK FAILED at line " << __LINE__ << ": " #cond << "\\n"; return 1; } } while (0)

                int main() {
                    // 1. OrderEnvelopeView: FP0, FP1 across root+user+item[1], FP2 + temp std::string arena safety + split sub
                    {
                        lazyproto::bench::OrderEnvelope off;
                        off.set_order_id(10001);
                        off.set_buyer_name("bob");
                        off.set_status(-42);
                        off.set_updated_at_fixed64(0x1122334455667788ULL);
                        off.mutable_user()->set_user_id(77);
                        off.mutable_user()->set_city("Tokyo");
                        off.mutable_user()->set_vip_level(5);
                        off.mutable_user()->set_score(99.5);
                        auto* i0 = off.add_items();
                        i0->set_item_id(1); i0->set_sku("SKU-01"); i0->set_quantity(3);
                        auto* i1 = off.add_items();
                        i1->set_item_id(2); i1->set_sku("SKU-02"); i1->set_quantity(-7);
                        off.set_auth_token("secret");
                        off.set_total_cents(8888);
                        off.GetReflection()->MutableUnknownFields(&off)->AddVarint(50, 12345);
                        std::string wire = off.SerializeAsString();

                        lazyproto::bench::lazy::OrderEnvelopeView env;
                        env.wrap(wire);
                        CHECK(!env.is_scanned());
                        CHECK(env.order_id() == 10001);
                        CHECK(env.is_clean());
                        CHECK(env.to_string() == wire);

                        // FP1: same-size mutations using temporary std::string (tests ScratchArena safety under ASan!)
                        env.set_updated_at_fixed64(0xAABBCCDDEEFF0011ULL);
                        env.set_status(-99);
                        {
                            std::string tmp_city = "Paris";
                            env.user().set_city(tmp_city);
                            std::string tmp_sku = "SKU-99";
                            env.items(1).set_sku(tmp_sku);
                        }
                        CHECK(env.is_same_size_dirty_only());
                        std::string fp1 = env.to_string();
                        CHECK(fp1.size() == wire.size());
                        lazyproto::bench::OrderEnvelope dec1;
                        CHECK(dec1.ParseFromString(fp1));
                        CHECK(dec1.updated_at_fixed64() == 0xAABBCCDDEEFF0011ULL);
                        CHECK(dec1.status() == -99);
                        CHECK(dec1.user().city() == "Paris");
                        CHECK(dec1.items(1).sku() == "SKU-99");
                        CHECK(dec1.GetReflection()->GetUnknownFields(dec1).field_count() == 1);

                        // FP2 + force arena reallocation with many temporary strings
                        env.clear_auth_token();
                        for (int k = 0; k < 20; ++k) {
                            std::string dyn = "dynamic-buyer-name-padding-" + std::to_string(k);
                            env.set_buyer_name(dyn);
                        }
                        auto& added = env.add_items();
                        added.set_item_id(3).set_sku("SKU-03");
                        lazyproto::bench::OrderEnvelope dec2;
                        CHECK(dec2.ParseFromString(env.to_string()));
                        CHECK(dec2.auth_token().empty());
                        CHECK(dec2.buyer_name() == "dynamic-buyer-name-padding-19");
                        CHECK(dec2.items_size() == 3);
                        CHECK(dec2.items(2).sku() == "SKU-03");
                    }

                    // 2. OpenTelemetry 4-level deep nested PII redaction
                    {
                        lazyproto::bench::open::OtelExportTraceRequest otel_off;
                        auto* rs = otel_off.add_resource_spans();
                        auto* ra = rs->mutable_resource()->add_attributes();
                        ra->set_key("service.name"); ra->set_value("checkout");
                        auto* sp = rs->add_scope_spans()->add_spans();
                        sp->set_name("POST /pay");
                        auto* sa = sp->add_attributes();
                        sa->set_key("user.email"); sa->set_value("alice@example.com");
                        std::string wire = otel_off.SerializeAsString();

                        lazyproto::bench::open::lazy::OtelExportTraceRequestView otel;
                        otel.wrap(wire);
                        CHECK(otel.resource_spans(0).scope_spans(0).spans(0).attributes(0).key() == "user.email");
                        otel.resource_spans(0).scope_spans(0).spans(0).attributes(0).set_value("[REDACTED]");
                        auto& extra = otel.resource_spans(0).resource().add_attributes();
                        extra.set_key("env").set_value("prod");

                        lazyproto::bench::open::OtelExportTraceRequest dec;
                        CHECK(dec.ParseFromString(otel.to_string()));
                        CHECK(dec.resource_spans(0).scope_spans(0).spans(0).attributes(0).value() == "[REDACTED]");
                        CHECK(dec.resource_spans(0).resource().attributes_size() == 2);
                        CHECK(dec.resource_spans(0).resource().attributes(1).value() == "prod");
                    }

                    // 3. KitchenSink: all 15 scalars, optional zeros, oneof, packed/unpacked, maps, cycles, >64 fields, high tags, keywords, eager leaf
                    {
                        lazyproto::test::kitchensink::lazy::KitchenSinkView ks;
                        ks.init_scratch();
                        ks.set_v_int32(std::numeric_limits<int32_t>::min());
                        ks.set_v_int64(std::numeric_limits<int64_t>::min());
                        ks.set_v_uint32(0xFFFFFFFFU);
                        ks.set_v_uint64(0xFFFFFFFFFFFFFFFFULL);
                        ks.set_v_sint32(std::numeric_limits<int32_t>::min());
                        ks.set_v_sint64(std::numeric_limits<int64_t>::min());
                        ks.set_v_fixed32(0xDEADBEEFU);
                        ks.set_v_fixed64(0x0123456789ABCDEFULL);
                        ks.set_v_sfixed32(-123456);
                        ks.set_v_sfixed64(-9876543210LL);
                        ks.set_v_bool(true);
                        ks.set_v_float(-3.25f);
                        ks.set_v_double(std::numeric_limits<double>::infinity());
                        ks.set_v_string("Hello UTF8");
                        ks.set_v_bytes(std::string_view("\\x00\\x01\\xff", 3));
                        ks.set_v_top_enum_value(999);
                        ks.set_v_nested_enum(lazyproto::test::kitchensink::lazy::KitchenSinkView::NestedMode::MODE_SAFE);

                        ks.set_opt_int32(0);
                        ks.set_opt_string("");
                        ks.set_opt_bool(false);
                        ks.set_opt_bytes("");

                        ks.set_high_tag_field(7777777LL);
                        ks.set_max_tag_field("max-tag");

                        ks.add_rep_int32_packed(-1).add_rep_int32_packed(0).add_rep_int32_packed(123456);
                        ks.add_rep_int32_unpacked(-5).add_rep_int32_unpacked(42);
                        ks.add_rep_sint64(std::numeric_limits<int64_t>::min()).add_rep_sint64(999LL);
                        ks.add_rep_fixed64(555ULL);
                        ks.add_rep_float(1.5f);
                        ks.add_rep_double(-2.75);
                        ks.add_rep_bool(true).add_rep_bool(false);
                        ks.add_rep_enum_value(1).add_rep_enum_value(3);
                        ks.add_rep_string("alpha").add_rep_string("beta");
                        ks.add_rep_bytes("rawbytes");

                        ks.put_map_str_int64("k1", 100LL);
                        ks.put_map_str_int64("k2", -200LL);
                        ks.put_map_str_int64("k1", 300LL);
                        ks.put_map_int32_str(7, "seven");
                        ks.put_map_str_msg("m1").set_code(404).set_label("not-found");

                        ks.mutable_empty_msg();
                        ks.tree().set_id(1).left().set_id(2).right().set_id(3).set_name("deep");

                        std::string wire = ks.to_string();
                        lazyproto::test::kitchensink::KitchenSink off;
                        CHECK(off.ParseFromString(wire));
                        CHECK(off.v_int32() == std::numeric_limits<int32_t>::min());
                        CHECK(off.v_int64() == std::numeric_limits<int64_t>::min());
                        CHECK(off.v_uint32() == 0xFFFFFFFFU);
                        CHECK(off.v_uint64() == 0xFFFFFFFFFFFFFFFFULL);
                        CHECK(off.v_sint32() == std::numeric_limits<int32_t>::min());
                        CHECK(off.v_sint64() == std::numeric_limits<int64_t>::min());
                        CHECK(off.v_fixed32() == 0xDEADBEEFU);
                        CHECK(off.v_fixed64() == 0x0123456789ABCDEFULL);
                        CHECK(off.v_sfixed32() == -123456);
                        CHECK(off.v_sfixed64() == -9876543210LL);
                        CHECK(off.v_bool() == true);
                        CHECK(off.v_float() == -3.25f);
                        CHECK(std::isinf(off.v_double()));
                        CHECK(off.v_string() == "Hello UTF8");
                        CHECK(off.v_bytes().size() == 3);
                        CHECK(off.v_top_enum() == 999);
                        CHECK(off.has_opt_int32() && off.opt_int32() == 0);
                        CHECK(off.has_opt_string() && off.opt_string().empty());
                        CHECK(off.has_opt_bool() && !off.opt_bool());
                        CHECK(off.has_opt_bytes() && off.opt_bytes().empty());
                        CHECK(off.high_tag_field() == 7777777LL);
                        CHECK(off.max_tag_field() == "max-tag");
                        CHECK(off.rep_int32_packed_size() == 3 && off.rep_int32_packed(0) == -1);
                        CHECK(off.rep_int32_unpacked_size() == 2 && off.rep_int32_unpacked(1) == 42);
                        CHECK(off.map_str_int64().at("k1") == 300LL);
                        CHECK(off.map_str_int64().at("k2") == -200LL);
                        CHECK(off.map_int32_str().at(7) == "seven");
                        CHECK(off.map_str_msg().at("m1").code() == 404);
                        CHECK(off.has_empty_msg());
                        CHECK(off.tree().left().right().name() == "deep");

                        // Round-trip + oneof + repeated string FP1
                        ks.wrap(wire);
                        CHECK(ks.v_sint32() == std::numeric_limits<int32_t>::min());
                        CHECK(ks.map_str_int64_count() == 2U);
                        CHECK(ks.get_map_str_int64("k1") == 300LL);
                        ks.set_rep_string(1, "BETS");
                        CHECK(ks.is_same_size_dirty_only());
                        ks.set_choice_int(0);
                        CHECK(ks.choice_case() == lazyproto::test::kitchensink::lazy::KitchenSinkView::ChoiceCase::CHOICE_INT);
                        ks.set_choice_str("win");
                        CHECK(!ks.has_choice_int());
                        CHECK(ks.choice_case() == lazyproto::test::kitchensink::lazy::KitchenSinkView::ChoiceCase::CHOICE_STR);
                        ks.mutable_choice_msg().set_code(88);
                        CHECK(ks.choice_case() == lazyproto::test::kitchensink::lazy::KitchenSinkView::ChoiceCase::CHOICE_MSG);
                        lazyproto::test::kitchensink::KitchenSink off2;
                        CHECK(off2.ParseFromString(ks.to_string()));
                        CHECK(off2.choice_msg().code() == 88);
                        CHECK(off2.rep_string(1) == "BETS");

                        // >64 fields WideMessageView (FP1 + FP2)
                        lazyproto::test::kitchensink::WideMessage woff;
                        woff.set_f01(1); woff.set_f65(65); woff.set_f66("wide"); woff.set_f67(0x123456789ABCDEF0ULL);
                        woff.mutable_f70()->set_code(70);
                        std::string wwire = woff.SerializeAsString();
                        lazyproto::test::kitchensink::lazy::WideMessageView wide;
                        wide.wrap(wwire);
                        CHECK(wide.f65() == 65);
                        wide.set_f67(0xFEDCBA9876543210ULL);
                        CHECK(wide.is_same_size_dirty_only());
                        lazyproto::test::kitchensink::WideMessage wdec;
                        CHECK(wdec.ParseFromString(wide.to_string()));
                        CHECK(wdec.f67() == 0xFEDCBA9876543210ULL);

                        // KeywordFieldsView + LeafDetailView eager decode
                        lazyproto::test::kitchensink::KeywordFields kwoff;
                        kwoff.set_class_("CppClass"); kwoff.set_default_(12); kwoff.set_return_(true);
                        std::string kwwire = kwoff.SerializeAsString();
                        lazyproto::test::kitchensink::lazy::KeywordFieldsView kw;
                        kw.wrap(kwwire);
                        CHECK(kw.class_() == "CppClass");
                        CHECK(kw.default_() == 12);
                        CHECK(kw.return_() == true);

                        lazyproto::test::kitchensink::LeafDetail loff;
                        loff.set_code(-9); loff.set_label("eager"); loff.set_weight(2.5); loff.set_active(true);
                        std::string lwire = loff.SerializeAsString();
                        lazyproto::test::kitchensink::lazy::LeafDetailView leaf;
                        leaf.decode_all_eager(reinterpret_cast<const uint8_t*>(lwire.data()), 0, static_cast<uint32_t>(lwire.size()));
                        CHECK(leaf.code() == -9 && leaf.label() == "eager" && leaf.weight() == 2.5 && leaf.active());
                    }

                    // 4. Proto2 + cross-file import (common_dep.lazy.hpp)
                    {
                        lazyproto::test::p2::lazy::Proto2RecordView rec;
                        rec.init_scratch();
                        rec.set_count(0).set_note("").set_enabled(false);
                        rec.add_unpacked_ids(10).add_unpacked_ids(20);
                        rec.add_packed_ids(30).add_packed_ids(40);
                        rec.meta().set_region("us-east").set_version(9);
                        rec.set_status(lazyproto::test::common::lazy::SharedStatusView::SHARED_OK);

                        std::string wire = rec.to_string();
                        lazyproto::test::p2::Proto2Record off;
                        CHECK(off.ParseFromString(wire));
                        CHECK(off.has_count() && off.count() == 0);
                        CHECK(off.has_note() && off.note().empty());
                        CHECK(off.has_enabled() && !off.enabled());
                        CHECK(off.unpacked_ids_size() == 2 && off.packed_ids_size() == 2);
                        CHECK(off.meta().region() == "us-east" && off.meta().version() == 9);
                        CHECK(off.status() == lazyproto::test::common::SHARED_OK);
                    }

                    std::cout << "[C++20 Codegen Test] ALL CHECKS PASSED!\\n";
                    return 0;
                }
                """;
    }

    private static boolean canRun(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void runCmd(String... args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(Arrays.asList(args)).redirectErrorStream(true);
        pb.environment().put("UBSAN_OPTIONS", "halt_on_error=1:print_stacktrace=1");
        Process p = pb.start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        p.getInputStream().transferTo(bos);
        int rc = p.waitFor();
        assertEquals(0, rc, "Command failed (" + String.join(" ", args) + "):\n" + bos.toString(StandardCharsets.UTF_8));
    }

    private static CmdResult runCmdRaw(String... args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(Arrays.asList(args)).redirectErrorStream(true);
        pb.environment().put("UBSAN_OPTIONS", "halt_on_error=1:print_stacktrace=1");
        Process p = pb.start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        p.getInputStream().transferTo(bos);
        int rc = p.waitFor();
        return new CmdResult(rc, bos.toString(StandardCharsets.UTF_8));
    }

    private record CmdResult(int exitCode, String output) {}
}
