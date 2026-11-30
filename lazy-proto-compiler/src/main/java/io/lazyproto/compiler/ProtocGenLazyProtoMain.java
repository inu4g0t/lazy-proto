package io.lazyproto.compiler;

import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest;
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse;
import io.lazyproto.compiler.cpp.Cpp20ViewEmitter;
import io.lazyproto.compiler.ir.DescriptorIrBuilder;
import io.lazyproto.compiler.ir.LazySchemaIR.SchemaModel;
import io.lazyproto.compiler.java.JavaCompatEmitter;
import io.lazyproto.compiler.java.JavaCoreEmitter;

import java.io.IOException;
import java.util.List;

/**
 * Standard {@code protoc} plugin entry point ({@code protoc-gen-lazyproto}).
 *
 * <p>Reads a binary {@link CodeGeneratorRequest} from {@code System.in}, builds the shared
 * {@link SchemaModel} IR, dispatches to the configured target emitter, and writes a
 * {@link CodeGeneratorResponse} to {@code System.out}.
 */
public final class ProtocGenLazyProtoMain {

    private ProtocGenLazyProtoMain() {}

    public static void main(String[] args) throws IOException {
        CodeGeneratorRequest request = CodeGeneratorRequest.parseFrom(System.in);
        CodeGeneratorResponse response = generate(request);
        response.writeTo(System.out);
        System.out.flush();
    }

    public static CodeGeneratorResponse generate(CodeGeneratorRequest request) {
        CodeGeneratorResponse.Builder resp = CodeGeneratorResponse.newBuilder()
                .setSupportedFeatures(CodeGeneratorResponse.Feature.FEATURE_PROTO3_OPTIONAL_VALUE);
        try {
            CodegenConfig config = CodegenConfig.parse(request.getParameter());
            SchemaModel schema = DescriptorIrBuilder.build(
                    request.getProtoFileList(),
                    request.getFileToGenerateList(),
                    config);

            List<CodeGeneratorResponse.File> files = switch (config.target()) {
                case JAVA_CORE -> new JavaCoreEmitter(schema, config).emitAll();
                case CPP20 -> new Cpp20ViewEmitter(schema, config).emitAll();
                case JAVA_COMPAT -> new JavaCompatEmitter(schema, config).emitAll();
            };
            resp.addAllFile(files);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            resp.setError("lazy-proto codegen failed: " + msg);
        }
        return resp.build();
    }
}
