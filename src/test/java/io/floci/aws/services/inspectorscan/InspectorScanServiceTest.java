package io.floci.aws.services.inspectorscan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InspectorScanServiceTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final InspectorScanService service = new InspectorScanService(objectMapper);

    @Test
    void scanSbom_cycloneDxFormat_keepsComponentsWithEmptyVulnerabilities() throws Exception {
        JsonNode request = objectMapper.readTree("{\"outputFormat\":\"CYCLONE_DX_1_5\",\"sbom\":" + sbom() + "}");

        ObjectNode report = service.scanSbom(request);

        assertEquals("CycloneDX", report.path("bomFormat").asText());
        assertEquals("1.5", report.path("specVersion").asText());
        assertEquals("pkg:maven/org.example/lib@1.0", report.path("components").get(0).path("purl").asText());
        assertTrue(report.path("vulnerabilities").isArray());
        assertEquals(0, report.path("vulnerabilities").size());
    }

    @Test
    void scanSbom_cycloneDxFormat_replacesSubmittedVulnerabilities() throws Exception {
        JsonNode request = objectMapper.readTree("{\"outputFormat\":\"CYCLONE_DX_1_5\",\"sbom\":"
                + "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"vulnerabilities\":[{\"id\":\"CVE-1\"}]}}");

        ObjectNode report = service.scanSbom(request);

        assertEquals(0, report.path("vulnerabilities").size());
        assertEquals(1, request.path("sbom").path("vulnerabilities").size());
    }

    @Test
    void scanSbom_inspectorFormat_reportsZeroFindings() throws Exception {
        JsonNode request = objectMapper.readTree("{\"outputFormat\":\"INSPECTOR\",\"sbom\":" + sbom() + "}");

        ObjectNode report = service.scanSbom(request);

        assertEquals(0, report.path("vulnerabilities").size());
        assertEquals(0, report.path("messages").size());
        for (String severity : InspectorScanService.SEVERITIES) {
            assertEquals(0, report.path("vulnerability_count").path(severity).asInt(-1));
        }
        assertEquals(5, report.path("vulnerability_count").size());
        assertFalse(report.has("sbom"));
        assertFalse(report.has("components"));
    }

    @Test
    void scanSbom_inspectorAltFormat_isAccepted() throws Exception {
        ObjectNode report = service.scanSbom(
                objectMapper.readTree("{\"outputFormat\":\"INSPECTOR_ALT\",\"sbom\":" + sbom() + "}"));

        assertEquals(0, report.path("vulnerabilities").size());
    }

    @Test
    void scanSbom_missingSbom_isValidationException() throws Exception {
        AwsException e = assertThrows(AwsException.class,
                () -> service.scanSbom(objectMapper.readTree("{\"outputFormat\":\"INSPECTOR\"}")));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("FIELD_VALIDATION_FAILED", e.getExtendedData().get("reason"));
    }

    @Test
    void scanSbom_nonObjectSbom_isValidationException() throws Exception {
        AwsException e = assertThrows(AwsException.class,
                () -> service.scanSbom(objectMapper.readTree("{\"sbom\":\"not a document\"}")));

        assertEquals("CANNOT_PARSE", e.getExtendedData().get("reason"));
    }

    @Test
    void scanSbom_unknownOutputFormat_isValidationException() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> service.scanSbom(
                objectMapper.readTree("{\"outputFormat\":\"SPDX\",\"sbom\":" + sbom() + "}")));

        assertEquals("FIELD_VALIDATION_FAILED", e.getExtendedData().get("reason"));
    }

    @Test
    void scanSbom_nonCycloneDxDocument_isUnsupportedSbomType() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> service.scanSbom(
                objectMapper.readTree("{\"sbom\":{\"bomFormat\":\"SPDX\"}}")));

        assertEquals("UNSUPPORTED_SBOM_TYPE", e.getExtendedData().get("reason"));
    }

    @Test
    void scanSbom_tooManyComponents_isValidationException() {
        ObjectNode sbom = objectMapper.createObjectNode().put("bomFormat", "CycloneDX");
        ArrayNode components = sbom.putArray("components");
        for (int i = 0; i <= InspectorScanService.MAX_COMPONENTS; i++) {
            components.addObject().put("name", "c" + i);
        }
        ObjectNode request = objectMapper.createObjectNode();
        request.set("sbom", sbom);

        AwsException e = assertThrows(AwsException.class, () -> service.scanSbom(request));

        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void scanSbom_omittedOutputFormat_isInspectorReport() throws Exception {
        ObjectNode report = service.scanSbom(objectMapper.readTree("{\"sbom\":" + sbom() + "}"));

        assertEquals(Set.of("messages", "vulnerabilities", "vulnerability_count"), fieldNames(report));
    }

    @Test
    void scanSbom_inspectorFormats_haveExactlyTheAwsTopLevelKeys() throws Exception {
        for (String format : List.of("INSPECTOR", "INSPECTOR_ALT")) {
            ObjectNode report = service.scanSbom(objectMapper.readTree(
                    "{\"outputFormat\":\"" + format + "\",\"sbom\":" + sbom() + "}"));

            assertEquals(Set.of("messages", "vulnerabilities", "vulnerability_count"), fieldNames(report), format);
            assertEquals(Set.of("critical", "high", "medium", "low", "other"),
                    fieldNames(report.path("vulnerability_count")), format);
        }
    }

    @Test
    void scanSbom_cycloneDxFormat_rewritesTheDocumentLikeAws() throws Exception {
        String submitted = "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\","
                + "\"serialNumber\":\"urn:uuid:00000000-0000-0000-0000-000000000001\",\"version\":1,"
                + "\"metadata\":{\"component\":{\"type\":\"application\",\"name\":\"plugin\"}},"
                + "\"components\":[{\"type\":\"library\",\"name\":\"lib\",\"version\":\"1.0\"}]}";
        ObjectNode report = service.scanSbom(objectMapper.readTree(
                "{\"outputFormat\":\"CYCLONE_DX_1_5\",\"sbom\":" + submitted + "}"));

        assertEquals(Set.of("bomFormat", "components", "metadata", "serialNumber", "specVersion", "vulnerabilities"),
                fieldNames(report));
        assertEquals("CycloneDX", report.path("bomFormat").asText());
        assertEquals("1.5", report.path("specVersion").asText());
        assertEquals("lib", report.path("components").get(0).path("name").asText());
        assertEquals(0, report.path("vulnerabilities").size());
        String serial = report.path("serialNumber").asText();
        assertTrue(serial.startsWith("urn:uuid:"), serial);
        assertNotEquals("urn:uuid:00000000-0000-0000-0000-000000000001", serial);
        UUID.fromString(serial.substring("urn:uuid:".length()));

        JsonNode metadata = report.path("metadata");
        assertEquals(Set.of("properties", "timestamp", "tools"), fieldNames(metadata));
        Instant.parse(metadata.path("timestamp").asText());
        JsonNode services = metadata.path("tools").path("services");
        assertEquals(1, services.size());
        assertEquals("Amazon Inspector Scan SBOM API", services.get(0).path("name").asText());
        assertTrue(services.get(0).has("version"));
        JsonNode properties = metadata.path("properties");
        assertEquals(6, properties.size());
        for (JsonNode property : properties) {
            assertTrue(property.path("name").asText().startsWith("amazon:inspector:sbom_scanner:"));
            assertEquals("0", property.path("value").asText());
        }
        assertEquals("amazon:inspector:sbom_scanner:malicious_packages", properties.get(5).path("name").asText());
    }

    @Test
    void scanSbom_5000Components_isAccepted() {
        ObjectNode report = service.scanSbom(requestWithComponents(5000));

        assertEquals(0, report.path("vulnerabilities").size());
    }

    @Test
    void scanSbom_5001Components_isValidationExceptionWithTheAwsMessage() {
        AwsException e = assertThrows(AwsException.class, () -> service.scanSbom(requestWithComponents(5001)));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("Input SBOM failed validation: Max number of components exceeded (5000)", e.getMessage());
    }

    @Test
    void scanSbom_missingBomFormat_isValidationExceptionWithTheAwsMessage() throws Exception {
        AwsException e = assertThrows(AwsException.class,
                () -> service.scanSbom(objectMapper.readTree("{\"sbom\":{}}")));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Input SBOM failed validation: Invalid value for \"bomFormat\"", e.getMessage());
    }

    @Test
    void scanSbom_spdxDocument_isValidationExceptionWithTheAwsMessage() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> service.scanSbom(
                objectMapper.readTree("{\"sbom\":{\"spdxVersion\":\"SPDX-2.3\",\"name\":\"x\"}}")));

        assertEquals("Input SBOM failed validation: Invalid value for \"bomFormat\"", e.getMessage());
    }

    private ObjectNode requestWithComponents(int count) {
        ObjectNode sbom = objectMapper.createObjectNode().put("bomFormat", "CycloneDX").put("specVersion", "1.5");
        ArrayNode components = sbom.putArray("components");
        for (int i = 0; i < count; i++) {
            components.addObject().put("type", "library").put("name", "c" + i).put("version", "1.0");
        }
        ObjectNode request = objectMapper.createObjectNode();
        request.set("sbom", sbom);
        return request;
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String sbom() {
        return "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,"
                + "\"metadata\":{\"component\":{\"type\":\"application\",\"name\":\"plugin\"}},"
                + "\"components\":[{\"type\":\"library\",\"name\":\"lib\",\"version\":\"1.0\","
                + "\"purl\":\"pkg:maven/org.example/lib@1.0\"}]}";
    }
}
