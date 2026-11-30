package io.lazyproto.compiler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class CodegenConfigTest {

    @Test
    @DisplayName("Default configuration preserves unknown fields and uses proto multiple-files setting")
    void testDefaults() {
        CodegenConfig cfg = CodegenConfig.parse("");
        assertEquals(CodegenConfig.Target.JAVA_CORE, cfg.target());
        assertEquals("", cfg.classPrefix());
        assertEquals("", cfg.classSuffix());
        assertEquals(CodegenConfig.MultipleFilesMode.PROTO, cfg.multipleFilesMode());
        assertEquals(CodegenConfig.UnknownFieldsMode.PRESERVE, cfg.unknownFieldsMode());
        assertTrue(cfg.eagerLeafEnabled());
        assertEquals(0, cfg.inlineTapeCapOverride());
        assertEquals("com.acme.proto", cfg.formatJavaPackage("com.acme.proto"));
        assertEquals("OrderEnvelope", cfg.formatClassName("OrderEnvelope"));
    }

    @Test
    @DisplayName("Configurable naming, package suffix/override, unknown fields, and tape cap options parse cleanly")
    void testCustomOptions() {
        CodegenConfig cfg = CodegenConfig.parse(
                "target=java_core,java_package_suffix=.lazy,class_prefix=Raw,class_suffix=View,"
                        + "java_multiple_files=false,outer_class_suffix=LazyOuter,"
                        + "unknown_fields=drop,eager_leaf=false,inline_tape_cap=32");
        assertEquals(CodegenConfig.Target.JAVA_CORE, cfg.target());
        assertEquals("io.acme.lazy", cfg.formatJavaPackage("io.acme"));
        assertEquals("RawOrderEnvelopeView", cfg.formatClassName("OrderEnvelope"));
        assertEquals("OrderProtoLazyOuter", cfg.formatOuterClassName("OrderProto"));
        assertFalse(cfg.resolveMultipleFiles(true));
        assertEquals(CodegenConfig.UnknownFieldsMode.DROP, cfg.unknownFieldsMode());
        assertFalse(cfg.eagerLeafEnabled());
        assertEquals(32, cfg.inlineTapeCapOverride());
    }

    @Test
    @DisplayName("Package override takes precedence over proto package and combines with suffix")
    void testPackageOverride() {
        CodegenConfig cfg = CodegenConfig.parse("java_package=com.custom.gen,java_package_suffix=core");
        assertEquals("com.custom.gen.core", cfg.formatJavaPackage("io.ignored"));
    }

    @Test
    @DisplayName("Invalid options fail fast with clear diagnostics")
    void testInvalidOptions() {
        assertThrows(IllegalArgumentException.class, () -> CodegenConfig.parse("bad_option=1"));
        assertThrows(IllegalArgumentException.class, () -> CodegenConfig.parse("target=rust_invalid"));
        assertThrows(IllegalArgumentException.class, () -> CodegenConfig.parse("unknown_fields=maybe"));
        assertThrows(IllegalArgumentException.class, () -> CodegenConfig.parse("inline_tape_cap=2"));
        assertThrows(IllegalArgumentException.class, () -> CodegenConfig.parse("malformed_no_equals"));
    }
}
