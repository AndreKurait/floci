package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class ApiGatewayDocumentationFixtures {
    private static final ObjectMapper JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private ApiGatewayDocumentationFixtures() {
    }

    static String document(List<Map<String, Object>> parts) {
        ObjectNode document = JSON.createObjectNode().put("openapi", "3.0.1");
        document.putObject("info").put("title", "Documentation only; must not rename the API").put("version", "1");
        document.putObject("paths");
        document.putObject("x-amazon-apigateway-documentation").put("version", "snapshot-1")
                .set("documentationParts", JSON.valueToTree(parts));
        return document.toString();
    }

    static Map<String, Object> part(Map<String, String> location, Object properties) {
        return Map.of("location", location, "properties", properties);
    }

    static Map<String, JsonNode> persistedRecords(Path directory) throws IOException {
        Map<String, JsonNode> result = new TreeMap<>();
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory, "apigateway-*")) {
            for (Path path : paths) {
                if (!path.getFileName().toString().endsWith(".tmp") && Files.isRegularFile(path)) {
                    result.put("file:" + directory.relativize(path), JSON.valueToTree(
                            Base64.getEncoder().encodeToString(Files.readAllBytes(path))));
                }
            }
        }
        return result;
    }
}
