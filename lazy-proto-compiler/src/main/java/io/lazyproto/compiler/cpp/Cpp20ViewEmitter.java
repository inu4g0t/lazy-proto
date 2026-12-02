package io.lazyproto.compiler.cpp;

import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse;
import io.lazyproto.compiler.CodegenConfig;
import io.lazyproto.compiler.CodegenConfig.UnknownFieldsMode;
import io.lazyproto.compiler.ir.LazySchemaIR.*;
import io.lazyproto.compiler.java.CodeWriter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Emits zero-dependency C++20 header-only Lower-Level views ({@code *.lazy.hpp})
 * from the shared {@link SchemaModel} IR, targeting {@code lazyproto/generated_runtime.hpp}.
 *
 * <p>All class definitions use forward declarations + out-of-line {@code inline} member definitions
 * at the bottom of the header so arbitrary forward references, nested messages, and self/mutual
 * cycles compile cleanly under C++20 {@code -Wall -Wextra} and ASan/UBSan.
 */
public final class Cpp20ViewEmitter {

    private static final Set<String> CPP_KEYWORDS = Set.of(
            "alignas", "alignof", "and", "and_eq", "asm", "auto", "bitand", "bitor", "bool",
            "break", "case", "catch", "char", "char8_t", "char16_t", "char32_t", "class",
            "compl", "concept", "const", "consteval", "constexpr", "constinit", "const_cast",
            "continue", "co_await", "co_return", "co_yield", "decltype", "default", "delete",
            "do", "double", "dynamic_cast", "else", "enum", "explicit", "export", "extern",
            "false", "float", "for", "friend", "goto", "if", "inline", "int", "long",
            "mutable", "namespace", "new", "noexcept", "not", "not_eq", "nullptr", "operator",
            "or", "or_eq", "private", "protected", "public", "register", "reinterpret_cast",
            "requires", "return", "short", "signed", "sizeof", "static", "static_assert",
            "static_cast", "struct", "switch", "template", "this", "thread_local", "throw",
            "true", "try", "typedef", "typeid", "typename", "union", "unsigned", "using",
            "virtual", "void", "volatile", "wchar_t", "while", "xor", "xor_eq",
            // Reserved view & internal helper method names
            "wrap", "init_scratch", "is_scanned", "is_clean", "is_same_size_dirty_only",
            "validate_deep", "strip_unknowns_deep", "max_serialized_size", "write_to_buffer", "to_string",
            "write_spliced_to", "apply_in_place_patches", "wrap_multi_segments",
            "bind_parent", "detach_parent", "arena", "arena_const",
            "ensure_scanned", "on_scan_entry", "reset_state", "notify_parent",
            "mark_scalar_modified", "clear_scalar_slot", "on_child_mutated",
            "on_child_mutated_trampoline", "write_dirty_entry", "write_appended",
            "decode_all_eager"
    );

    private final SchemaModel schema;
    private final CodegenConfig config;
    private final Map<String, String> flatMsgSimple = new HashMap<>();
    private final Map<String, String> flatMsgQualified = new HashMap<>();
    private final Map<String, String> flatEnumSimple = new HashMap<>();
    private final Map<String, String> flatEnumQualified = new HashMap<>();

    public Cpp20ViewEmitter(SchemaModel schema, CodegenConfig config) {
        this.schema = schema;
        this.config = config;
        indexFlatNames();
    }

    private void indexFlatNames() {
        Set<String> nestedMsgs = new HashSet<>();
        Set<String> nestedEnums = new HashSet<>();
        for (MessageModel m : schema.messagesByFullName().values()) {
            for (MessageModel nm : m.nestedMessages()) nestedMsgs.add(nm.fullProtoName());
            for (EnumModel ne : m.nestedEnums()) nestedEnums.add(ne.fullProtoName());
        }
        for (EnumModel em : schema.enumsByFullName().values()) {
            if (!nestedEnums.contains(em.fullProtoName())) {
                flatEnumSimple.put(em.fullProtoName(), em.cppSimpleName());
                flatEnumQualified.put(em.fullProtoName(), em.cppQualifiedName());
            }
        }
        for (MessageModel m : schema.messagesByFullName().values()) {
            if (!nestedMsgs.contains(m.fullProtoName())) {
                String userNs = extractUserCppNamespace(m.cppQualifiedName());
                String nestedNsPrefix = "::" + nestedCppNamespace(userNs) + "::";
                flatMsgSimple.put(m.fullProtoName(), m.cppSimpleName());
                flatMsgQualified.put(m.fullProtoName(), m.cppQualifiedName());
                indexNestedFlatNamesRecursive(m, nestedNsPrefix);
            }
        }
    }

    private void indexNestedFlatNamesRecursive(MessageModel parent, String nestedNsPrefix) {
        for (EnumModel ne : parent.nestedEnums()) {
            String flat = encodeNestedFlatName(ne.fullProtoName());
            flatEnumSimple.put(ne.fullProtoName(), flat);
            flatEnumQualified.put(ne.fullProtoName(), nestedNsPrefix + flat);
        }
        for (MessageModel nm : parent.nestedMessages()) {
            String flat = encodeNestedFlatName(nm.fullProtoName());
            flatMsgSimple.put(nm.fullProtoName(), flat);
            flatMsgQualified.put(nm.fullProtoName(), nestedNsPrefix + flat);
            indexNestedFlatNamesRecursive(nm, nestedNsPrefix);
        }
    }

    private static String extractUserCppNamespace(String qualifiedName) {
        String s = qualifiedName.startsWith("::") ? qualifiedName.substring(2) : qualifiedName;
        int sep = s.lastIndexOf("::");
        return sep >= 0 ? s.substring(0, sep) : "";
    }

    /**
     * Dedicated isolated namespace inside {@code ::lazyproto::detail} (which already exists in
     * {@code generated_runtime.hpp}, so ZERO new identifiers are added to {@code ::lazyproto} or
     * any user namespace) keyed bijectively by {@code (classPrefix, classSuffix, userNs)}.
     *
     * <p>Guarantees zero collisions across:
     * <ol>
     *   <li>Top-level user types named {@code gen_nested} in the default {@code ::lazyproto} namespace.</li>
     *   <li>Top-level vs flattened nested types (e.g. {@code OuterView__lp_A} vs {@code Outer.AView}).</li>
     *   <li>Coexisting headers generated from the same schema with different {@code class_prefix}/{@code class_suffix}.</li>
     *   <li>Cross-batch dependency/consumer generation with identical config.</li>
     * </ol>
     */
    private String nestedCppNamespace(String userNs) {
        String variantTag = "p0" + escapeFlatSegment(config.classPrefix())
                + "__lp_s0" + escapeFlatSegment(config.classSuffix());
        if (userNs == null || userNs.isEmpty()) {
            return "lazyproto::detail::gen_nested::" + variantTag + "::global";
        }
        return "lazyproto::detail::gen_nested::" + variantTag + "::ns::" + userNs;
    }

    private static String escapeFlatSegment(String segment) {
        return segment.replace("__lp", "__lpx");
    }

    /**
     * Batch-independent bijective encoding of a nested type's full proto path:
     * escapes every {@code "__lp"} in each dot-separated segment to {@code "__lpx"}
     * and joins segments with {@code "__lp_"}.
     */
    private static String encodeNestedFlatName(String fullProtoName) {
        String trimmed = fullProtoName.startsWith(".") ? fullProtoName.substring(1) : fullProtoName;
        String[] parts = trimmed.split("\\.");
        StringBuilder sb = new StringBuilder(trimmed.length() + parts.length * 5);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append("__lp_");
            sb.append(escapeFlatSegment(parts[i]));
        }
        return sb.toString();
    }

    private String flatSimple(MessageModel mm) {
        return flatMsgSimple.getOrDefault(mm.fullProtoName(), mm.cppSimpleName());
    }

    private String flatSimple(EnumModel em) {
        return flatEnumSimple.getOrDefault(em.fullProtoName(), em.cppSimpleName());
    }

    public List<CodeGeneratorResponse.File> emitAll() {
        List<CodeGeneratorResponse.File> out = new ArrayList<>();
        for (FileModel file : schema.filesToGenerate()) {
            out.add(emitHeaderFile(file));
        }
        return out;
    }

    public static String headerPathForProto(String protoFileName) {
        String base = protoFileName.endsWith(".proto")
                ? protoFileName.substring(0, protoFileName.length() - 6)
                : protoFileName;
        return base + ".lazy.hpp";
    }

    private CodeGeneratorResponse.File emitHeaderFile(FileModel file) {
        String ns = file.resolvedCppNamespace();
        validateCppNamespaceBoundary(file.protoFileName(), ns, file.topLevelMessages(), file.topLevelEnums());

        CodeWriter w = new CodeWriter();
        w.line("// Generated by protoc-gen-lazyproto (target=cpp20). DO NOT EDIT!");
        w.line("// Source: " + file.protoFileName());
        w.line("#pragma once");
        w.blankLine();
        w.line("#include \"lazyproto/generated_runtime.hpp\"");
        for (String dep : file.dependencies()) {
            w.line("#include \"" + headerPathForProto(dep) + "\"");
        }
        w.blankLine();

        boolean hasNs = ns != null && !ns.isEmpty();
        boolean hasNested = hasAnyNestedTypes(file);
        String nestedNs = nestedCppNamespace(ns);

        // Phase 1a: Flattened nested enums & forward declarations of nested messages (in isolated gen_nested namespace)
        if (hasNested) {
            w.line("namespace " + nestedNs + " {");
            w.blankLine();
            for (MessageModel mm : file.topLevelMessages()) {
                emitNestedEnumsFlatRecursive(w, mm);
            }
            for (MessageModel mm : file.topLevelMessages()) {
                emitNestedForwardDeclsFlatRecursive(w, mm);
            }
            w.blankLine();
            w.line("} // namespace " + nestedNs);
            w.blankLine();
        }

        // Phase 1b: Top-level enums & forward declarations of top-level messages (in user namespace)
        if (hasNs) {
            w.line("namespace " + ns + " {");
            w.blankLine();
        }
        for (EnumModel em : file.topLevelEnums()) {
            emitEnum(w, em);
            w.blankLine();
        }
        for (MessageModel mm : file.topLevelMessages()) {
            w.line("class " + flatSimple(mm) + ";");
        }
        if (!file.topLevelMessages().isEmpty()) {
            w.blankLine();
        }
        if (hasNs) {
            w.line("} // namespace " + ns);
            w.blankLine();
        }

        // Phase 2a: Flattened nested message class declarations
        if (hasNested) {
            w.line("namespace " + nestedNs + " {");
            w.blankLine();
            for (MessageModel mm : file.topLevelMessages()) {
                emitNestedClassDeclsFlatRecursive(w, mm);
            }
            w.line("} // namespace " + nestedNs);
            w.blankLine();
        }

        // Phase 2b: Top-level message class declarations (exposing `using Nested = ::lazyproto::gen_nested::...;`)
        if (hasNs) {
            w.line("namespace " + ns + " {");
            w.blankLine();
        }
        for (MessageModel mm : file.topLevelMessages()) {
            emitMessageClassDecl(w, mm);
            w.blankLine();
        }
        if (hasNs) {
            w.line("} // namespace " + ns);
            w.blankLine();
        }

        // Phase 3a: Out-of-line inline definitions for nested messages (all types complete)
        if (hasNested) {
            w.line("namespace " + nestedNs + " {");
            w.blankLine();
            for (MessageModel mm : file.topLevelMessages()) {
                emitNestedOutOfLineDefsRecursive(w, mm);
            }
            w.line("} // namespace " + nestedNs);
            w.blankLine();
        }

        // Phase 3b: Out-of-line inline definitions for top-level messages
        if (hasNs) {
            w.line("namespace " + ns + " {");
            w.blankLine();
        }
        for (MessageModel mm : file.topLevelMessages()) {
            emitMessageOutOfLineDefs(w, mm, flatSimple(mm));
        }
        if (hasNs) {
            w.line("} // namespace " + ns);
        }

        return CodeGeneratorResponse.File.newBuilder()
                .setName(headerPathForProto(file.protoFileName()))
                .setContent(w.toString())
                .build();
    }

    private static void validateCppNamespaceBoundary(
            String fileName, String resolvedNs, List<MessageModel> topMsgs, List<EnumModel> topEnums) {
        if (resolvedNs == null || resolvedNs.isEmpty()) {
            return;
        }
        String norm = resolvedNs.startsWith("::") ? resolvedNs.substring(2) : resolvedNs;
        if (norm.equals("lazyproto::detail") || norm.startsWith("lazyproto::detail::")) {
            throw new IllegalArgumentException(
                    "Unsupported C++20 target namespace '" + resolvedNs + "' in '" + fileName
                    + "': 'lazyproto::detail' and its sub-namespaces are reserved for lazy-proto internal runtime/codegen "
                    + "(see UNSUPPORTED.md). Configure a different package, cpp_namespace, or cpp_namespace_suffix.");
        }
        if ("lazyproto".equals(norm)) {
            for (MessageModel mm : topMsgs) {
                if ("detail".equals(mm.cppSimpleName())) {
                    throw new IllegalArgumentException(
                            "Unsupported top-level C++20 message '" + mm.fullProtoName() + "' in namespace 'lazyproto': "
                            + "'lazyproto::detail' is reserved for lazy-proto internal runtime/codegen (see UNSUPPORTED.md). "
                            + "Configure package, class_prefix/class_suffix, cpp_namespace, or cpp_namespace_suffix.");
                }
            }
            for (EnumModel em : topEnums) {
                if ("detail".equals(em.cppSimpleName())) {
                    throw new IllegalArgumentException(
                            "Unsupported top-level C++20 enum '" + em.fullProtoName() + "' in namespace 'lazyproto': "
                            + "'lazyproto::detail' is reserved for lazy-proto internal runtime/codegen (see UNSUPPORTED.md). "
                            + "Configure package, class_prefix/class_suffix, cpp_namespace, or cpp_namespace_suffix.");
                }
            }
        }
    }

    private static boolean hasAnyNestedTypes(FileModel file) {
        for (MessageModel mm : file.topLevelMessages()) {
            if (!mm.nestedEnums().isEmpty() || !mm.nestedMessages().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    // =========================================================================
    // Enum Emission
    // =========================================================================

    private void emitNestedEnumsFlatRecursive(CodeWriter w, MessageModel mm) {
        for (EnumModel ne : mm.nestedEnums()) {
            emitEnum(w, ne);
            w.blankLine();
        }
        for (MessageModel nm : mm.nestedMessages()) {
            emitNestedEnumsFlatRecursive(w, nm);
        }
    }

    private void emitNestedForwardDeclsFlatRecursive(CodeWriter w, MessageModel mm) {
        for (MessageModel nm : mm.nestedMessages()) {
            w.line("class " + flatSimple(nm) + ";");
            emitNestedForwardDeclsFlatRecursive(w, nm);
        }
    }

    private void emitNestedClassDeclsFlatRecursive(CodeWriter w, MessageModel mm) {
        for (MessageModel nm : mm.nestedMessages()) {
            emitMessageClassDecl(w, nm);
            w.blankLine();
            emitNestedClassDeclsFlatRecursive(w, nm);
        }
    }

    private void emitNestedOutOfLineDefsRecursive(CodeWriter w, MessageModel mm) {
        for (MessageModel nm : mm.nestedMessages()) {
            emitNestedOutOfLineDefsRecursive(w, nm);
            emitMessageOutOfLineDefs(w, nm, flatSimple(nm));
        }
    }

    private void emitEnum(CodeWriter w, EnumModel em) {
        w.openBlock("enum class " + flatSimple(em) + " : int32_t");
        for (int i = 0; i < em.values().size(); i++) {
            EnumValueModel v = em.values().get(i);
            String comma = (i + 1 < em.values().size()) ? "," : "";
            w.line(escapeCppIdent(v.name()) + " = " + v.number() + comma);
        }
        w.closeBlock(";");
    }

    // =========================================================================
    // Phase 2: Class Declaration
    // =========================================================================

    private void emitMessageClassDecl(CodeWriter w, MessageModel mm) {
        String cls = flatSimple(mm);
        int numFields = mm.fields().size();
        int maskSlots = Math.max(1, numFields);

        w.openBlock("class " + cls);
        w.dedent();
        w.line("public:");
        w.indent();

        // Nested enum & message type aliases (pointing to flat namespace-scope types so arbitrary forward refs compile!)
        for (EnumModel ne : mm.nestedEnums()) {
            w.line("using " + ne.cppSimpleName() + " = " + flatEnumQualified.getOrDefault(ne.fullProtoName(), flatSimple(ne)) + ";");
        }
        for (MessageModel nm : mm.nestedMessages()) {
            w.line("using " + nm.cppSimpleName() + " = " + flatMsgQualified.getOrDefault(nm.fullProtoName(), flatSimple(nm)) + ";");
        }
        if (!mm.nestedEnums().isEmpty() || !mm.nestedMessages().isEmpty()) {
            w.blankLine();
        }

        // Oneof case enums
        for (OneofModel oo : mm.oneofs()) {
            String enumName = oo.pascalName() + "Case";
            w.openBlock("enum class " + enumName + " : uint32_t");
            w.line("NOT_SET = 0" + (oo.memberSlots().isEmpty() ? "" : ","));
            for (int i = 0; i < oo.memberSlots().size(); i++) {
                FieldModel f = mm.fields().get(oo.memberSlots().get(i));
                String comma = (i + 1 < oo.memberSlots().size()) ? "," : "";
                w.line(escapeCppIdent(f.upperSnakeName()) + " = " + f.fieldNumber() + comma);
            }
            w.closeBlock(";");
            w.blankLine();
        }

        // Slot & field-number constants
        for (FieldModel f : mm.fields()) {
            w.line("static constexpr uint32_t SLOT_" + f.upperSnakeName() + " = " + f.slot() + "U;");
            w.line("static constexpr uint32_t FN_" + f.upperSnakeName() + " = " + f.fieldNumber() + "U;");
        }
        if (!mm.fields().isEmpty()) {
            w.blankLine();
        }

        // Constructors / Destructor (out-of-line so unique_ptr<IncompleteType> is always valid)
        w.line(cls + "() noexcept;");
        w.line("~" + cls + "() noexcept;");
        w.line(cls + "(const " + cls + "&) = delete;");
        w.line(cls + "& operator=(const " + cls + "&) = delete;");
        w.blankLine();

        // Core lifecycle & serialization declarations
        w.line(cls + "& wrap(const uint8_t* buf, uint32_t off, uint32_t len) noexcept;");
        w.line(cls + "& wrap(const uint8_t* buf, size_t len) noexcept { return wrap(buf, 0U, static_cast<uint32_t>(len)); }");
        w.line(cls + "& wrap(std::string_view wire) noexcept { return wrap(reinterpret_cast<const uint8_t*>(wire.data()), 0U, static_cast<uint32_t>(wire.size())); }");
        w.line(cls + "& wrap(const std::string& wire) noexcept { return wrap(std::string_view(wire)); }");
        w.line(cls + "& wrap(std::string&&) = delete; // Prevent dangling view over temporary std::string");
        w.line(cls + "& init_scratch() noexcept;");
        w.line("void wrap_multi_segments(const uint8_t* buf, const ::lazyproto::TapeEntry* parent_entries, const uint32_t* seg_indices, uint32_t seg_count);");
        w.line("void bind_parent(void* parent, ::lazyproto::detail::ParentHook::NotifyFn fn, uint32_t parent_slot, int32_t child_idx, ::lazyproto::ScratchArena* shared_arena) noexcept;");
        w.line("void detach_parent() noexcept;");
        w.blankLine();
        w.line("bool is_scanned() const noexcept { return scanned_; }");
        w.line("bool is_clean() const noexcept;");
        w.line("bool is_same_size_dirty_only() const noexcept;");
        w.line("void validate_deep();");
        if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
            w.line("void strip_unknowns_deep();");
        }
        w.blankLine();
        if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
            w.line("size_t max_serialized_size();");
            w.line("size_t write_to_buffer(uint8_t* out_buf, size_t cap);");
            w.line("std::string to_string();");
        } else {
            w.line("size_t max_serialized_size() const noexcept;");
            w.line("size_t write_to_buffer(uint8_t* out_buf, size_t cap) const;");
            w.line("std::string to_string() const;");
        }
        w.line("void write_spliced_to(::lazyproto::WireWriter& w) const noexcept;");
        w.line("void apply_in_place_patches(uint8_t* target, uint32_t base_offset) const noexcept;");
        if (mm.isEagerLeafCandidate()) {
            w.line(cls + "& decode_all_eager(const uint8_t* buf, uint32_t off, uint32_t len);");
        }
        w.blankLine();

        // Oneof public declarations
        for (OneofModel oo : mm.oneofs()) {
            String enumName = oo.pascalName() + "Case";
            w.line(enumName + " " + oo.protoName() + "_case();");
            w.line(cls + "& clear_" + oo.protoName() + "();");
        }

        // Field public declarations
        for (FieldModel f : mm.fields()) {
            emitFieldDecls(w, mm, f);
        }

        // Private state
        w.blankLine();
        w.dedent();
        w.line("private:");
        w.indent();

        w.line("const uint8_t* buf_ = nullptr;");
        w.line("uint32_t raw_off_ = 0;");
        w.line("uint32_t raw_len_ = 0;");
        w.line("::lazyproto::TapeStorage<" + mm.initialTapeCap() + "> tape_;");
        w.line("::lazyproto::ScratchArena own_arena_;");
        w.line("::lazyproto::ScratchArena* active_arena_ = nullptr;");
        if (numFields > 0) {
            w.line("int32_t slot_tape_idx_[" + numFields + "];");
        }
        w.line("bool scanned_ = false;");
        if (mm.isEagerLeafCandidate()) {
            w.line("bool eager_decoded_ = false;");
        }
        if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
            w.line("bool unknowns_stripped_ = false;");
        }
        w.line("bool multi_segment_ = false;");
        w.line("bool has_deleted_ = false;");
        w.line("bool has_shadowed_ = false;");
        w.line("::lazyproto::detail::BitMask<" + maskSlots + "> present_mask_;");
        w.line("::lazyproto::detail::BitMask<" + maskSlots + "> decoded_mask_;");
        w.line("::lazyproto::detail::BitMask<" + maskSlots + "> same_size_dirty_mask_;");
        w.line("::lazyproto::detail::BitMask<" + maskSlots + "> var_size_dirty_mask_;");
        w.line("::lazyproto::detail::BitMask<" + maskSlots + "> appended_mask_;");
        w.line("::lazyproto::detail::ParentHook parent_hook_;");

        for (OneofModel oo : mm.oneofs()) {
            w.line("uint32_t " + oo.protoName() + "_case_ = 0;");
        }

        // Per-field private members
        for (FieldModel f : mm.fields()) {
            String fn = f.protoName();
            switch (f.cardinality()) {
                case SINGULAR -> {
                    switch (f.type()) {
                        case INT32, SINT32, SFIXED32, ENUM -> w.line("int32_t " + fn + "_val_ = 0;");
                        case UINT32, FIXED32 -> w.line("uint32_t " + fn + "_val_ = 0;");
                        case INT64, SINT64, SFIXED64 -> w.line("int64_t " + fn + "_val_ = 0;");
                        case UINT64, FIXED64 -> w.line("uint64_t " + fn + "_val_ = 0;");
                        case FLOAT -> w.line("float " + fn + "_val_ = 0.0f;");
                        case DOUBLE -> w.line("double " + fn + "_val_ = 0.0;");
                        case BOOL -> w.line("bool " + fn + "_val_ = false;");
                        case STRING, BYTES -> w.line("::lazyproto::detail::StringSlotValue " + fn + "_str_;");
                        case MESSAGE -> {
                            String ct = resolveCppType(f.typeFullName());
                            w.line("std::unique_ptr<" + ct + "> " + fn + "_msg_;");
                            w.line("std::vector<uint32_t> " + fn + "_seg_tape_idx_;");
                            w.line("bool " + fn + "_cleared_ = false;");
                        }
                    }
                }
                case REPEATED -> {
                    if (f.type() == FieldType.MESSAGE) {
                        String ct = resolveCppType(f.typeFullName());
                        w.line("::lazyproto::detail::RepeatedMessageField<" + ct + "> " + fn + "_slot_;");
                    } else if (f.type().isStringOrBytes()) {
                        w.line("::lazyproto::detail::RepeatedBytesField " + fn + "_slot_;");
                    } else {
                        String elemT = cppPrimitiveType(f.type());
                        w.line("::lazyproto::detail::RepeatedPrimitiveField<" + elemT + ", " + cppScalarKind(f.type()) + "> " + fn + "_slot_;");
                    }
                }
                case MAP -> {
                    String et = resolveCppType(f.mapEntryFullName());
                    w.line("::lazyproto::detail::RepeatedMessageField<" + et + "> " + fn + "_slot_;");
                }
            }
        }

        w.blankLine();
        w.line("::lazyproto::ScratchArena* arena() noexcept { return active_arena_ != nullptr ? active_arena_ : &own_arena_; }");
        w.line("const ::lazyproto::ScratchArena* arena_const() const noexcept { return active_arena_ != nullptr ? active_arena_ : &own_arena_; }");
        w.line("void reset_state() noexcept;");
        w.line("void ensure_scanned();");
        w.line("void on_scan_entry(uint32_t idx, ::lazyproto::TapeEntry& e);");
        if (numFields > 0) {
            w.line("void mark_scalar_modified(uint32_t slot, uint8_t expected_wt, uint32_t new_val_len) noexcept;");
            w.line("void clear_scalar_slot(uint32_t slot) noexcept;");
        }
        if (mm.fields().stream().anyMatch(f -> f.cardinality() == Cardinality.REPEATED && f.type().isStringOrBytes())) {
            w.line("void sync_bytes_slot_dirty(uint32_t slot, const ::lazyproto::detail::RepeatedBytesField& s) noexcept;");
        }
        w.line("void notify_parent() const noexcept { parent_hook_.notify(); }");
        w.line("static void on_child_mutated_trampoline(void* self, uint32_t slot, int32_t child_idx) noexcept;");
        w.line("void on_child_mutated(uint32_t slot, int32_t child_idx) noexcept;");
        w.line("void write_dirty_entry(uint32_t tape_idx, const ::lazyproto::TapeEntry& e, ::lazyproto::WireWriter& w) const noexcept;");
        w.line("void write_appended(::lazyproto::WireWriter& w) const noexcept;");

        for (OneofModel oo : mm.oneofs()) {
            w.line("void clear_other_oneof_" + oo.protoName() + "(uint32_t keep_fn) noexcept;");
            w.line("void shadow_other_oneof_on_scan_" + oo.protoName() + "(uint32_t keep_fn) noexcept;");
        }
        for (FieldModel f : mm.fields()) {
            if (f.cardinality() == Cardinality.SINGULAR) {
                w.line("void clear_" + f.protoName() + "_internal() noexcept;");
            } else if (f.cardinality() == Cardinality.MAP) {
                MessageModel entryMsg = schema.messagesByFullName().get(f.mapEntryFullName());
                String keyType = cppMapKeyType(entryMsg.fields().get(0));
                w.line("bool remove_" + f.protoName() + "_internal(" + keyType + " key);");
            }
        }

        w.closeBlock(";");
    }

    private void emitFieldDecls(CodeWriter w, MessageModel mm, FieldModel f) {
        String cls = flatSimple(mm);
        String fn = f.protoName();
        String getter = escapeCppIdent(fn);

        switch (f.cardinality()) {
            case SINGULAR -> {
                w.line("bool has_" + fn + "();");
                switch (f.type()) {
                    case INT32, UINT32, SINT32, FIXED32, SFIXED32, INT64, UINT64, SINT64, FIXED64, SFIXED64, FLOAT, DOUBLE, BOOL -> {
                        String t = cppPrimitiveType(f.type());
                        w.line(t + " " + getter + "();");
                        w.line(cls + "& set_" + fn + "(" + t + " v);");
                        w.line(cls + "& clear_" + fn + "();");
                    }
                    case ENUM -> {
                        String et = resolveCppEnumType(f.typeFullName());
                        w.line("int32_t " + fn + "_value();");
                        w.line(et + " " + getter + "();");
                        w.line(cls + "& set_" + fn + "_value(int32_t v);");
                        w.line(cls + "& set_" + fn + "(" + et + " v);");
                        w.line(cls + "& clear_" + fn + "();");
                    }
                    case STRING, BYTES -> {
                        w.line("std::string_view " + getter + "();");
                        w.line(cls + "& set_" + fn + "(std::string_view v);");
                        w.line(cls + "& set_" + fn + "_borrowed(std::string_view v);");
                        w.line(cls + "& clear_" + fn + "();");
                    }
                    case MESSAGE -> {
                        String ct = resolveCppType(f.typeFullName());
                        w.line(ct + "& " + getter + "();");
                        w.line(ct + "& mutable_" + fn + "();");
                        w.line(cls + "& clear_" + fn + "();");
                    }
                }
            }
            case REPEATED -> {
                w.line("uint32_t " + fn + "_count();");
                if (f.type() == FieldType.MESSAGE) {
                    String ct = resolveCppType(f.typeFullName());
                    w.line(ct + "& " + getter + "(uint32_t index);");
                    w.line(ct + "& add_" + fn + "();");
                } else if (f.type().isStringOrBytes()) {
                    w.line("std::string_view " + getter + "(uint32_t index);");
                    w.line(cls + "& set_" + fn + "(uint32_t index, std::string_view v);");
                    w.line(cls + "& set_" + fn + "_borrowed(uint32_t index, std::string_view v);");
                    w.line(cls + "& add_" + fn + "(std::string_view v);");
                    w.line(cls + "& add_" + fn + "_borrowed(std::string_view v);");
                } else if (f.type() == FieldType.ENUM) {
                    String et = resolveCppEnumType(f.typeFullName());
                    w.line("int32_t " + fn + "_value(uint32_t index);");
                    w.line(et + " " + getter + "(uint32_t index);");
                    w.line(cls + "& set_" + fn + "_value(uint32_t index, int32_t v);");
                    w.line(cls + "& set_" + fn + "(uint32_t index, " + et + " v);");
                    w.line(cls + "& add_" + fn + "_value(int32_t v);");
                    w.line(cls + "& add_" + fn + "(" + et + " v);");
                } else {
                    String t = cppPrimitiveType(f.type());
                    w.line(t + " " + getter + "(uint32_t index);");
                    w.line(cls + "& set_" + fn + "(uint32_t index, " + t + " v);");
                    w.line(cls + "& add_" + fn + "(" + t + " v);");
                }
                w.line(cls + "& clear_" + fn + "();");
            }
            case MAP -> {
                MessageModel entryMsg = schema.messagesByFullName().get(f.mapEntryFullName());
                String et = resolveCppType(f.mapEntryFullName());
                FieldModel kf = entryMsg.fields().get(0);
                FieldModel vf = entryMsg.fields().get(1);
                String kt = cppMapKeyType(kf);

                w.line("uint32_t " + fn + "_raw_entry_count();");
                w.line(et + "& " + fn + "_entry(uint32_t index);");
                w.line("uint32_t " + fn + "_count();");
                w.line("bool contains_" + fn + "(" + kt + " key);");
                if (vf.type() == FieldType.MESSAGE) {
                    String vt = resolveCppType(vf.typeFullName());
                    w.line(vt + "* get_" + fn + "(" + kt + " key);");
                    w.line(vt + "& put_" + fn + "(" + kt + " key);");
                } else {
                    String vt = cppMapValueType(vf);
                    w.line(vt + " get_" + fn + "_or_default(" + kt + " key, " + vt + " def);");
                    w.line(vt + " get_" + fn + "(" + kt + " key);");
                    w.line(cls + "& put_" + fn + "(" + kt + " key, " + vt + " value);");
                }
                w.line(cls + "& remove_" + fn + "(" + kt + " key);");
                w.line(cls + "& clear_" + fn + "();");
            }
        }
    }

    // =========================================================================
    // Phase 3: Out-of-Line Inline Definitions
    // =========================================================================

    private void emitMessageOutOfLineDefs(CodeWriter w, MessageModel mm, String scope) {
        int numFields = mm.fields().size();

        // Constructor & Destructor
        w.openBlock("inline " + scope + "::" + scope + "() noexcept");
        if (numFields > 0) {
            w.line("std::memset(slot_tape_idx_, -1, sizeof(slot_tape_idx_));");
        }
        w.closeBlock();
        w.line("inline " + scope + "::~" + scope + "() noexcept = default;");
        w.blankLine();

        // Lifecycle
        w.openBlock("inline " + scope + "& " + scope + "::wrap(const uint8_t* buf, uint32_t off, uint32_t len) noexcept");
        w.line("buf_ = buf;");
        w.line("raw_off_ = off;");
        w.line("raw_len_ = len;");
        w.line("tape_.reset();");
        w.line("reset_state();");
        w.line("return *this;");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline " + scope + "& " + scope + "::init_scratch() noexcept");
        w.line("wrap(nullptr, 0U, 0U);");
        w.line("scanned_ = true;");
        w.line("return *this;");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::wrap_multi_segments(const uint8_t* buf, const ::lazyproto::TapeEntry* parent_entries, const uint32_t* seg_indices, uint32_t seg_count)");
        w.line("wrap(buf, 0U, 0U);");
        w.line("multi_segment_ = true;");
        w.line("scanned_ = true;");
        w.line("uint32_t total = 0;");
        w.openBlock("for (uint32_t i = 0; i < seg_count; ++i)");
        w.line("const ::lazyproto::TapeEntry& se = parent_entries[seg_indices[i]];");
        w.line("total += se.value_length();");
        w.line("::lazyproto::scan_wire_range(buf, se.value_offset(), se.record_end, tape_, [this](uint32_t idx, ::lazyproto::TapeEntry& e) { on_scan_entry(idx, e); });");
        w.closeBlock();
        w.line("raw_off_ = parent_entries[seg_indices[0]].value_offset();");
        w.line("raw_len_ = total;");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::bind_parent(void* parent, ::lazyproto::detail::ParentHook::NotifyFn fn, uint32_t parent_slot, int32_t child_idx, ::lazyproto::ScratchArena* shared_arena) noexcept");
        w.line("parent_hook_.bind(parent, fn, parent_slot, child_idx, shared_arena);");
        w.line("active_arena_ = shared_arena;");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::detach_parent() noexcept");
        w.line("parent_hook_.detach();");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::reset_state() noexcept");
        w.openBlock("if (!parent_hook_.is_bound())");
        w.line("active_arena_ = nullptr;");
        w.line("own_arena_.reset();");
        w.closeBlock();
        w.line("scanned_ = false;");
        if (mm.isEagerLeafCandidate()) {
            w.line("eager_decoded_ = false;");
        }
        if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
            w.line("unknowns_stripped_ = false;");
        }
        w.line("multi_segment_ = false;");
        w.line("has_deleted_ = false;");
        w.line("has_shadowed_ = false;");
        w.line("present_mask_.reset();");
        w.line("decoded_mask_.reset();");
        w.line("same_size_dirty_mask_.reset();");
        w.line("var_size_dirty_mask_.reset();");
        w.line("appended_mask_.reset();");
        if (numFields > 0) {
            w.line("std::memset(slot_tape_idx_, -1, sizeof(slot_tape_idx_));");
        }
        for (OneofModel oo : mm.oneofs()) {
            w.line(oo.protoName() + "_case_ = 0;");
        }
        for (FieldModel f : mm.fields()) {
            String fn = f.protoName();
            switch (f.cardinality()) {
                case SINGULAR -> {
                    if (f.type().isStringOrBytes()) {
                        w.line(fn + "_str_.reset();");
                    } else if (f.type() == FieldType.MESSAGE) {
                        w.line(fn + "_seg_tape_idx_.clear();");
                        w.line(fn + "_cleared_ = false;");
                        w.line("if (" + fn + "_msg_) " + fn + "_msg_->detach_parent();");
                    }
                }
                case REPEATED, MAP -> w.line(fn + "_slot_.reset();");
            }
        }
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline bool " + scope + "::is_clean() const noexcept");
        w.line("return !multi_segment_ && !has_deleted_ && decltype(present_mask_)::all_zero(same_size_dirty_mask_, var_size_dirty_mask_, appended_mask_);");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline bool " + scope + "::is_same_size_dirty_only() const noexcept");
        w.line("return !multi_segment_ && !has_deleted_ && !has_shadowed_ && decltype(present_mask_)::all_zero(var_size_dirty_mask_, appended_mask_) && !same_size_dirty_mask_.is_zero();");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::validate_deep()");
        w.line("ensure_scanned();");
        for (FieldModel f : mm.fields()) {
            String fn = f.protoName();
            if (f.cardinality() == Cardinality.SINGULAR && f.type() == FieldType.MESSAGE) {
                w.openBlock("if (!" + fn + "_seg_tape_idx_.empty() || present_mask_.test(" + f.slot() + "U))");
                w.line(escapeCppIdent(fn) + "().validate_deep();");
                w.closeBlock();
            } else if ((f.cardinality() == Cardinality.REPEATED && f.type() == FieldType.MESSAGE)
                    || f.cardinality() == Cardinality.MAP) {
                w.line(fn + "_slot_.validate_all(buf_, tape_, this, &on_child_mutated_trampoline, " + f.slot() + "U, arena());");
            } else if (f.cardinality() == Cardinality.REPEATED && f.type().isPackable()) {
                w.line(fn + "_slot_.ensure_decoded(buf_, tape_);");
            }
        }
        w.closeBlock();

        // Scanner
        w.blankLine();
        w.openBlock("inline void " + scope + "::ensure_scanned()");
        if (mm.isEagerLeafCandidate()) {
            w.openBlock("if (!scanned_ || eager_decoded_) [[unlikely]]");
            w.line("scanned_ = true;");
            w.line("eager_decoded_ = false;");
        } else {
            w.openBlock("if (!scanned_) [[unlikely]]");
            w.line("scanned_ = true;");
        }
        w.openBlock("if (buf_ != nullptr && raw_len_ > 0U)");
        w.line("::lazyproto::scan_wire_range(buf_, raw_off_, raw_off_ + raw_len_, tape_, [this](uint32_t idx, ::lazyproto::TapeEntry& e) { on_scan_entry(idx, e); });");
        w.closeBlock();
        w.closeBlock();
        w.closeBlock();

        if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
            w.blankLine();
            w.openBlock("inline void " + scope + "::strip_unknowns_deep()");
            w.line("if (unknowns_stripped_) return;");
            w.line("ensure_scanned();");
            w.line("if (has_deleted_) notify_parent();");
            for (FieldModel f : mm.fields()) {
                String fn = f.protoName();
                if (f.cardinality() == Cardinality.SINGULAR && f.type() == FieldType.MESSAGE) {
                    w.openBlock("if (!" + fn + "_cleared_ && (!" + fn + "_seg_tape_idx_.empty() || present_mask_.test(" + f.slot() + "U)))");
                    w.line(escapeCppIdent(fn) + "().strip_unknowns_deep();");
                    w.closeBlock();
                } else if ((f.cardinality() == Cardinality.REPEATED && f.type() == FieldType.MESSAGE)
                        || f.cardinality() == Cardinality.MAP) {
                    w.openBlock("for (uint32_t i = 0, n = " + fn + "_slot_.count(); i < n; ++i)");
                    w.line(fn + "_slot_.get(i, buf_, tape_, this, &on_child_mutated_trampoline, " + f.slot() + "U, arena()).strip_unknowns_deep();");
                    w.closeBlock();
                }
            }
            w.line("unknowns_stripped_ = true;");
            w.closeBlock();
        }

        w.blankLine();
        w.openBlock("inline void " + scope + "::on_scan_entry(uint32_t idx, ::lazyproto::TapeEntry& e)");
        if (numFields == 0) {
            w.line("(void)idx;");
            if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
                w.line("e.flags = ::lazyproto::FLAG_DELETED;");
                w.line("has_deleted_ = true;");
            } else {
                w.line("(void)e;");
            }
            w.closeBlock();
        } else {
            w.line("const uint8_t wt = e.wire_type();");
            w.openBlock("switch (e.field_number())");
            for (FieldModel f : mm.fields()) {
                String fn = f.protoName();
                w.openBlock("case " + f.fieldNumber() + "U:");
                switch (f.cardinality()) {
                    case REPEATED -> {
                        if (f.type() == FieldType.MESSAGE || f.type().isStringOrBytes()) {
                            w.openBlock("if (wt == ::lazyproto::WIRETYPE_LENGTH_DELIMITED)");
                            w.line("uint32_t ord = " + fn + "_slot_.record_item(idx);");
                            w.line("tape_[idx].reserved = ord < 0xFFFFU ? static_cast<uint16_t>(ord) : static_cast<uint16_t>(0xFFFFU);");
                            w.line("present_mask_.set(" + f.slot() + "U);");
                            emitCppUnknownDropElse(w);
                            w.closeBlock();
                        } else {
                            String elemWt = cppWireTypeConst(f.type().wireType());
                            w.openBlock("if (wt == ::lazyproto::WIRETYPE_LENGTH_DELIMITED || wt == " + elemWt + ")");
                            w.line(fn + "_slot_.record_chunk(idx);");
                            w.line("present_mask_.set(" + f.slot() + "U);");
                            emitCppUnknownDropElse(w);
                            w.closeBlock();
                        }
                    }
                    case MAP -> {
                        w.openBlock("if (wt == ::lazyproto::WIRETYPE_LENGTH_DELIMITED)");
                        w.line("uint32_t ord = " + fn + "_slot_.record_item(idx);");
                        w.line("tape_[idx].reserved = ord < 0xFFFFU ? static_cast<uint16_t>(ord) : static_cast<uint16_t>(0xFFFFU);");
                        w.line("present_mask_.set(" + f.slot() + "U);");
                        emitCppUnknownDropElse(w);
                        w.closeBlock();
                    }
                    case SINGULAR -> {
                        String expectedWt = cppWireTypeConst(f.type().wireType());
                        w.openBlock("if (wt == " + expectedWt + ")");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("shadow_other_oneof_on_scan_" + oo.protoName() + "(" + f.fieldNumber() + "U);");
                            w.line(oo.protoName() + "_case_ = " + f.fieldNumber() + "U;");
                        }
                        if (f.type() == FieldType.MESSAGE) {
                            w.line(fn + "_seg_tape_idx_.push_back(idx);");
                            w.line("slot_tape_idx_[" + f.slot() + "] = static_cast<int32_t>(idx);");
                            w.line("present_mask_.set(" + f.slot() + "U);");
                        } else {
                            w.line("int32_t prev = slot_tape_idx_[" + f.slot() + "];");
                            w.line("if (prev >= 0) tape_[static_cast<uint32_t>(prev)].flags = ::lazyproto::FLAG_SHADOWED;");
                            w.line("slot_tape_idx_[" + f.slot() + "] = static_cast<int32_t>(idx);");
                            w.line("present_mask_.set(" + f.slot() + "U);");
                        }
                        emitCppUnknownDropElse(w);
                        w.closeBlock();
                    }
                }
                w.line("break;");
                w.closeBlock();
            }
            w.openBlock("default:");
            if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
                w.line("tape_[idx].flags = ::lazyproto::FLAG_DELETED;");
                w.line("has_deleted_ = true;");
            }
            w.line("break;");
            w.closeBlock();
            w.closeBlock();
            w.closeBlock();
        }

        // Oneof methods
        for (OneofModel oo : mm.oneofs()) {
            emitCppOneofDefs(w, mm, scope, oo);
        }

        // Field methods
        for (FieldModel f : mm.fields()) {
            emitCppFieldDefs(w, mm, scope, f);
        }

        // Dirty helpers & child mutation
        if (numFields > 0) {
            w.blankLine();
            w.openBlock("inline void " + scope + "::mark_scalar_modified(uint32_t slot, uint8_t expected_wt, uint32_t new_val_len) noexcept");
            w.line("int32_t idx = slot_tape_idx_[slot];");
            w.openBlock("if (idx >= 0)");
            w.line("::lazyproto::TapeEntry& e = tape_[static_cast<uint32_t>(idx)];");
            w.openBlock("if (e.wire_type() == expected_wt && e.value_length() == new_val_len)");
            w.line("e.flags = ::lazyproto::FLAG_DIRTY_SAME_SIZE;");
            w.line("same_size_dirty_mask_.set(slot);");
            w.line("var_size_dirty_mask_.clear(slot);");
            w.line("appended_mask_.clear(slot);");
            w.dedent();
            w.line("} else {");
            w.indent();
            w.line("e.flags = ::lazyproto::FLAG_DIRTY_VAR_SIZE;");
            w.line("same_size_dirty_mask_.clear(slot);");
            w.line("var_size_dirty_mask_.set(slot);");
            w.line("appended_mask_.clear(slot);");
            w.closeBlock();
            w.line("return;");
            w.closeBlock();
            w.line("appended_mask_.set(slot);");
            w.line("same_size_dirty_mask_.clear(slot);");
            w.line("var_size_dirty_mask_.set(slot);");
            w.closeBlock();

            w.blankLine();
            w.openBlock("inline void " + scope + "::clear_scalar_slot(uint32_t slot) noexcept");
            w.line("present_mask_.clear(slot);");
            w.line("appended_mask_.clear(slot);");
            w.line("same_size_dirty_mask_.clear(slot);");
            w.line("int32_t idx = slot_tape_idx_[slot];");
            w.openBlock("if (idx >= 0)");
            w.line("tape_[static_cast<uint32_t>(idx)].flags = ::lazyproto::FLAG_DELETED;");
            w.line("has_deleted_ = true;");
            w.line("var_size_dirty_mask_.set(slot);");
            w.dedent();
            w.line("} else {");
            w.indent();
            w.line("var_size_dirty_mask_.clear(slot);");
            w.closeBlock();
            w.closeBlock();
        }

        if (mm.fields().stream().anyMatch(f -> f.cardinality() == Cardinality.REPEATED && f.type().isStringOrBytes())) {
            w.blankLine();
            w.openBlock("inline void " + scope + "::sync_bytes_slot_dirty(uint32_t slot, const ::lazyproto::detail::RepeatedBytesField& s) noexcept");
            w.openBlock("if (s.has_var_size_or_appended())");
            w.line("same_size_dirty_mask_.clear(slot);");
            w.line("var_size_dirty_mask_.set(slot);");
            w.dedent();
            w.line("} else if (s.is_same_size_only()) {");
            w.indent();
            w.line("same_size_dirty_mask_.set(slot);");
            w.line("var_size_dirty_mask_.clear(slot);");
            w.dedent();
            w.line("} else {");
            w.indent();
            w.line("same_size_dirty_mask_.clear(slot);");
            w.line("var_size_dirty_mask_.clear(slot);");
            w.closeBlock();
            w.closeBlock();
        }

        w.blankLine();
        w.openBlock("inline void " + scope + "::on_child_mutated_trampoline(void* self, uint32_t slot, int32_t child_idx) noexcept");
        w.line("static_cast<" + scope + "*>(self)->on_child_mutated(slot, child_idx);");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::on_child_mutated(uint32_t slot, int32_t child_idx) noexcept");
        boolean hasChildFields = mm.fields().stream()
                .anyMatch(f -> f.type() == FieldType.MESSAGE || f.cardinality() == Cardinality.MAP);
        if (!hasChildFields) {
            w.line("(void)slot; (void)child_idx;");
        } else {
            w.line("(void)child_idx;");
            w.openBlock("switch (slot)");
            for (FieldModel f : mm.fields()) {
                String fn = f.protoName();
                if (f.cardinality() == Cardinality.SINGULAR && f.type() == FieldType.MESSAGE) {
                    w.openBlock("case " + f.slot() + "U:");
                    if (f.isInOneof()) {
                        OneofModel oo = mm.oneofs().get(f.oneofIndex());
                        w.line("clear_other_oneof_" + oo.protoName() + "(" + f.fieldNumber() + "U);");
                        w.line(oo.protoName() + "_case_ = " + f.fieldNumber() + "U;");
                    }
                    w.line("present_mask_.set(" + f.slot() + "U);");
                    w.openBlock("if (!" + fn + "_cleared_ && !" + fn + "_seg_tape_idx_.empty())");
                    w.openBlock("if (" + fn + "_seg_tape_idx_.size() == 1U && " + fn + "_msg_->is_same_size_dirty_only())");
                    w.line("tape_[" + fn + "_seg_tape_idx_[0]].flags = ::lazyproto::FLAG_DIRTY_SAME_SIZE;");
                    w.line("same_size_dirty_mask_.set(" + f.slot() + "U);");
                    w.line("var_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.dedent();
                    w.line("} else {");
                    w.indent();
                    w.openBlock("for (size_t i = 0; i + 1 < " + fn + "_seg_tape_idx_.size(); ++i)");
                    w.line("tape_[" + fn + "_seg_tape_idx_[i]].flags = ::lazyproto::FLAG_SHADOWED;");
                    w.closeBlock();
                    w.line("tape_[" + fn + "_seg_tape_idx_.back()].flags = ::lazyproto::FLAG_DIRTY_VAR_SIZE;");
                    w.line("same_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.line("var_size_dirty_mask_.set(" + f.slot() + "U);");
                    w.closeBlock();
                    w.line("appended_mask_.clear(" + f.slot() + "U);");
                    w.dedent();
                    w.line("} else {");
                    w.indent();
                    w.line("same_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.line("var_size_dirty_mask_.set(" + f.slot() + "U);");
                    w.line("appended_mask_.set(" + f.slot() + "U);");
                    w.closeBlock();
                    w.line("notify_parent();");
                    w.line("break;");
                    w.closeBlock();
                } else if ((f.cardinality() == Cardinality.REPEATED && f.type() == FieldType.MESSAGE)
                        || f.cardinality() == Cardinality.MAP) {
                    w.openBlock("case " + f.slot() + "U:");
                    w.line(fn + "_slot_.on_child_mutated(child_idx, tape_);");
                    w.openBlock("if (" + fn + "_slot_.has_var_size_or_deleted_or_appended())");
                    w.line("same_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.line("var_size_dirty_mask_.set(" + f.slot() + "U);");
                    w.dedent();
                    w.line("} else if (" + fn + "_slot_.is_same_size_only()) {");
                    w.indent();
                    w.line("same_size_dirty_mask_.set(" + f.slot() + "U);");
                    w.line("var_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.dedent();
                    w.line("} else {");
                    w.indent();
                    w.line("same_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.line("var_size_dirty_mask_.clear(" + f.slot() + "U);");
                    w.closeBlock();
                    w.line("notify_parent();");
                    w.line("break;");
                    w.closeBlock();
                }
            }
            w.closeBlock();
        }
        w.closeBlock();

        // Serialization methods
        emitCppSerializationDefs(w, mm, scope);

        // Optional eager leaf decoder
        if (mm.isEagerLeafCandidate()) {
            emitCppEagerLeafDef(w, mm, scope);
        }
        w.blankLine();
    }

    private void emitCppUnknownDropElse(CodeWriter w) {
        if (config.unknownFieldsMode() == UnknownFieldsMode.DROP) {
            w.dedent();
            w.line("} else {");
            w.indent();
            w.line("tape_[idx].flags = ::lazyproto::FLAG_DELETED;");
            w.line("has_deleted_ = true;");
        }
    }

    private void emitCppOneofDefs(CodeWriter w, MessageModel mm, String scope, OneofModel oo) {
        String enumType = scope + "::" + oo.pascalName() + "Case";
        String caseVar = oo.protoName() + "_case_";

        w.blankLine();
        w.openBlock("inline " + enumType + " " + scope + "::" + oo.protoName() + "_case()");
        w.line("ensure_scanned();");
        w.line("return static_cast<" + enumType + ">(" + caseVar + ");");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline " + scope + "& " + scope + "::clear_" + oo.protoName() + "()");
        w.line("ensure_scanned();");
        w.line("clear_other_oneof_" + oo.protoName() + "(0U);");
        w.line(caseVar + " = 0U;");
        w.line("notify_parent();");
        w.line("return *this;");
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::clear_other_oneof_" + oo.protoName() + "(uint32_t keep_fn) noexcept");
        w.line("uint32_t cur = " + caseVar + ";");
        w.line("if (cur == 0U || cur == keep_fn) return;");
        w.openBlock("switch (cur)");
        for (int slot : oo.memberSlots()) {
            FieldModel f = mm.fields().get(slot);
            w.line("case " + f.fieldNumber() + "U: clear_" + f.protoName() + "_internal(); break;");
        }
        w.closeBlock();
        w.closeBlock();

        w.blankLine();
        w.openBlock("inline void " + scope + "::shadow_other_oneof_on_scan_" + oo.protoName() + "(uint32_t keep_fn) noexcept");
        w.line("uint32_t cur = " + caseVar + ";");
        w.line("if (cur == 0U || cur == keep_fn) return;");
        w.line("has_shadowed_ = true;");
        w.openBlock("switch (cur)");
        for (int slot : oo.memberSlots()) {
            FieldModel f = mm.fields().get(slot);
            w.openBlock("case " + f.fieldNumber() + "U:");
            if (f.type() == FieldType.MESSAGE) {
                String fn = f.protoName();
                w.line("for (uint32_t s_idx : " + fn + "_seg_tape_idx_) tape_[s_idx].flags = ::lazyproto::FLAG_SHADOWED;");
                w.line(fn + "_seg_tape_idx_.clear();");
                w.line("slot_tape_idx_[" + f.slot() + "] = -1;");
            } else {
                w.line("int32_t prev = slot_tape_idx_[" + f.slot() + "];");
                w.line("if (prev >= 0) tape_[static_cast<uint32_t>(prev)].flags = ::lazyproto::FLAG_SHADOWED;");
                w.line("slot_tape_idx_[" + f.slot() + "] = -1;");
            }
            w.line("present_mask_.clear(" + f.slot() + "U);");
            w.line("break;");
            w.closeBlock();
        }
        w.closeBlock();
        w.closeBlock();
    }

    private void emitCppFieldDefs(CodeWriter w, MessageModel mm, String scope, FieldModel f) {
        String fn = f.protoName();
        String getter = escapeCppIdent(fn);
        int slot = f.slot();

        switch (f.cardinality()) {
            case SINGULAR -> {
                w.blankLine();
                w.openBlock("inline bool " + scope + "::has_" + fn + "()");
                w.line("ensure_scanned();");
                w.line("return present_mask_.test(" + slot + "U);");
                w.closeBlock();

                switch (f.type()) {
                    case INT32, UINT32, SINT32, FIXED32, SFIXED32, INT64, UINT64, SINT64, FIXED64, SFIXED64, FLOAT, DOUBLE, BOOL -> {
                        String t = cppPrimitiveType(f.type());
                        String def = cppDefaultLiteral(f.type());
                        String readExpr = cppReadExpr(f.type(), "buf_", "tape_[static_cast<uint32_t>(idx)].value_offset()");
                        String sizeExpr = cppSizeExpr(f.type(), "v");
                        String wtConst = cppWireTypeConst(f.type().wireType());

                        w.blankLine();
                        w.openBlock("inline " + t + " " + scope + "::" + getter + "()");
                        w.openBlock("if (!decoded_mask_.test(" + slot + "U))");
                        w.line("ensure_scanned();");
                        w.line("int32_t idx = slot_tape_idx_[" + slot + "];");
                        w.line(fn + "_val_ = idx >= 0 ? " + readExpr + " : " + def + ";");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.closeBlock();
                        w.line("return " + fn + "_val_;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + "(" + t + " v)");
                        w.line("ensure_scanned();");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("clear_other_oneof_" + oo.protoName() + "(" + f.fieldNumber() + "U);");
                            w.line(oo.protoName() + "_case_ = " + f.fieldNumber() + "U;");
                        }
                        if (!f.hasExplicitPresence()) {
                            w.openBlock("if (" + cppIsDefaultCheck(f.type(), "v") + ")");
                            w.line("clear_" + fn + "_internal();");
                            w.line("notify_parent();");
                            w.line("return *this;");
                            w.closeBlock();
                        }
                        w.line(fn + "_val_ = v;");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.line("present_mask_.set(" + slot + "U);");
                        w.line("mark_scalar_modified(" + slot + "U, " + wtConst + ", " + sizeExpr + ");");
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                        w.line("ensure_scanned();");
                        w.line("clear_" + fn + "_internal();");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("if (" + oo.protoName() + "_case_ == " + f.fieldNumber() + "U) " + oo.protoName() + "_case_ = 0U;");
                        }
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline void " + scope + "::clear_" + fn + "_internal() noexcept");
                        w.line(fn + "_val_ = " + def + ";");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.line("clear_scalar_slot(" + slot + "U);");
                        w.closeBlock();
                    }
                    case ENUM -> {
                        String et = resolveCppEnumType(f.typeFullName());
                        w.blankLine();
                        w.openBlock("inline int32_t " + scope + "::" + fn + "_value()");
                        w.openBlock("if (!decoded_mask_.test(" + slot + "U))");
                        w.line("ensure_scanned();");
                        w.line("int32_t idx = slot_tape_idx_[" + slot + "];");
                        w.line(fn + "_val_ = idx >= 0 ? static_cast<int32_t>(::lazyproto::read_varint32_at(buf_, tape_[static_cast<uint32_t>(idx)].value_offset())) : 0;");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.closeBlock();
                        w.line("return " + fn + "_val_;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + et + " " + scope + "::" + getter + "()");
                        w.line("return static_cast<" + et + ">(" + fn + "_value());");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + "_value(int32_t v)");
                        w.line("ensure_scanned();");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("clear_other_oneof_" + oo.protoName() + "(" + f.fieldNumber() + "U);");
                            w.line(oo.protoName() + "_case_ = " + f.fieldNumber() + "U;");
                        }
                        if (!f.hasExplicitPresence()) {
                            w.openBlock("if (v == 0)");
                            w.line("clear_" + fn + "_internal();");
                            w.line("notify_parent();");
                            w.line("return *this;");
                            w.closeBlock();
                        }
                        w.line(fn + "_val_ = v;");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.line("present_mask_.set(" + slot + "U);");
                        w.line("mark_scalar_modified(" + slot + "U, ::lazyproto::WIRETYPE_VARINT, ::lazyproto::varint_int32_size(v));");
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + "(" + et + " v)");
                        w.line("return set_" + fn + "_value(static_cast<int32_t>(v));");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                        w.line("ensure_scanned();");
                        w.line("clear_" + fn + "_internal();");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("if (" + oo.protoName() + "_case_ == " + f.fieldNumber() + "U) " + oo.protoName() + "_case_ = 0U;");
                        }
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline void " + scope + "::clear_" + fn + "_internal() noexcept");
                        w.line(fn + "_val_ = 0;");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.line("clear_scalar_slot(" + slot + "U);");
                        w.closeBlock();
                    }
                    case STRING, BYTES -> {
                        w.blankLine();
                        w.openBlock("inline std::string_view " + scope + "::" + getter + "()");
                        w.openBlock("if (!decoded_mask_.test(" + slot + "U))");
                        w.line("ensure_scanned();");
                        w.line("int32_t idx = slot_tape_idx_[" + slot + "];");
                        w.openBlock("if (idx >= 0)");
                        w.line("const ::lazyproto::TapeEntry& e = tape_[static_cast<uint32_t>(idx)];");
                        w.line(fn + "_str_.set_borrowed(std::string_view(reinterpret_cast<const char*>(buf_ + e.value_offset()), e.value_length()));");
                        w.dedent();
                        w.line("} else {");
                        w.indent();
                        w.line(fn + "_str_.reset();");
                        w.closeBlock();
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.closeBlock();
                        w.line("return " + fn + "_str_.get(arena_const());");
                        w.closeBlock();

                        for (boolean borrowed : new boolean[]{false, true}) {
                            String methodSuffix = borrowed ? "_borrowed" : "";
                            w.blankLine();
                            w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + methodSuffix + "(std::string_view v)");
                            w.line("ensure_scanned();");
                            if (f.isInOneof()) {
                                OneofModel oo = mm.oneofs().get(f.oneofIndex());
                                w.line("clear_other_oneof_" + oo.protoName() + "(" + f.fieldNumber() + "U);");
                                w.line(oo.protoName() + "_case_ = " + f.fieldNumber() + "U;");
                            }
                            if (!f.hasExplicitPresence()) {
                                w.openBlock("if (v.empty())");
                                w.line("clear_" + fn + "_internal();");
                                w.line("notify_parent();");
                                w.line("return *this;");
                                w.closeBlock();
                            }
                            if (borrowed) {
                                w.line(fn + "_str_.set_borrowed(v);");
                            } else {
                                w.line(fn + "_str_.set_owned(*arena(), v);");
                            }
                            w.line("decoded_mask_.set(" + slot + "U);");
                            w.line("present_mask_.set(" + slot + "U);");
                            w.line("mark_scalar_modified(" + slot + "U, ::lazyproto::WIRETYPE_LENGTH_DELIMITED, static_cast<uint32_t>(v.size()));");
                            w.line("notify_parent();");
                            w.line("return *this;");
                            w.closeBlock();
                        }

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                        w.line("ensure_scanned();");
                        w.line("clear_" + fn + "_internal();");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("if (" + oo.protoName() + "_case_ == " + f.fieldNumber() + "U) " + oo.protoName() + "_case_ = 0U;");
                        }
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline void " + scope + "::clear_" + fn + "_internal() noexcept");
                        w.line(fn + "_str_.reset();");
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.line("clear_scalar_slot(" + slot + "U);");
                        w.closeBlock();
                    }
                    case MESSAGE -> {
                        String ct = resolveCppType(f.typeFullName());
                        w.blankLine();
                        w.openBlock("inline " + ct + "& " + scope + "::" + getter + "()");
                        w.openBlock("if (!decoded_mask_.test(" + slot + "U))");
                        w.line("ensure_scanned();");
                        w.line("if (!" + fn + "_msg_) " + fn + "_msg_ = std::make_unique<" + ct + ">();");
                        w.line(fn + "_msg_->bind_parent(this, &on_child_mutated_trampoline, " + slot + "U, 0, arena());");
                        w.openBlock("if (!" + fn + "_cleared_ && " + fn + "_seg_tape_idx_.size() > 1U)");
                        w.line(fn + "_msg_->wrap_multi_segments(buf_, tape_.data(), " + fn + "_seg_tape_idx_.data(), static_cast<uint32_t>(" + fn + "_seg_tape_idx_.size()));");
                        w.dedent();
                        w.line("} else if (!" + fn + "_cleared_ && " + fn + "_seg_tape_idx_.size() == 1U) {");
                        w.indent();
                        w.line("const ::lazyproto::TapeEntry& e = tape_[" + fn + "_seg_tape_idx_[0]];");
                        w.line(fn + "_msg_->wrap(buf_, e.value_offset(), e.value_length());");
                        w.dedent();
                        w.line("} else {");
                        w.indent();
                        w.line(fn + "_msg_->init_scratch();");
                        w.closeBlock();
                        w.line("decoded_mask_.set(" + slot + "U);");
                        w.closeBlock();
                        w.line("return *" + fn + "_msg_;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + ct + "& " + scope + "::mutable_" + fn + "()");
                        w.line(ct + "& m = " + getter + "();");
                        w.line("on_child_mutated(" + slot + "U, 0);");
                        w.line("return m;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                        w.line("ensure_scanned();");
                        w.line("clear_" + fn + "_internal();");
                        if (f.isInOneof()) {
                            OneofModel oo = mm.oneofs().get(f.oneofIndex());
                            w.line("if (" + oo.protoName() + "_case_ == " + f.fieldNumber() + "U) " + oo.protoName() + "_case_ = 0U;");
                        }
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline void " + scope + "::clear_" + fn + "_internal() noexcept");
                        w.line("if (" + fn + "_msg_) " + fn + "_msg_->detach_parent();");
                        w.line(fn + "_cleared_ = true;");
                        w.line("decoded_mask_.clear(" + slot + "U);");
                        w.line("present_mask_.clear(" + slot + "U);");
                        w.line("appended_mask_.clear(" + slot + "U);");
                        w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                        w.openBlock("if (!" + fn + "_seg_tape_idx_.empty())");
                        w.line("for (uint32_t s_idx : " + fn + "_seg_tape_idx_) tape_[s_idx].flags = ::lazyproto::FLAG_DELETED;");
                        w.line("has_deleted_ = true;");
                        w.line("var_size_dirty_mask_.set(" + slot + "U);");
                        w.dedent();
                        w.line("} else {");
                        w.indent();
                        w.line("var_size_dirty_mask_.clear(" + slot + "U);");
                        w.closeBlock();
                        w.closeBlock();
                    }
                }
            }
            case REPEATED -> {
                if (f.type() == FieldType.MESSAGE) {
                    String ct = resolveCppType(f.typeFullName());
                    w.blankLine();
                    w.openBlock("inline uint32_t " + scope + "::" + fn + "_count()");
                    w.line("ensure_scanned();");
                    w.line("return " + fn + "_slot_.count();");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + ct + "& " + scope + "::" + getter + "(uint32_t index)");
                    w.line("ensure_scanned();");
                    w.line("return " + fn + "_slot_.get(index, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + ct + "& " + scope + "::add_" + fn + "()");
                    w.line("ensure_scanned();");
                    w.line(ct + "& item = " + fn + "_slot_.add(this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                    w.line("present_mask_.set(" + slot + "U);");
                    w.line("appended_mask_.set(" + slot + "U);");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.line("notify_parent();");
                    w.line("return item;");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                    w.line("ensure_scanned();");
                    w.line("bool had_wire = " + fn + "_slot_.clear(tape_);");
                    w.line("present_mask_.clear(" + slot + "U);");
                    w.line("appended_mask_.clear(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.openBlock("if (had_wire)");
                    w.line("has_deleted_ = true;");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.dedent();
                    w.line("} else {");
                    w.indent();
                    w.line("var_size_dirty_mask_.clear(" + slot + "U);");
                    w.closeBlock();
                    w.line("notify_parent();");
                    w.line("return *this;");
                    w.closeBlock();
                } else if (f.type().isStringOrBytes()) {
                    w.blankLine();
                    w.openBlock("inline uint32_t " + scope + "::" + fn + "_count()");
                    w.line("ensure_scanned();");
                    w.line("return " + fn + "_slot_.count();");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline std::string_view " + scope + "::" + getter + "(uint32_t index)");
                    w.line("ensure_scanned();");
                    w.line("return " + fn + "_slot_.get(buf_, tape_, arena_const(), index);");
                    w.closeBlock();

                    for (boolean borrowed : new boolean[]{false, true}) {
                        String sfx = borrowed ? "_borrowed" : "";
                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + sfx + "(uint32_t index, std::string_view v)");
                        w.line("ensure_scanned();");
                        w.line(fn + "_slot_.set(tape_, arena(), index, v, " + (!borrowed) + ");");
                        w.line("sync_bytes_slot_dirty(" + slot + "U, " + fn + "_slot_);");
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::add_" + fn + sfx + "(std::string_view v)");
                        w.line("ensure_scanned();");
                        w.line(fn + "_slot_.add(arena(), v, " + (!borrowed) + ");");
                        w.line("present_mask_.set(" + slot + "U);");
                        w.line("appended_mask_.set(" + slot + "U);");
                        w.line("var_size_dirty_mask_.set(" + slot + "U);");
                        w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                        w.line("notify_parent();");
                        w.line("return *this;");
                        w.closeBlock();
                    }

                    w.blankLine();
                    w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                    w.line("ensure_scanned();");
                    w.line("bool had_wire = " + fn + "_slot_.clear(tape_);");
                    w.line("present_mask_.clear(" + slot + "U);");
                    w.line("appended_mask_.clear(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.openBlock("if (had_wire)");
                    w.line("has_deleted_ = true;");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.dedent();
                    w.line("} else {");
                    w.indent();
                    w.line("var_size_dirty_mask_.clear(" + slot + "U);");
                    w.closeBlock();
                    w.line("notify_parent();");
                    w.line("return *this;");
                    w.closeBlock();
                } else {
                    String t = cppPrimitiveType(f.type());
                    String valSuffix = (f.type() == FieldType.ENUM) ? "_value" : "";

                    w.blankLine();
                    w.openBlock("inline uint32_t " + scope + "::" + fn + "_count()");
                    w.line("ensure_scanned();");
                    w.line("return " + fn + "_slot_.count(buf_, tape_);");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + t + " " + scope + "::" + (f.type() == FieldType.ENUM ? fn + "_value" : getter) + "(uint32_t index)");
                    w.line("ensure_scanned();");
                    w.line("return " + fn + "_slot_.get(buf_, tape_, index);");
                    w.closeBlock();

                    if (f.type() == FieldType.ENUM) {
                        String et = resolveCppEnumType(f.typeFullName());
                        w.blankLine();
                        w.openBlock("inline " + et + " " + scope + "::" + getter + "(uint32_t index)");
                        w.line("return static_cast<" + et + ">(" + fn + "_value(index));");
                        w.closeBlock();
                    }

                    w.blankLine();
                    w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + valSuffix + "(uint32_t index, " + t + " v)");
                    w.line("ensure_scanned();");
                    w.line("bool need_append = " + fn + "_slot_.set(buf_, tape_, index, v);");
                    w.line("present_mask_.set(" + slot + "U);");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.line("if (need_append) appended_mask_.set(" + slot + "U);");
                    w.line("notify_parent();");
                    w.line("return *this;");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + scope + "& " + scope + "::add_" + fn + valSuffix + "(" + t + " v)");
                    w.line("ensure_scanned();");
                    w.line("bool need_append = " + fn + "_slot_.add(buf_, tape_, v);");
                    w.line("present_mask_.set(" + slot + "U);");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.line("if (need_append) appended_mask_.set(" + slot + "U);");
                    w.line("notify_parent();");
                    w.line("return *this;");
                    w.closeBlock();

                    if (f.type() == FieldType.ENUM) {
                        String et = resolveCppEnumType(f.typeFullName());
                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::set_" + fn + "(uint32_t index, " + et + " v)");
                        w.line("return set_" + fn + "_value(index, static_cast<int32_t>(v));");
                        w.closeBlock();

                        w.blankLine();
                        w.openBlock("inline " + scope + "& " + scope + "::add_" + fn + "(" + et + " v)");
                        w.line("return add_" + fn + "_value(static_cast<int32_t>(v));");
                        w.closeBlock();
                    }

                    w.blankLine();
                    w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                    w.line("ensure_scanned();");
                    w.line("bool had_wire = " + fn + "_slot_.clear(tape_);");
                    w.line("present_mask_.clear(" + slot + "U);");
                    w.line("appended_mask_.clear(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.openBlock("if (had_wire)");
                    w.line("has_deleted_ = true;");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.dedent();
                    w.line("} else {");
                    w.indent();
                    w.line("var_size_dirty_mask_.clear(" + slot + "U);");
                    w.closeBlock();
                    w.line("notify_parent();");
                    w.line("return *this;");
                    w.closeBlock();
                }
            }
            case MAP -> {
                MessageModel entryMsg = schema.messagesByFullName().get(f.mapEntryFullName());
                String et = resolveCppType(f.mapEntryFullName());
                FieldModel kf = entryMsg.fields().get(0);
                FieldModel vf = entryMsg.fields().get(1);
                String kt = cppMapKeyType(kf);

                w.blankLine();
                w.openBlock("inline uint32_t " + scope + "::" + fn + "_raw_entry_count()");
                w.line("ensure_scanned();");
                w.line("return " + fn + "_slot_.count();");
                w.closeBlock();

                w.blankLine();
                w.openBlock("inline " + et + "& " + scope + "::" + fn + "_entry(uint32_t index)");
                w.line("ensure_scanned();");
                w.line("return " + fn + "_slot_.get(index, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                w.closeBlock();

                w.blankLine();
                w.openBlock("inline uint32_t " + scope + "::" + fn + "_count()");
                w.line("ensure_scanned();");
                w.line("uint32_t n = " + fn + "_slot_.count();");
                w.line("if (n <= 1U) return n;");
                w.line("uint32_t distinct = 0;");
                w.openBlock("for (uint32_t i = 0; i < n; ++i)");
                w.line(kt + " ki = " + fn + "_slot_.get(i, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena()).key();");
                w.line("bool dup = false;");
                w.openBlock("for (uint32_t j = i + 1; j < n; ++j)");
                w.openBlock("if (" + fn + "_slot_.get(j, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena()).key() == ki)");
                w.line("dup = true; break;");
                w.closeBlock();
                w.closeBlock();
                w.line("if (!dup) ++distinct;");
                w.closeBlock();
                w.line("return distinct;");
                w.closeBlock();

                w.blankLine();
                w.openBlock("inline bool " + scope + "::contains_" + fn + "(" + kt + " key)");
                w.line("ensure_scanned();");
                w.line("uint32_t n = " + fn + "_slot_.count();");
                w.openBlock("for (uint32_t i = n; i-- > 0;)");
                w.line("if (" + fn + "_slot_.get(i, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena()).key() == key) return true;");
                w.closeBlock();
                w.line("return false;");
                w.closeBlock();

                if (vf.type() == FieldType.MESSAGE) {
                    String vt = resolveCppType(vf.typeFullName());
                    w.blankLine();
                    w.openBlock("inline " + vt + "* " + scope + "::get_" + fn + "(" + kt + " key)");
                    w.line("ensure_scanned();");
                    w.line("uint32_t n = " + fn + "_slot_.count();");
                    w.openBlock("for (uint32_t i = n; i-- > 0;)");
                    w.line(et + "& e = " + fn + "_slot_.get(i, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                    w.line("if (e.key() == key) return &e.value();");
                    w.closeBlock();
                    w.line("return nullptr;");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + vt + "& " + scope + "::put_" + fn + "(" + kt + " key)");
                    w.line("ensure_scanned();");
                    w.line("remove_" + fn + "_internal(key);");
                    w.line(et + "& e = " + fn + "_slot_.add(this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                    w.line("e.set_key(key);");
                    w.line("present_mask_.set(" + slot + "U);");
                    w.line("appended_mask_.set(" + slot + "U);");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.line("notify_parent();");
                    w.line("return e.mutable_value();");
                    w.closeBlock();
                } else {
                    String vt = cppMapValueType(vf);
                    String defVal = cppMapValueDefault(vf);
                    w.blankLine();
                    w.openBlock("inline " + vt + " " + scope + "::get_" + fn + "_or_default(" + kt + " key, " + vt + " def)");
                    w.line("ensure_scanned();");
                    w.line("uint32_t n = " + fn + "_slot_.count();");
                    w.openBlock("for (uint32_t i = n; i-- > 0;)");
                    w.line(et + "& e = " + fn + "_slot_.get(i, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                    w.line("if (e.key() == key) return e.value();");
                    w.closeBlock();
                    w.line("return def;");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + vt + " " + scope + "::get_" + fn + "(" + kt + " key)");
                    w.line("return get_" + fn + "_or_default(key, " + defVal + ");");
                    w.closeBlock();

                    w.blankLine();
                    w.openBlock("inline " + scope + "& " + scope + "::put_" + fn + "(" + kt + " key, " + vt + " value)");
                    w.line("ensure_scanned();");
                    w.line("remove_" + fn + "_internal(key);");
                    w.line(et + "& e = " + fn + "_slot_.add(this, &on_child_mutated_trampoline, " + slot + "U, arena());");
                    w.line("e.set_key(key);");
                    w.line("e.set_value(value);");
                    w.line("present_mask_.set(" + slot + "U);");
                    w.line("appended_mask_.set(" + slot + "U);");
                    w.line("var_size_dirty_mask_.set(" + slot + "U);");
                    w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                    w.line("notify_parent();");
                    w.line("return *this;");
                    w.closeBlock();
                }

                w.blankLine();
                w.openBlock("inline " + scope + "& " + scope + "::remove_" + fn + "(" + kt + " key)");
                w.line("ensure_scanned();");
                w.line("if (remove_" + fn + "_internal(key)) notify_parent();");
                w.line("return *this;");
                w.closeBlock();

                w.blankLine();
                w.openBlock("inline bool " + scope + "::remove_" + fn + "_internal(" + kt + " key)");
                w.line("bool removed = false;");
                w.openBlock("for (uint32_t i = " + fn + "_slot_.appended_count(); i-- > 0;)");
                w.openBlock("if (" + fn + "_slot_.get_appended(i).key() == key)");
                w.line(fn + "_slot_.remove_appended_at(i);");
                w.line("removed = true;");
                w.closeBlock();
                w.closeBlock();
                w.line("uint32_t raw_n = " + fn + "_slot_.raw_wire_count();");
                w.openBlock("for (uint32_t i = 0; i < raw_n; ++i)");
                w.line("if (" + fn + "_slot_.is_wire_deleted(i)) continue;");
                w.openBlock("if (" + fn + "_slot_.get_by_wire_ordinal(i, buf_, tape_, this, &on_child_mutated_trampoline, " + slot + "U, arena()).key() == key)");
                w.line(fn + "_slot_.delete_wire_ordinal(i, tape_);");
                w.line("has_deleted_ = true;");
                w.line("var_size_dirty_mask_.set(" + slot + "U);");
                w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                w.line("removed = true;");
                w.closeBlock();
                w.closeBlock();
                w.line("if (" + fn + "_slot_.count() == 0U) present_mask_.clear(" + slot + "U);");
                w.line("if (!" + fn + "_slot_.has_appended()) appended_mask_.clear(" + slot + "U);");
                w.line("return removed;");
                w.closeBlock();

                w.blankLine();
                w.openBlock("inline " + scope + "& " + scope + "::clear_" + fn + "()");
                w.line("ensure_scanned();");
                w.line("bool had_wire = " + fn + "_slot_.clear(tape_);");
                w.line("present_mask_.clear(" + slot + "U);");
                w.line("appended_mask_.clear(" + slot + "U);");
                w.line("same_size_dirty_mask_.clear(" + slot + "U);");
                w.openBlock("if (had_wire)");
                w.line("has_deleted_ = true;");
                w.line("var_size_dirty_mask_.set(" + slot + "U);");
                w.dedent();
                w.line("} else {");
                w.indent();
                w.line("var_size_dirty_mask_.clear(" + slot + "U);");
                w.closeBlock();
                w.line("notify_parent();");
                w.line("return *this;");
                w.closeBlock();
            }
        }
    }

    private void emitCppSerializationDefs(CodeWriter w, MessageModel mm, String scope) {
        boolean isDrop = config.unknownFieldsMode() == UnknownFieldsMode.DROP;
        // max_serialized_size
        w.blankLine();
        if (isDrop) {
            w.openBlock("inline size_t " + scope + "::max_serialized_size()");
            w.line("strip_unknowns_deep();");
        } else {
            w.openBlock("inline size_t " + scope + "::max_serialized_size() const noexcept");
        }
        w.line("if (is_clean() || is_same_size_dirty_only()) return raw_len_;");
        w.line("size_t sz = raw_len_;");
        for (FieldModel f : mm.fields()) {
            String fn = f.protoName();
            int slot = f.slot();
            int ts = f.tagSize();
            String dirtyCond = "(var_size_dirty_mask_.test(" + slot + "U) || appended_mask_.test(" + slot + "U))";
            switch (f.cardinality()) {
                case SINGULAR -> {
                    w.openBlock("if (" + dirtyCond + " && present_mask_.test(" + slot + "U))");
                    if (f.type().isStringOrBytes()) {
                        w.line("uint32_t len = " + fn + "_str_.size();");
                        w.line("sz += " + ts + "U + ::lazyproto::varint32_size(len) + len;");
                    } else if (f.type() == FieldType.MESSAGE) {
                        w.openBlock("if (" + fn + "_msg_)");
                        w.line("size_t msz = " + fn + "_msg_->max_serialized_size();");
                        w.line("sz += " + ts + "U + ::lazyproto::varint32_size(static_cast<uint32_t>(msz)) + msz;");
                        w.closeBlock();
                    } else {
                        w.line("sz += " + ts + "U + " + cppSizeExpr(f.type(), fn + "_val_") + ";");
                    }
                    w.closeBlock();
                }
                case REPEATED -> {
                    w.openBlock("if (" + dirtyCond + ")");
                    if (f.type() == FieldType.MESSAGE) {
                        w.line("sz += " + fn + "_slot_." + (isDrop ? "max_extra_serialized_size_mut(" : "max_extra_serialized_size(") + ts + "U);");
                    } else if (f.type().isStringOrBytes()) {
                        w.line("sz += " + fn + "_slot_.max_extra_serialized_size(" + ts + "U);");
                    } else {
                        w.line("sz += " + fn + "_slot_.compute_serialized_size(" + ts + "U, " + f.isPacked() + ");");
                    }
                    w.closeBlock();
                }
                case MAP -> {
                    w.openBlock("if (" + dirtyCond + ")");
                    w.line("sz += " + fn + "_slot_." + (isDrop ? "max_extra_serialized_size_mut(" : "max_extra_serialized_size(") + ts + "U);");
                    w.closeBlock();
                }
            }
        }
        w.line("return sz;");
        w.closeBlock();

        // write_to_buffer
        w.blankLine();
        w.openBlock("inline size_t " + scope + "::write_to_buffer(uint8_t* out_buf, size_t cap)" + (isDrop ? "" : " const"));
        w.line("size_t needed = max_serialized_size();");
        w.line("if (needed > cap) throw std::runtime_error(\"Output buffer too small\");");
        w.openBlock("if (is_clean())");
        w.line("if (raw_len_ > 0U) std::memcpy(out_buf, buf_ + raw_off_, raw_len_);");
        w.line("return raw_len_;");
        w.closeBlock();
        w.openBlock("if (is_same_size_dirty_only())");
        w.line("if (raw_len_ > 0U) std::memcpy(out_buf, buf_ + raw_off_, raw_len_);");
        w.line("apply_in_place_patches(out_buf, raw_off_);");
        w.line("return raw_len_;");
        w.closeBlock();
        w.line("::lazyproto::WireWriter w(out_buf);");
        w.line("write_spliced_to(w);");
        w.line("return w.size();");
        w.closeBlock();

        // to_string
        w.blankLine();
        w.openBlock("inline std::string " + scope + "::to_string()" + (isDrop ? "" : " const"));
        w.line("size_t cap = max_serialized_size();");
        w.line("std::string out(cap, '\\0');");
        w.line("if (cap == 0U) return out;");
        w.line("size_t written = write_to_buffer(reinterpret_cast<uint8_t*>(out.data()), cap);");
        w.line("out.resize(written);");
        w.line("return out;");
        w.closeBlock();

        // apply_in_place_patches
        w.blankLine();
        w.openBlock("inline void " + scope + "::apply_in_place_patches(uint8_t* target, uint32_t base_offset) const noexcept");
        if (mm.fields().isEmpty()) {
            w.line("(void)target; (void)base_offset;");
        } else {
            w.openBlock("same_size_dirty_mask_.for_each_set([this, target, base_offset](uint32_t slot)");
            w.openBlock("switch (slot)");
            for (FieldModel f : mm.fields()) {
                String fn = f.protoName();
                int slot = f.slot();
                if (f.cardinality() == Cardinality.SINGULAR) {
                    if (f.type() == FieldType.MESSAGE) {
                        w.line("case " + slot + "U: if (" + fn + "_msg_) " + fn + "_msg_->apply_in_place_patches(target, base_offset); break;");
                    } else {
                        w.openBlock("case " + slot + "U:");
                        w.line("int32_t idx = slot_tape_idx_[" + slot + "];");
                        w.openBlock("if (idx >= 0 && tape_[static_cast<uint32_t>(idx)].flags == ::lazyproto::FLAG_DIRTY_SAME_SIZE)");
                        w.line("uint8_t* p = target + (tape_[static_cast<uint32_t>(idx)].value_offset() - base_offset);");
                        w.line(cppPatchStmt(f, fn));
                        w.closeBlock();
                        w.line("break;");
                        w.closeBlock();
                    }
                } else if ((f.cardinality() == Cardinality.REPEATED && f.type() == FieldType.MESSAGE)
                        || f.cardinality() == Cardinality.MAP) {
                    w.line("case " + slot + "U: " + fn + "_slot_.apply_in_place_patches(target, base_offset); break;");
                } else if (f.cardinality() == Cardinality.REPEATED && f.type().isStringOrBytes()) {
                    w.line("case " + slot + "U: " + fn + "_slot_.apply_in_place_patches(tape_, arena_const(), target, base_offset); break;");
                }
            }
            w.closeBlock();
            w.closeBlock(");");
        }
        w.closeBlock();

        // write_spliced_to
        w.blankLine();
        w.openBlock("inline void " + scope + "::write_spliced_to(::lazyproto::WireWriter& w) const noexcept");
        w.openBlock("if (is_clean())");
        w.line("if (raw_len_ > 0U) w.write_raw(buf_ + raw_off_, raw_len_);");
        w.line("return;");
        w.closeBlock();
        w.openBlock("if (is_same_size_dirty_only())");
        w.line("uint8_t* start = w.ptr;");
        w.line("if (raw_len_ > 0U) w.write_raw(buf_ + raw_off_, raw_len_);");
        w.line("apply_in_place_patches(start, raw_off_);");
        w.line("return;");
        w.closeBlock();
        w.line("::lazyproto::write_spliced_tape(buf_, tape_, w,");
        w.indent();
        w.line("[this](uint32_t tape_idx, const ::lazyproto::TapeEntry& e, ::lazyproto::WireWriter& dw) { write_dirty_entry(tape_idx, e, dw); },");
        w.line("[this](::lazyproto::WireWriter& aw) { if (!appended_mask_.is_zero()) write_appended(aw); });");
        w.dedent();
        w.closeBlock();

        // write_dirty_entry
        w.blankLine();
        w.openBlock("inline void " + scope + "::write_dirty_entry(uint32_t tape_idx, const ::lazyproto::TapeEntry& e, ::lazyproto::WireWriter& w) const noexcept");
        if (mm.fields().isEmpty()) {
            w.line("(void)tape_idx; (void)e; (void)w;");
        } else {
            w.line("(void)tape_idx;");
            w.openBlock("switch (e.field_number())");
            for (FieldModel f : mm.fields()) {
                String fn = f.protoName();
                w.openBlock("case " + f.fieldNumber() + "U:");
                switch (f.cardinality()) {
                    case SINGULAR -> emitCppWriteSingular(w, f, fn);
                    case REPEATED -> {
                        if (f.type() == FieldType.MESSAGE) {
                            w.line(fn + "_slot_.write_dirty_entry(tape_idx, e.reserved, " + f.fieldNumber() + "U, w);");
                        } else if (f.type().isStringOrBytes()) {
                            w.line(fn + "_slot_.write_dirty_entry(tape_idx, e.reserved, " + f.fieldNumber() + "U, arena_const(), w);");
                        } else {
                            w.line(fn + "_slot_.write_to(w, " + f.fieldNumber() + "U, " + f.isPacked() + ");");
                        }
                    }
                    case MAP -> w.line(fn + "_slot_.write_dirty_entry(tape_idx, e.reserved, " + f.fieldNumber() + "U, w);");
                }
                w.line("break;");
                w.closeBlock();
            }
            w.closeBlock();
        }
        w.closeBlock();

        // write_appended
        w.blankLine();
        w.openBlock("inline void " + scope + "::write_appended(::lazyproto::WireWriter& w) const noexcept");
        if (mm.fields().isEmpty()) {
            w.line("(void)w;");
        } else {
            for (FieldModel f : mm.fields()) {
                String fn = f.protoName();
                w.openBlock("if (appended_mask_.test(" + f.slot() + "U))");
                switch (f.cardinality()) {
                    case SINGULAR -> emitCppWriteSingular(w, f, fn);
                    case REPEATED -> {
                        if (f.type() == FieldType.MESSAGE) {
                            w.line(fn + "_slot_.write_appended(" + f.fieldNumber() + "U, w);");
                        } else if (f.type().isStringOrBytes()) {
                            w.line(fn + "_slot_.write_appended(" + f.fieldNumber() + "U, arena_const(), w);");
                        } else {
                            w.line(fn + "_slot_.write_to(w, " + f.fieldNumber() + "U, " + f.isPacked() + ");");
                        }
                    }
                    case MAP -> w.line(fn + "_slot_.write_appended(" + f.fieldNumber() + "U, w);");
                }
                w.closeBlock();
            }
        }
        w.closeBlock();
    }

    private void emitCppWriteSingular(CodeWriter w, FieldModel f, String fn) {
        if (f.type().isStringOrBytes()) {
            w.line("w.write_len_delimited(" + f.fieldNumber() + "U, " + fn + "_str_.get(arena_const()));");
        } else if (f.type() == FieldType.MESSAGE) {
            w.line("::lazyproto::write_submessage_single_pass(" + f.fieldNumber() + "U, w, [this](::lazyproto::WireWriter& cw) { if (" + fn + "_msg_) " + fn + "_msg_->write_spliced_to(cw); });");
        } else {
            if (f.oneByteTag() > 0) {
                w.line("w.write_byte(" + f.oneByteTag() + "U);");
            } else {
                w.line("w.write_tag(" + f.fieldNumber() + "U, " + cppWireTypeConst(f.type().wireType()) + ");");
            }
            w.line(cppWriteValueStmt(f.type(), fn + "_val_"));
        }
    }

    private void emitCppEagerLeafDef(CodeWriter w, MessageModel mm, String scope) {
        w.blankLine();
        w.openBlock("inline " + scope + "& " + scope + "::decode_all_eager(const uint8_t* buf, uint32_t off, uint32_t len)");
        w.line("wrap(buf, off, len);");
        w.line("scanned_ = true;");
        w.line("eager_decoded_ = true;");
        for (FieldModel f : mm.fields()) {
            String fn = f.protoName();
            if (f.type().isStringOrBytes()) {
                w.line(fn + "_str_.reset();");
            } else {
                w.line(fn + "_val_ = " + cppDefaultLiteral(f.type()) + ";");
            }
        }
        w.line("uint32_t cursor = off;");
        w.line("const uint32_t limit = off + len;");
        w.openBlock("while (cursor < limit)");
        w.line("uint32_t tag = buf[cursor++];");
        w.openBlock("if (tag & 0x80U) [[unlikely]]");
        w.line("--cursor;");
        w.line("if (!::lazyproto::read_varint32_checked(buf, cursor, limit, tag)) throw std::runtime_error(\"Truncated tag\");");
        w.closeBlock();
        w.line("if ((tag >> 3) == 0U) throw std::runtime_error(\"Invalid field_number 0\");");
        w.openBlock("switch (tag)");
        for (FieldModel f : mm.fields()) {
            String fn = f.protoName();
            w.openBlock("case " + f.tagInt() + "U:");
            switch (f.type().wireType()) {
                case 0 -> {
                    w.line("uint32_t vpos = cursor;");
                    w.line("if (!::lazyproto::skip_varint_swar_checked(buf, cursor, limit, cursor)) throw std::runtime_error(\"Truncated varint\");");
                    w.line(fn + "_val_ = " + cppReadExpr(f.type(), "buf", "vpos") + ";");
                }
                case 1 -> {
                    w.line("if (8U > limit - cursor) throw std::runtime_error(\"Truncated fixed64\");");
                    w.line(fn + "_val_ = " + cppReadExpr(f.type(), "buf", "cursor") + ";");
                    w.line("cursor += 8U;");
                }
                case 5 -> {
                    w.line("if (4U > limit - cursor) throw std::runtime_error(\"Truncated fixed32\");");
                    w.line(fn + "_val_ = " + cppReadExpr(f.type(), "buf", "cursor") + ";");
                    w.line("cursor += 4U;");
                }
                case 2 -> {
                    w.line("uint32_t l = 0;");
                    w.line("if (cursor < limit && !(buf[cursor] & 0x80U)) [[likely]] { l = buf[cursor++]; } else if (!::lazyproto::read_varint32_checked(buf, cursor, limit, l)) { throw std::runtime_error(\"Truncated len\"); }");
                    w.line("if (l > limit - cursor) throw std::runtime_error(\"Truncated payload\");");
                    w.line(fn + "_str_.set_borrowed(std::string_view(reinterpret_cast<const char*>(buf + cursor), l));");
                    w.line("cursor += l;");
                }
            }
            w.line("present_mask_.set(" + f.slot() + "U);");
            w.line("break;");
            w.closeBlock();
        }
        w.openBlock("default:");
        w.line("uint8_t wt = static_cast<uint8_t>(tag & 7U);");
        w.line("if (wt == ::lazyproto::WIRETYPE_VARINT) { if (!::lazyproto::skip_varint_swar_checked(buf, cursor, limit, cursor)) throw std::runtime_error(\"Truncated varint\"); }");
        w.line("else if (wt == ::lazyproto::WIRETYPE_FIXED64) { if (8U > limit - cursor) throw std::runtime_error(\"Truncated fixed64\"); cursor += 8U; }");
        w.line("else if (wt == ::lazyproto::WIRETYPE_LENGTH_DELIMITED) { uint32_t l = 0; if (!::lazyproto::read_varint32_checked(buf, cursor, limit, l) || l > limit - cursor) throw std::runtime_error(\"Truncated len\"); cursor += l; }");
        w.line("else if (wt == ::lazyproto::WIRETYPE_FIXED32) { if (4U > limit - cursor) throw std::runtime_error(\"Truncated fixed32\"); cursor += 4U; }");
        w.line("else { throw std::runtime_error(\"Unsupported wire_type\"); }");
        w.line("break;");
        w.closeBlock();
        w.closeBlock();
        w.closeBlock();
        w.line("decoded_mask_.set_all_low(" + mm.fields().size() + "U);");
        w.line("return *this;");
        w.closeBlock();
    }

    // =========================================================================
    // C++ Type & Wire Helpers
    // =========================================================================

    private String resolveCppType(String fullProtoName) {
        String flat = flatMsgQualified.get(fullProtoName);
        if (flat != null) return flat;
        MessageModel target = schema.messagesByFullName().get(fullProtoName);
        if (target == null) throw new IllegalArgumentException("Unresolved C++ message type: " + fullProtoName);
        return target.cppQualifiedName();
    }

    private String resolveCppEnumType(String fullProtoName) {
        String flat = flatEnumQualified.get(fullProtoName);
        if (flat != null) return flat;
        EnumModel target = schema.enumsByFullName().get(fullProtoName);
        if (target == null) throw new IllegalArgumentException("Unresolved C++ enum type: " + fullProtoName);
        return target.cppQualifiedName();
    }

    private static String escapeCppIdent(String name) {
        return CPP_KEYWORDS.contains(name) ? name + "_" : name;
    }

    private static String cppPrimitiveType(FieldType t) {
        return switch (t) {
            case INT32, SINT32, SFIXED32, ENUM -> "int32_t";
            case UINT32, FIXED32 -> "uint32_t";
            case INT64, SINT64, SFIXED64 -> "int64_t";
            case UINT64, FIXED64 -> "uint64_t";
            case FLOAT -> "float";
            case DOUBLE -> "double";
            case BOOL -> "bool";
            default -> throw new IllegalArgumentException("Not a C++ primitive type: " + t);
        };
    }

    private static String cppDefaultLiteral(FieldType t) {
        return switch (t) {
            case INT32, SINT32, SFIXED32, ENUM -> "0";
            case UINT32, FIXED32 -> "0U";
            case INT64, SINT64, SFIXED64 -> "0LL";
            case UINT64, FIXED64 -> "0ULL";
            case FLOAT -> "0.0f";
            case DOUBLE -> "0.0";
            case BOOL -> "false";
            default -> "{}";
        };
    }

    private static String cppIsDefaultCheck(FieldType t, String var) {
        return switch (t) {
            case FLOAT -> "([](float x){ uint32_t u; std::memcpy(&u, &x, 4); return u == 0U; }(" + var + "))";
            case DOUBLE -> "([](double x){ uint64_t u; std::memcpy(&u, &x, 8); return u == 0ULL; }(" + var + "))";
            case BOOL -> "!" + var;
            default -> var + " == " + cppDefaultLiteral(t);
        };
    }

    private static String cppWireTypeConst(int wt) {
        return switch (wt) {
            case 0 -> "::lazyproto::WIRETYPE_VARINT";
            case 1 -> "::lazyproto::WIRETYPE_FIXED64";
            case 2 -> "::lazyproto::WIRETYPE_LENGTH_DELIMITED";
            case 5 -> "::lazyproto::WIRETYPE_FIXED32";
            default -> throw new IllegalArgumentException("Unsupported wireType: " + wt);
        };
    }

    private static String cppScalarKind(FieldType t) {
        return switch (t) {
            case INT32, ENUM -> "::lazyproto::detail::ScalarKind::INT32";
            case UINT32 -> "::lazyproto::detail::ScalarKind::UINT32";
            case SINT32 -> "::lazyproto::detail::ScalarKind::SINT32";
            case FIXED32 -> "::lazyproto::detail::ScalarKind::FIXED32";
            case SFIXED32 -> "::lazyproto::detail::ScalarKind::SFIXED32";
            case INT64 -> "::lazyproto::detail::ScalarKind::INT64";
            case UINT64 -> "::lazyproto::detail::ScalarKind::UINT64";
            case SINT64 -> "::lazyproto::detail::ScalarKind::SINT64";
            case FIXED64 -> "::lazyproto::detail::ScalarKind::FIXED64";
            case SFIXED64 -> "::lazyproto::detail::ScalarKind::SFIXED64";
            case FLOAT -> "::lazyproto::detail::ScalarKind::FLOAT";
            case DOUBLE -> "::lazyproto::detail::ScalarKind::DOUBLE";
            case BOOL -> "::lazyproto::detail::ScalarKind::BOOL";
            default -> throw new IllegalArgumentException("Not a packable scalar: " + t);
        };
    }

    private static String cppReadExpr(FieldType t, String buf, String pos) {
        return switch (t) {
            case INT32, ENUM -> "static_cast<int32_t>(::lazyproto::read_varint32_at(" + buf + ", " + pos + "))";
            case UINT32 -> "::lazyproto::read_varint32_at(" + buf + ", " + pos + ")";
            case SINT32 -> "::lazyproto::read_zigzag32_at(" + buf + ", " + pos + ")";
            case FIXED32 -> "::lazyproto::read_fixed32_at(" + buf + ", " + pos + ")";
            case SFIXED32 -> "static_cast<int32_t>(::lazyproto::read_fixed32_at(" + buf + ", " + pos + "))";
            case INT64 -> "static_cast<int64_t>(::lazyproto::read_varint64_at(" + buf + ", " + pos + "))";
            case UINT64 -> "::lazyproto::read_varint64_at(" + buf + ", " + pos + ")";
            case SINT64 -> "::lazyproto::read_zigzag64_at(" + buf + ", " + pos + ")";
            case FIXED64 -> "::lazyproto::read_fixed64_at(" + buf + ", " + pos + ")";
            case SFIXED64 -> "static_cast<int64_t>(::lazyproto::read_fixed64_at(" + buf + ", " + pos + "))";
            case FLOAT -> "::lazyproto::read_float_at(" + buf + ", " + pos + ")";
            case DOUBLE -> "::lazyproto::read_double_at(" + buf + ", " + pos + ")";
            case BOOL -> "::lazyproto::read_bool_at(" + buf + ", " + pos + ")";
            default -> throw new IllegalArgumentException("Unsupported read expr: " + t);
        };
    }

    private static String cppSizeExpr(FieldType t, String val) {
        return switch (t) {
            case INT32, ENUM -> "::lazyproto::varint_int32_size(" + val + ")";
            case UINT32 -> "::lazyproto::varint32_size(" + val + ")";
            case SINT32 -> "::lazyproto::zigzag32_size(" + val + ")";
            case FIXED32, SFIXED32, FLOAT -> "4U";
            case INT64 -> "::lazyproto::varint64_size(static_cast<uint64_t>(" + val + "))";
            case UINT64 -> "::lazyproto::varint64_size(" + val + ")";
            case SINT64 -> "::lazyproto::zigzag64_size(" + val + ")";
            case FIXED64, SFIXED64, DOUBLE -> "8U";
            case BOOL -> "1U";
            default -> throw new IllegalArgumentException("Unsupported size expr: " + t);
        };
    }

    private static String cppWriteValueStmt(FieldType t, String val) {
        return switch (t) {
            case INT32, ENUM -> "w.write_int32(" + val + ");";
            case UINT32 -> "w.write_varint32(" + val + ");";
            case SINT32 -> "w.write_zigzag32(" + val + ");";
            case FIXED32 -> "w.write_fixed32(" + val + ");";
            case SFIXED32 -> "w.write_fixed32(static_cast<uint32_t>(" + val + "));";
            case INT64 -> "w.write_varint64(static_cast<uint64_t>(" + val + "));";
            case UINT64 -> "w.write_varint64(" + val + ");";
            case SINT64 -> "w.write_zigzag64(" + val + ");";
            case FIXED64 -> "w.write_fixed64(" + val + ");";
            case SFIXED64 -> "w.write_fixed64(static_cast<uint64_t>(" + val + "));";
            case FLOAT -> "w.write_float(" + val + ");";
            case DOUBLE -> "w.write_double(" + val + ");";
            case BOOL -> "w.write_bool(" + val + ");";
            default -> throw new IllegalArgumentException("Unsupported write stmt: " + t);
        };
    }

    private static String cppPatchStmt(FieldModel f, String fn) {
        return switch (f.type()) {
            case INT32, ENUM -> "::lazyproto::WireWriter::patch_int32_at(p, " + fn + "_val_);";
            case UINT32 -> "::lazyproto::WireWriter::patch_varint32_at(p, " + fn + "_val_);";
            case SINT32 -> "::lazyproto::WireWriter::patch_zigzag32_at(p, " + fn + "_val_);";
            case FIXED32 -> "::lazyproto::WireWriter::patch_fixed32_at(p, " + fn + "_val_);";
            case SFIXED32 -> "::lazyproto::WireWriter::patch_fixed32_at(p, static_cast<uint32_t>(" + fn + "_val_));";
            case INT64 -> "::lazyproto::WireWriter::patch_varint64_at(p, static_cast<uint64_t>(" + fn + "_val_));";
            case UINT64 -> "::lazyproto::WireWriter::patch_varint64_at(p, " + fn + "_val_);";
            case SINT64 -> "::lazyproto::WireWriter::patch_zigzag64_at(p, " + fn + "_val_);";
            case FIXED64 -> "::lazyproto::WireWriter::patch_fixed64_at(p, " + fn + "_val_);";
            case SFIXED64 -> "::lazyproto::WireWriter::patch_fixed64_at(p, static_cast<uint64_t>(" + fn + "_val_));";
            case FLOAT -> "::lazyproto::WireWriter::patch_float_at(p, " + fn + "_val_);";
            case DOUBLE -> "::lazyproto::WireWriter::patch_double_at(p, " + fn + "_val_);";
            case BOOL -> "::lazyproto::WireWriter::patch_bool_at(p, " + fn + "_val_);";
            case STRING, BYTES -> "{ std::string_view sv = " + fn + "_str_.get(arena_const()); if (!sv.empty()) std::memcpy(p, sv.data(), sv.size()); }";
            default -> "";
        };
    }

    private static String cppMapKeyType(FieldModel kf) {
        return kf.type() == FieldType.STRING ? "std::string_view" : cppPrimitiveType(kf.type());
    }

    private String cppMapValueType(FieldModel vf) {
        return switch (vf.type()) {
            case STRING, BYTES -> "std::string_view";
            case ENUM -> resolveCppEnumType(vf.typeFullName());
            default -> cppPrimitiveType(vf.type());
        };
    }

    private String cppMapValueDefault(FieldModel vf) {
        return switch (vf.type()) {
            case STRING, BYTES -> "std::string_view{}";
            case ENUM -> "static_cast<" + resolveCppEnumType(vf.typeFullName()) + ">(0)";
            default -> cppDefaultLiteral(vf.type());
        };
    }
}
