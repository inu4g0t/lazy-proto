package io.lazyproto.compiler.ir;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import io.lazyproto.compiler.CodegenConfig;
import io.lazyproto.compiler.ir.LazySchemaIR.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds {@link LazySchemaIR.SchemaModel} from {@code protoc}'s {@link FileDescriptorProto} list.
 */
public final class DescriptorIrBuilder {

    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null",
            "record", "sealed", "permits", "var", "yield"
    );

    private DescriptorIrBuilder() {}

    public static SchemaModel build(
            List<FileDescriptorProto> allFiles,
            List<String> filesToGenerateNames,
            CodegenConfig config) {

        Map<String, MessageModel> messagesByFullName = new LinkedHashMap<>();
        Map<String, EnumModel> enumsByFullName = new LinkedHashMap<>();
        Map<String, DescriptorProto> rawMessagesByFullName = new HashMap<>();

        // Pass 1: Index all raw DescriptorProtos so map_entry lookups work across files
        for (FileDescriptorProto file : allFiles) {
            String pkgPrefix = file.getPackage().isEmpty() ? "" : "." + file.getPackage();
            for (DescriptorProto msg : file.getMessageTypeList()) {
                indexRawMessages(pkgPrefix + "." + msg.getName(), msg, rawMessagesByFullName);
            }
        }

        // Pass 2: Build FileModels, EnumModels, MessageModels
        Set<String> targetSet = new HashSet<>(filesToGenerateNames);
        List<FileModel> filesToGenerate = new ArrayList<>();

        for (FileDescriptorProto file : allFiles) {
            Syntax syntax = "proto2".equals(file.getSyntax()) || file.getSyntax().isEmpty()
                    ? Syntax.PROTO2
                    : Syntax.PROTO3;
            String protoJavaPkg = file.getOptions().hasJavaPackage()
                    ? file.getOptions().getJavaPackage()
                    : file.getPackage();
            String resolvedJavaPkg = config.formatJavaPackage(protoJavaPkg);
            String resolvedCppNs = config.formatCppNamespace(file.getPackage());
            boolean multipleFiles = config.resolveMultipleFiles(
                    file.getOptions().hasJavaMultipleFiles() && file.getOptions().getJavaMultipleFiles());
            String baseOuter = file.getOptions().hasJavaOuterClassname()
                    ? file.getOptions().getJavaOuterClassname()
                    : deriveOuterClassName(file);
            String resolvedOuter = config.formatOuterClassName(baseOuter);

            String pkgPrefix = file.getPackage().isEmpty() ? "" : "." + file.getPackage();
            String javaParentPrefix = multipleFiles
                    ? (resolvedJavaPkg.isEmpty() ? "" : resolvedJavaPkg + ".")
                    : (resolvedJavaPkg.isEmpty() ? resolvedOuter + "." : resolvedJavaPkg + "." + resolvedOuter + ".");
            String cppParentPrefix = resolvedCppNs.isEmpty() ? "::" : "::" + resolvedCppNs + "::";

            List<EnumModel> topEnums = new ArrayList<>();
            for (EnumDescriptorProto e : file.getEnumTypeList()) {
                EnumModel em = buildEnum(e, pkgPrefix + "." + e.getName(), javaParentPrefix, cppParentPrefix, true, syntax, config);
                topEnums.add(em);
                enumsByFullName.put(em.fullProtoName(), em);
            }

            List<MessageModel> topMsgs = new ArrayList<>();
            for (DescriptorProto m : file.getMessageTypeList()) {
                MessageModel mm = buildMessage(
                        m, pkgPrefix + "." + m.getName(), javaParentPrefix, cppParentPrefix, true, syntax,
                        rawMessagesByFullName, messagesByFullName, enumsByFullName, config);
                topMsgs.add(mm);
            }

            FileModel fm = new FileModel(
                    file.getName(),
                    syntax,
                    file.getPackage(),
                    resolvedJavaPkg,
                    resolvedOuter,
                    multipleFiles,
                    resolvedCppNs,
                    List.copyOf(file.getDependencyList()),
                    topEnums,
                    topMsgs
            );
            if (targetSet.contains(file.getName())) {
                filesToGenerate.add(fm);
            }
        }

        // Pass 3: Detect cyclic singular message edges
        detectCycles(messagesByFullName);

        return new SchemaModel(filesToGenerate, messagesByFullName, enumsByFullName);
    }

    private static void indexRawMessages(String fullName, DescriptorProto msg, Map<String, DescriptorProto> map) {
        map.put(fullName, msg);
        for (DescriptorProto nested : msg.getNestedTypeList()) {
            indexRawMessages(fullName + "." + nested.getName(), nested, map);
        }
    }

    private static EnumModel buildEnum(
            EnumDescriptorProto e,
            String fullProtoName,
            String javaParentPrefix,
            String cppParentPrefix,
            boolean isTopLevel,
            Syntax syntax,
            CodegenConfig config) {
        String simpleName = isTopLevel ? config.formatClassName(e.getName()) : e.getName();
        String qualifiedName = javaParentPrefix + simpleName;
        String cppQualified = cppParentPrefix + simpleName;
        List<EnumValueModel> vals = new ArrayList<>(e.getValueCount());
        for (EnumValueDescriptorProto v : e.getValueList()) {
            vals.add(new EnumValueModel(v.getName(), v.getNumber()));
        }
        if (syntax == Syntax.PROTO2 && !vals.isEmpty() && vals.get(0).number() != 0) {
            throw new IllegalArgumentException(
                    "Unsupported proto2 enum '" + fullProtoName + "': first enum value '"
                    + vals.get(0).name() + "' has non-zero number " + vals.get(0).number()
                    + " (lazy-proto requires zero default; see UNSUPPORTED.md).");
        }
        return new EnumModel(e.getName(), fullProtoName, simpleName, qualifiedName, simpleName, cppQualified, syntax == Syntax.PROTO3, vals);
    }

    private static MessageModel buildMessage(
            DescriptorProto m,
            String fullProtoName,
            String javaParentPrefix,
            String cppParentPrefix,
            boolean isTopLevel,
            Syntax syntax,
            Map<String, DescriptorProto> rawMessages,
            Map<String, MessageModel> messagesByFullName,
            Map<String, EnumModel> enumsByFullName,
            CodegenConfig config) {

        boolean isMapEntry = m.hasOptions() && m.getOptions().getMapEntry();
        if (m.getExtensionCount() > 0 || m.getExtensionRangeCount() > 0) {
            throw new IllegalArgumentException(
                    "Unsupported proto2 extensions on message '" + fullProtoName
                    + "' (see UNSUPPORTED.md).");
        }
        String simpleName = isTopLevel ? config.formatClassName(m.getName()) : m.getName();
        String qualifiedName = javaParentPrefix + simpleName;
        String childPrefix = qualifiedName + ".";
        String cppQualified = cppParentPrefix + simpleName;
        String cppChildPrefix = cppQualified + "::";

        List<EnumModel> nestedEnums = new ArrayList<>();
        for (EnumDescriptorProto e : m.getEnumTypeList()) {
            EnumModel em = buildEnum(e, fullProtoName + "." + e.getName(), childPrefix, cppChildPrefix, false, syntax, config);
            nestedEnums.add(em);
            enumsByFullName.put(em.fullProtoName(), em);
        }

        List<MessageModel> nestedMsgs = new ArrayList<>();
        for (DescriptorProto nested : m.getNestedTypeList()) {
            MessageModel nm = buildMessage(
                    nested, fullProtoName + "." + nested.getName(), childPrefix, cppChildPrefix, false, syntax,
                    rawMessages, messagesByFullName, enumsByFullName, config);
            nestedMsgs.add(nm);
        }

        // Identify real oneofs (exclude synthetic proto3 optional oneofs)
        Map<Integer, Integer> protoOneofToRealIndex = new HashMap<>();
        List<OneofDescriptorProto> realOneofProtos = new ArrayList<>();
        List<List<Integer>> realOneofMemberSlots = new ArrayList<>();
        for (int i = 0; i < m.getOneofDeclCount(); i++) {
            boolean isSynthetic = isSyntheticOneof(m, i);
            if (!isSynthetic) {
                protoOneofToRealIndex.put(i, realOneofProtos.size());
                realOneofProtos.add(m.getOneofDecl(i));
                realOneofMemberSlots.add(new ArrayList<>());
            }
        }

        List<FieldModel> fields = new ArrayList<>(m.getFieldCount());
        int repeatedBonus = 0;
        boolean hasComplexField = false;

        for (int slot = 0; slot < m.getFieldCount(); slot++) {
            FieldDescriptorProto f = m.getField(slot);
            if (f.getLabel() == FieldDescriptorProto.Label.LABEL_REQUIRED) {
                throw new IllegalArgumentException(
                        "Unsupported proto2 'required' field '" + fullProtoName + "." + f.getName()
                        + "' (lazy-proto rejects proto2 required constraints at compile time; see UNSUPPORTED.md).");
            }
            if (f.hasDefaultValue() && !f.getDefaultValue().isEmpty()) {
                throw new IllegalArgumentException(
                        "Unsupported proto2 explicit default value on field '" + fullProtoName + "." + f.getName()
                        + "' [default = " + f.getDefaultValue()
                        + "] (lazy-proto rejects non-zero/explicit proto2 defaults at compile time; see UNSUPPORTED.md).");
            }
            FieldType ft = mapFieldType(f.getType());
            boolean isRepeatedProto = f.getLabel() == FieldDescriptorProto.Label.LABEL_REPEATED;
            boolean isMap = false;
            String mapEntryFullName = null;
            if (isRepeatedProto && ft == FieldType.MESSAGE) {
                DescriptorProto targetRaw = rawMessages.get(f.getTypeName());
                if (targetRaw != null && targetRaw.hasOptions() && targetRaw.getOptions().getMapEntry()) {
                    isMap = true;
                    mapEntryFullName = f.getTypeName();
                }
            }

            Cardinality card = isMap ? Cardinality.MAP : (isRepeatedProto ? Cardinality.REPEATED : Cardinality.SINGULAR);
            int realOneofIdx = -1;
            if (f.hasOneofIndex() && !(f.hasProto3Optional() && f.getProto3Optional())) {
                Integer mapped = protoOneofToRealIndex.get(f.getOneofIndex());
                if (mapped != null) {
                    realOneofIdx = mapped;
                    realOneofMemberSlots.get(realOneofIdx).add(slot);
                }
            }

            boolean explicitPresence;
            if (card != Cardinality.SINGULAR) {
                explicitPresence = false;
            } else if (ft == FieldType.MESSAGE || realOneofIdx >= 0 || syntax == Syntax.PROTO2) {
                explicitPresence = true;
            } else {
                explicitPresence = f.hasProto3Optional() && f.getProto3Optional();
            }

            boolean packed = false;
            if (card == Cardinality.REPEATED && ft.isPackable()) {
                if (f.hasOptions() && f.getOptions().hasPacked()) {
                    packed = f.getOptions().getPacked();
                } else {
                    packed = (syntax == Syntax.PROTO3);
                }
            }

            if (card != Cardinality.SINGULAR || ft == FieldType.MESSAGE || realOneofIdx >= 0) {
                hasComplexField = true;
            }
            if (card == Cardinality.REPEATED || card == Cardinality.MAP) {
                repeatedBonus += 12;
            }

            String pascal = escapePascalMethodSuffix(toPascalCase(f.getName()));
            String camel = escapeJavaIdentifier(toCamelCase(f.getName()));
            String upperSnake = toUpperSnake(f.getName());

            FieldModel fm = new FieldModel(
                    slot,
                    f.getNumber(),
                    f.getName(),
                    pascal,
                    camel,
                    upperSnake,
                    ft,
                    card,
                    explicitPresence,
                    packed,
                    realOneofIdx,
                    (ft == FieldType.MESSAGE || ft == FieldType.ENUM) ? f.getTypeName() : null,
                    mapEntryFullName
            );
            fields.add(fm);
        }

        List<OneofModel> oneofs = new ArrayList<>(realOneofProtos.size());
        for (int i = 0; i < realOneofProtos.size(); i++) {
            String name = realOneofProtos.get(i).getName();
            oneofs.add(new OneofModel(
                    i,
                    name,
                    toPascalCase(name),
                    escapeJavaIdentifier(toCamelCase(name)),
                    List.copyOf(realOneofMemberSlots.get(i))
            ));
        }

        int autoCap = nextPow2(Math.max(8, Math.min(128, fields.size() + 4 + repeatedBonus)));
        int tapeCap = config.inlineTapeCapOverride() > 0 ? config.inlineTapeCapOverride() : autoCap;
        boolean eagerLeaf = config.eagerLeafEnabled() && !isMapEntry && !hasComplexField && fields.size() > 0 && fields.size() <= 12;

        MessageModel mm = new MessageModel(
                m.getName(),
                fullProtoName,
                simpleName,
                qualifiedName,
                simpleName,
                cppQualified,
                isMapEntry,
                syntax,
                nestedEnums,
                nestedMsgs,
                fields,
                oneofs,
                tapeCap,
                eagerLeaf
        );
        messagesByFullName.put(fullProtoName, mm);
        return mm;
    }

    private static boolean isSyntheticOneof(DescriptorProto msg, int oneofIdx) {
        boolean anyField = false;
        for (FieldDescriptorProto f : msg.getFieldList()) {
            if (f.hasOneofIndex() && f.getOneofIndex() == oneofIdx) {
                anyField = true;
                if (!(f.hasProto3Optional() && f.getProto3Optional())) {
                    return false;
                }
            }
        }
        return anyField;
    }

    private static void detectCycles(Map<String, MessageModel> messages) {
        for (MessageModel m : messages.values()) {
            for (FieldModel f : m.fields()) {
                if (f.cardinality() == Cardinality.SINGULAR && f.type() == FieldType.MESSAGE) {
                    if (canReach(f.typeFullName(), m.fullProtoName(), messages)) {
                        f.setCyclicEdge(true);
                    }
                }
            }
        }
    }

    private static boolean canReach(String start, String target, Map<String, MessageModel> messages) {
        if (start == null) return false;
        Set<String> visited = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(start);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            if (cur.equals(target)) return true;
            if (!visited.add(cur)) continue;
            MessageModel mm = messages.get(cur);
            if (mm == null) continue;
            for (FieldModel f : mm.fields()) {
                if (f.cardinality() == Cardinality.SINGULAR && f.type() == FieldType.MESSAGE && f.typeFullName() != null) {
                    stack.push(f.typeFullName());
                }
            }
        }
        return false;
    }

    private static FieldType mapFieldType(FieldDescriptorProto.Type t) {
        return switch (t) {
            case TYPE_INT32 -> FieldType.INT32;
            case TYPE_INT64 -> FieldType.INT64;
            case TYPE_UINT32 -> FieldType.UINT32;
            case TYPE_UINT64 -> FieldType.UINT64;
            case TYPE_SINT32 -> FieldType.SINT32;
            case TYPE_SINT64 -> FieldType.SINT64;
            case TYPE_FIXED32 -> FieldType.FIXED32;
            case TYPE_FIXED64 -> FieldType.FIXED64;
            case TYPE_SFIXED32 -> FieldType.SFIXED32;
            case TYPE_SFIXED64 -> FieldType.SFIXED64;
            case TYPE_BOOL -> FieldType.BOOL;
            case TYPE_FLOAT -> FieldType.FLOAT;
            case TYPE_DOUBLE -> FieldType.DOUBLE;
            case TYPE_ENUM -> FieldType.ENUM;
            case TYPE_STRING -> FieldType.STRING;
            case TYPE_BYTES -> FieldType.BYTES;
            case TYPE_MESSAGE -> FieldType.MESSAGE;
            case TYPE_GROUP -> throw new UnsupportedOperationException("Legacy proto2 GROUP fields are not supported yet");
        };
    }

    private static String deriveOuterClassName(FileDescriptorProto file) {
        String base = file.getName();
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        if (base.endsWith(".proto")) base = base.substring(0, base.length() - 6);
        String candidate = toPascalCase(base);
        // Avoid collision with top-level message or enum name per protoc convention
        for (DescriptorProto m : file.getMessageTypeList()) {
            if (m.getName().equals(candidate)) return candidate + "OuterClass";
        }
        for (EnumDescriptorProto e : file.getEnumTypeList()) {
            if (e.getName().equals(candidate)) return candidate + "OuterClass";
        }
        return candidate;
    }

    public static String toPascalCase(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        boolean capNext = true;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '_' || c == '-' || c == '.') {
                capNext = true;
            } else if (capNext) {
                sb.append(Character.toUpperCase(c));
                capNext = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static String toCamelCase(String name) {
        String pascal = toPascalCase(name);
        if (pascal.isEmpty()) return pascal;
        return Character.toLowerCase(pascal.charAt(0)) + pascal.substring(1);
    }

    public static String toUpperSnake(String name) {
        StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '-' || c == '.') {
                sb.append('_');
            } else if (Character.isUpperCase(c) && i > 0 && name.charAt(i - 1) != '_'
                    && Character.isLowerCase(name.charAt(i - 1))) {
                sb.append('_').append(c);
            } else {
                sb.append(Character.toUpperCase(c));
            }
        }
        return sb.toString();
    }

    public static String escapeJavaIdentifier(String ident) {
        if (JAVA_KEYWORDS.contains(ident)) {
            return ident + "_";
        }
        return ident;
    }

    /** Avoids colliding with {@code final Object.getClass()} (matches protoc's {@code getClass_()}). */
    public static String escapePascalMethodSuffix(String pascal) {
        if ("Class".equals(pascal)) {
            return "Class_";
        }
        return pascal;
    }

    private static int nextPow2(int v) {
        int n = Integer.highestOneBit(v - 1) << 1;
        return Math.max(8, n);
    }
}
