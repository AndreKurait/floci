package io.floci.aws.core.common;

import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import io.apicurio.registry.utils.protobuf.schema.FileDescriptorUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** The OpenTelemetry protocol's proto files, vendored under {@code proto/}, read as protobuf descriptors. */
public final class OtlpProtos {

    private OtlpProtos() {
    }

    /** The file {@code name}, by its path as another file imports it; {@code imports} are those it imports itself. */
    public static FileDescriptor file(String name, FileDescriptor... imports)
            throws IOException, DescriptorValidationException {
        Map<String, String> importedTexts = new HashMap<>();
        for (FileDescriptor imported : imports) {
            importedTexts.put(packageOf(imported.getName()) + "/" + fileOf(imported.getName()),
                    text(imported.getName()));
        }
        return FileDescriptor.buildFrom(FileDescriptorUtils.toFileDescriptorProto(text(name), fileOf(name),
                Optional.of(packageOf(name)), importedTexts).toBuilder().setName(name).build(), imports);
    }

    private static String packageOf(String name) {
        return name.substring(0, name.lastIndexOf('/')).replace('/', '.');
    }

    private static String fileOf(String name) {
        return name.substring(name.lastIndexOf('/') + 1);
    }

    private static String text(String name) throws IOException {
        try (InputStream input = OtlpProtos.class.getClassLoader().getResourceAsStream("proto/" + name)) {
            if (input == null) {
                throw new IOException("OTLP proto file not found: " + name);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
