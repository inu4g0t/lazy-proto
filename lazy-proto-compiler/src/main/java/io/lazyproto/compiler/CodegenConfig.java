package io.lazyproto.compiler;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Configurable code-generation options parsed from {@code protoc} plugin parameters
 * (e.g. {@code --lazyproto_out=target=java_core,class_prefix=Raw,java_package_suffix=.lazy:out}).
 */
public final class CodegenConfig {

    public enum Target {
        JAVA_CORE,
        CPP20,
        JAVA_COMPAT
    }

    public enum MultipleFilesMode {
        PROTO,
        TRUE,
        FALSE
    }

    public enum UnknownFieldsMode {
        PRESERVE,
        DROP
    }

    private final Target target;
    private final String javaPackageOverride;
    private final String javaPackageSuffix;
    private final String classPrefix;
    private final String classSuffix;
    private final MultipleFilesMode multipleFilesMode;
    private final String outerClassSuffix;
    private final UnknownFieldsMode unknownFieldsMode;
    private final boolean eagerLeafEnabled;
    private final int inlineTapeCapOverride; // <= 0 means auto heuristic
    private final String cppNamespaceOverride;
    private final String cppNamespaceSuffix;

    private CodegenConfig(Builder b) {
        this.target = b.target;
        this.javaPackageOverride = b.javaPackageOverride;
        this.javaPackageSuffix = b.javaPackageSuffix;
        this.classPrefix = b.classPrefix;
        this.classSuffix = b.classSuffix;
        this.multipleFilesMode = b.multipleFilesMode;
        this.outerClassSuffix = b.outerClassSuffix;
        this.unknownFieldsMode = b.unknownFieldsMode;
        this.eagerLeafEnabled = b.eagerLeafEnabled;
        this.inlineTapeCapOverride = b.inlineTapeCapOverride;
        this.cppNamespaceOverride = b.cppNamespaceOverride;
        this.cppNamespaceSuffix = b.cppNamespaceSuffix;
    }

    public static CodegenConfig defaults() {
        return new Builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static CodegenConfig parse(String parameterString) {
        Builder b = new Builder();
        if (parameterString == null || parameterString.isBlank()) {
            return b.build();
        }
        Map<String, String> kv = parseKeyValues(parameterString);
        for (Map.Entry<String, String> entry : kv.entrySet()) {
            String key = entry.getKey().trim().toLowerCase(Locale.ROOT);
            String val = entry.getValue().trim();
            switch (key) {
                case "target" -> b.target(parseTarget(val));
                case "java_package" -> b.javaPackageOverride(val);
                case "java_package_suffix" -> b.javaPackageSuffix(val);
                case "class_prefix" -> b.classPrefix(val);
                case "class_suffix" -> b.classSuffix(val);
                case "java_multiple_files" -> b.multipleFilesMode(parseMultipleFiles(val));
                case "outer_class_suffix" -> b.outerClassSuffix(val);
                case "unknown_fields" -> b.unknownFieldsMode(parseUnknownFields(val));
                case "eager_leaf" -> b.eagerLeafEnabled(parseBooleanStrict(key, val));
                case "inline_tape_cap" -> b.inlineTapeCapOverride(parseInlineTapeCap(val));
                case "cpp_namespace" -> b.cppNamespaceOverride(val);
                case "cpp_namespace_suffix" -> b.cppNamespaceSuffix(val);
                default -> throw new IllegalArgumentException(
                        "Unknown lazy-proto compiler option: '" + key + "' (supported: target, java_package, "
                                + "java_package_suffix, class_prefix, class_suffix, java_multiple_files, "
                                + "outer_class_suffix, unknown_fields, eager_leaf, inline_tape_cap, "
                                + "cpp_namespace, cpp_namespace_suffix)");
            }
        }
        return b.build();
    }

    private static Map<String, String> parseKeyValues(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        String[] parts = raw.split(",");
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException(
                        "Malformed lazy-proto option '" + trimmed + "'; expected key=value");
            }
            String k = trimmed.substring(0, eq).trim();
            String v = trimmed.substring(eq + 1).trim();
            out.put(k, v);
        }
        return Collections.unmodifiableMap(out);
    }

    private static Target parseTarget(String val) {
        return switch (val.toLowerCase(Locale.ROOT)) {
            case "java_core", "java-core", "core" -> Target.JAVA_CORE;
            case "cpp20", "cpp", "c++" -> Target.CPP20;
            case "java_compat", "java-compat", "compat" -> Target.JAVA_COMPAT;
            default -> throw new IllegalArgumentException(
                    "Unsupported target '" + val + "' (expected: java_core, cpp20, java_compat)");
        };
    }

    private static MultipleFilesMode parseMultipleFiles(String val) {
        return switch (val.toLowerCase(Locale.ROOT)) {
            case "proto", "auto" -> MultipleFilesMode.PROTO;
            case "true" -> MultipleFilesMode.TRUE;
            case "false" -> MultipleFilesMode.FALSE;
            default -> throw new IllegalArgumentException(
                    "Invalid java_multiple_files='" + val + "' (expected: proto, true, false)");
        };
    }

    private static UnknownFieldsMode parseUnknownFields(String val) {
        return switch (val.toLowerCase(Locale.ROOT)) {
            case "preserve" -> UnknownFieldsMode.PRESERVE;
            case "drop" -> UnknownFieldsMode.DROP;
            default -> throw new IllegalArgumentException(
                    "Invalid unknown_fields='" + val + "' (expected: preserve, drop)");
        };
    }

    private static boolean parseBooleanStrict(String key, String val) {
        if ("true".equalsIgnoreCase(val)) return true;
        if ("false".equalsIgnoreCase(val)) return false;
        throw new IllegalArgumentException("Invalid boolean for " + key + "='" + val + "'");
    }

    private static int parseInlineTapeCap(String val) {
        if ("auto".equalsIgnoreCase(val)) return 0;
        try {
            int n = Integer.parseInt(val);
            if (n < 4 || n > 65536) {
                throw new IllegalArgumentException("inline_tape_cap out of range [4..65536]: " + n);
            }
            return n;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid inline_tape_cap='" + val + "' (expected integer or 'auto')");
        }
    }

    public Target target() { return target; }
    public String javaPackageOverride() { return javaPackageOverride; }
    public String javaPackageSuffix() { return javaPackageSuffix; }
    public String classPrefix() { return classPrefix; }
    public String classSuffix() { return classSuffix; }
    public MultipleFilesMode multipleFilesMode() { return multipleFilesMode; }
    public String outerClassSuffix() { return outerClassSuffix; }
    public UnknownFieldsMode unknownFieldsMode() { return unknownFieldsMode; }
    public boolean eagerLeafEnabled() { return eagerLeafEnabled; }
    public int inlineTapeCapOverride() { return inlineTapeCapOverride; }
    public String cppNamespaceOverride() { return cppNamespaceOverride; }
    public String cppNamespaceSuffix() { return cppNamespaceSuffix; }

    public String formatJavaPackage(String protoJavaPackage) {
        String base = (javaPackageOverride != null && !javaPackageOverride.isEmpty())
                ? javaPackageOverride
                : (protoJavaPackage != null ? protoJavaPackage : "");
        if (javaPackageSuffix != null && !javaPackageSuffix.isEmpty()) {
            String suffix = javaPackageSuffix.startsWith(".") ? javaPackageSuffix : "." + javaPackageSuffix;
            return base.isEmpty() ? suffix.substring(1) : base + suffix;
        }
        return base;
    }

    public String formatCppNamespace(String protoPackage) {
        String base = (cppNamespaceOverride != null && !cppNamespaceOverride.isEmpty())
                ? cppNamespaceOverride.replace(".", "::")
                : (protoPackage != null && !protoPackage.isEmpty() ? protoPackage.replace(".", "::") : "lazyproto");
        if (cppNamespaceSuffix != null && !cppNamespaceSuffix.isEmpty()) {
            String suffix = cppNamespaceSuffix.replace(".", "::");
            if (suffix.startsWith("::")) suffix = suffix.substring(2);
            return base.isEmpty() ? suffix : base + "::" + suffix;
        }
        return base;
    }

    public String formatClassName(String simpleProtoName) {
        return classPrefix + simpleProtoName + classSuffix;
    }

    public String formatOuterClassName(String baseOuterName) {
        return baseOuterName + outerClassSuffix;
    }

    public boolean resolveMultipleFiles(boolean protoOption) {
        return switch (multipleFilesMode) {
            case PROTO -> protoOption;
            case TRUE -> true;
            case FALSE -> false;
        };
    }

    public static final class Builder {
        private Target target = Target.JAVA_CORE;
        private String javaPackageOverride = "";
        private String javaPackageSuffix = "";
        private String classPrefix = "";
        private String classSuffix = "";
        private MultipleFilesMode multipleFilesMode = MultipleFilesMode.PROTO;
        private String outerClassSuffix = "";
        private UnknownFieldsMode unknownFieldsMode = UnknownFieldsMode.PRESERVE;
        private boolean eagerLeafEnabled = true;
        private int inlineTapeCapOverride = 0;
        private String cppNamespaceOverride = "";
        private String cppNamespaceSuffix = "";

        public Builder target(Target v) { this.target = v; return this; }
        public Builder javaPackageOverride(String v) { this.javaPackageOverride = v == null ? "" : v; return this; }
        public Builder javaPackageSuffix(String v) { this.javaPackageSuffix = v == null ? "" : v; return this; }
        public Builder classPrefix(String v) { this.classPrefix = v == null ? "" : v; return this; }
        public Builder classSuffix(String v) { this.classSuffix = v == null ? "" : v; return this; }
        public Builder multipleFilesMode(MultipleFilesMode v) { this.multipleFilesMode = v; return this; }
        public Builder outerClassSuffix(String v) { this.outerClassSuffix = v == null ? "" : v; return this; }
        public Builder unknownFieldsMode(UnknownFieldsMode v) { this.unknownFieldsMode = v; return this; }
        public Builder eagerLeafEnabled(boolean v) { this.eagerLeafEnabled = v; return this; }
        public Builder inlineTapeCapOverride(int v) { this.inlineTapeCapOverride = v; return this; }
        public Builder cppNamespaceOverride(String v) { this.cppNamespaceOverride = v == null ? "" : v; return this; }
        public Builder cppNamespaceSuffix(String v) { this.cppNamespaceSuffix = v == null ? "" : v; return this; }

        public CodegenConfig build() {
            return new CodegenConfig(this);
        }
    }
}
