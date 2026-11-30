package io.lazyproto.compiler.ir;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Language-agnostic semantic Intermediate Representation (IR) for {@code lazy-proto} code generation.
 *
 * <p>Shared across Java Core, C++20, and Java Compat emitters so all Protobuf rules
 * (slot assignment, tag precomputation, bitmask widths, packed defaults, synthetic oneof/map lowering,
 * and cycle detection) are resolved exactly once.
 */
public final class LazySchemaIR {
    private LazySchemaIR() {}

    public enum Syntax {
        PROTO2,
        PROTO3
    }

    public enum BitMaskKind {
        INT_32,     // <= 32 slots -> int
        LONG_64,    // 33..64 slots -> long
        LONG_ARRAY  // > 64 slots -> long[]
    }

    public enum Cardinality {
        SINGULAR,
        REPEATED,
        MAP
    }

    public enum FieldType {
        INT32(0, -1, true),
        INT64(0, -1, true),
        UINT32(0, -1, true),
        UINT64(0, -1, true),
        SINT32(0, -1, true),
        SINT64(0, -1, true),
        FIXED32(5, 4, true),
        FIXED64(1, 8, true),
        SFIXED32(5, 4, true),
        SFIXED64(1, 8, true),
        BOOL(0, 1, true),
        FLOAT(5, 4, true),
        DOUBLE(1, 8, true),
        ENUM(0, -1, true),
        STRING(2, -1, false),
        BYTES(2, -1, false),
        MESSAGE(2, -1, false);

        private final int wireType;
        private final int fixedWireSize; // -1 if variable length
        private final boolean packable;

        FieldType(int wireType, int fixedWireSize, boolean packable) {
            this.wireType = wireType;
            this.fixedWireSize = fixedWireSize;
            this.packable = packable;
        }

        public int wireType() { return wireType; }
        public int fixedWireSize() { return fixedWireSize; }
        public boolean isPackable() { return packable; }
        public boolean isIntBacked() {
            return this == INT32 || this == UINT32 || this == SINT32
                    || this == FIXED32 || this == SFIXED32 || this == ENUM;
        }
        public boolean isLongBacked() {
            return this == INT64 || this == UINT64 || this == SINT64
                    || this == FIXED64 || this == SFIXED64;
        }
        public boolean isStringOrBytes() {
            return this == STRING || this == BYTES;
        }
    }

    public record SchemaModel(
            List<FileModel> filesToGenerate,
            Map<String, MessageModel> messagesByFullName,
            Map<String, EnumModel> enumsByFullName
    ) {}

    public record FileModel(
            String protoFileName,
            Syntax syntax,
            String protoPackage,
            String resolvedJavaPackage,
            String resolvedOuterClassName,
            boolean javaMultipleFiles,
            String resolvedCppNamespace,
            List<String> dependencies,
            List<EnumModel> topLevelEnums,
            List<MessageModel> topLevelMessages
    ) {}

    public record EnumValueModel(
            String name,
            int number
    ) {}

    public record EnumModel(
            String protoName,
            String fullProtoName,
            String javaSimpleName,
            String javaQualifiedName,
            String cppSimpleName,
            String cppQualifiedName,
            boolean openEnum,
            List<EnumValueModel> values
    ) {}

    public record OneofModel(
            int index,
            String protoName,
            String pascalName,
            String camelName,
            List<Integer> memberSlots
    ) {}

    public static final class MessageModel {
        private final String protoName;
        private final String fullProtoName;
        private final String javaSimpleName;
        private final String javaQualifiedName;
        private final String cppSimpleName;
        private final String cppQualifiedName;
        private final boolean mapEntry;
        private final Syntax syntax;
        private final List<EnumModel> nestedEnums;
        private final List<MessageModel> nestedMessages;
        private final List<FieldModel> fields;
        private final List<OneofModel> oneofs;
        private final BitMaskKind bitMaskKind;
        private final int bitMaskWords;
        private final int initialTapeCap;
        private final boolean eagerLeafCandidate;

        public MessageModel(
                String protoName,
                String fullProtoName,
                String javaSimpleName,
                String javaQualifiedName,
                String cppSimpleName,
                String cppQualifiedName,
                boolean mapEntry,
                Syntax syntax,
                List<EnumModel> nestedEnums,
                List<MessageModel> nestedMessages,
                List<FieldModel> fields,
                List<OneofModel> oneofs,
                int initialTapeCap,
                boolean eagerLeafCandidate) {
            this.protoName = protoName;
            this.fullProtoName = fullProtoName;
            this.javaSimpleName = javaSimpleName;
            this.javaQualifiedName = javaQualifiedName;
            this.cppSimpleName = cppSimpleName;
            this.cppQualifiedName = cppQualifiedName;
            this.mapEntry = mapEntry;
            this.syntax = syntax;
            this.nestedEnums = Collections.unmodifiableList(nestedEnums);
            this.nestedMessages = Collections.unmodifiableList(nestedMessages);
            this.fields = Collections.unmodifiableList(fields);
            this.oneofs = Collections.unmodifiableList(oneofs);
            int n = fields.size();
            if (n <= 32) {
                this.bitMaskKind = BitMaskKind.INT_32;
                this.bitMaskWords = 1;
            } else if (n <= 64) {
                this.bitMaskKind = BitMaskKind.LONG_64;
                this.bitMaskWords = 1;
            } else {
                this.bitMaskKind = BitMaskKind.LONG_ARRAY;
                this.bitMaskWords = (n + 63) >>> 6;
            }
            this.initialTapeCap = initialTapeCap;
            this.eagerLeafCandidate = eagerLeafCandidate;
        }

        public String protoName() { return protoName; }
        public String fullProtoName() { return fullProtoName; }
        public String javaSimpleName() { return javaSimpleName; }
        public String javaQualifiedName() { return javaQualifiedName; }
        public String cppSimpleName() { return cppSimpleName; }
        public String cppQualifiedName() { return cppQualifiedName; }
        public boolean isMapEntry() { return mapEntry; }
        public Syntax syntax() { return syntax; }
        public List<EnumModel> nestedEnums() { return nestedEnums; }
        public List<MessageModel> nestedMessages() { return nestedMessages; }
        public List<FieldModel> fields() { return fields; }
        public List<OneofModel> oneofs() { return oneofs; }
        public BitMaskKind bitMaskKind() { return bitMaskKind; }
        public int bitMaskWords() { return bitMaskWords; }
        public int initialTapeCap() { return initialTapeCap; }
        public boolean isEagerLeafCandidate() { return eagerLeafCandidate; }
    }

    public static final class FieldModel {
        private final int slot;
        private final int fieldNumber;
        private final String protoName;
        private final String pascalName;
        private final String camelName;
        private final String upperSnakeName;
        private final FieldType type;
        private final Cardinality cardinality;
        private final boolean explicitPresence;
        private final boolean packed;
        private final int tagInt;
        private final int oneByteTag; // >0 if 1-byte tag, else -1
        private final int tagSize;
        private final int oneofIndex; // -1 if not in real oneof
        private final String typeFullName; // for MESSAGE or ENUM
        private final String mapEntryFullName; // for MAP
        private boolean cyclicEdge;

        public FieldModel(
                int slot,
                int fieldNumber,
                String protoName,
                String pascalName,
                String camelName,
                String upperSnakeName,
                FieldType type,
                Cardinality cardinality,
                boolean explicitPresence,
                boolean packed,
                int oneofIndex,
                String typeFullName,
                String mapEntryFullName) {
            this.slot = slot;
            this.fieldNumber = fieldNumber;
            this.protoName = protoName;
            this.pascalName = pascalName;
            this.camelName = camelName;
            this.upperSnakeName = upperSnakeName;
            this.type = type;
            this.cardinality = cardinality;
            this.explicitPresence = explicitPresence;
            this.packed = packed;
            int primaryWireType = (cardinality == Cardinality.REPEATED && packed) ? 2 : type.wireType();
            this.tagInt = (fieldNumber << 3) | primaryWireType;
            this.oneByteTag = (this.tagInt > 0 && this.tagInt < 128) ? this.tagInt : -1;
            this.tagSize = varint32SizeUnsigned(fieldNumber << 3);
            this.oneofIndex = oneofIndex;
            this.typeFullName = typeFullName;
            this.mapEntryFullName = mapEntryFullName;
        }

        private static int varint32SizeUnsigned(int v) {
            int log2 = 31 - Integer.numberOfLeadingZeros(v | 1);
            return (log2 * 9 + 73) >>> 6;
        }

        public int slot() { return slot; }
        public int fieldNumber() { return fieldNumber; }
        public String protoName() { return protoName; }
        public String pascalName() { return pascalName; }
        public String camelName() { return camelName; }
        public String upperSnakeName() { return upperSnakeName; }
        public FieldType type() { return type; }
        public Cardinality cardinality() { return cardinality; }
        public boolean hasExplicitPresence() { return explicitPresence; }
        public boolean isPacked() { return packed; }
        public int tagInt() { return tagInt; }
        public int oneByteTag() { return oneByteTag; }
        public int tagSize() { return tagSize; }
        public int oneofIndex() { return oneofIndex; }
        public boolean isInOneof() { return oneofIndex >= 0; }
        public String typeFullName() { return typeFullName; }
        public String mapEntryFullName() { return mapEntryFullName; }
        public boolean isCyclicEdge() { return cyclicEdge; }
        public void setCyclicEdge(boolean cyclicEdge) { this.cyclicEdge = cyclicEdge; }
    }
}
