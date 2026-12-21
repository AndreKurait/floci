package com.floci.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.document.Document;
import software.amazon.awssdk.protocols.json.internal.unmarshall.document.DocumentUnmarshaller;
import software.amazon.awssdk.protocols.jsoncore.JsonNodeParser;
import software.amazon.awssdk.services.inspectorscan.InspectorScanClient;
import software.amazon.awssdk.services.inspectorscan.model.OutputFormat;
import software.amazon.awssdk.services.inspectorscan.model.ScanSbomResponse;
import software.amazon.awssdk.services.inspectorscan.model.ValidationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Amazon Inspector Scan ScanSbom")
class InspectorScanTest {
    private static final String SBOM = "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,"
            + "\"metadata\":{\"component\":{\"type\":\"application\",\"name\":\"compat-plugin\"}},"
            + "\"components\":[{\"type\":\"library\",\"name\":\"log4j\",\"version\":\"1.2.17\","
            + "\"purl\":\"pkg:maven/log4j/log4j@1.2.17\"}]}";

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void inspectorFormatReportParsesFromTheDocumentString() throws Exception {
        try (InspectorScanClient client = TestFixtures.inspectorScanClient()) {
            ScanSbomResponse response = client.scanSbom(r -> r.sbom(document(SBOM))
                    .outputFormat(OutputFormat.INSPECTOR));

            // Callers commonly hand the response document's toString() to a JSON parser.
            JsonNode report = objectMapper.readTree(response.sbom().toString());
            assertThat(report.path("vulnerabilities").isArray()).isTrue();
            if (!TestFixtures.isRealAws()) {
                assertThat(report.path("vulnerabilities")).isEmpty();
                for (String severity : new String[] {"critical", "high", "medium", "low", "other"}) {
                    assertThat(report.path("vulnerability_count").path(severity).asInt(-1)).isZero();
                }
            }
        }
    }

    @Test
    void cycloneDxFormatEchoesTheSbom() throws Exception {
        try (InspectorScanClient client = TestFixtures.inspectorScanClient()) {
            ScanSbomResponse response = client.scanSbom(r -> r.sbom(document(SBOM))
                    .outputFormat(OutputFormat.CYCLONE_DX_1_5));

            JsonNode report = objectMapper.readTree(response.sbom().toString());
            assertThat(report.path("bomFormat").asText()).isEqualTo("CycloneDX");
            assertThat(report.path("vulnerabilities").isArray()).isTrue();
        }
    }

    @Test
    void nonCycloneDxSbomIsRejected() {
        try (InspectorScanClient client = TestFixtures.inspectorScanClient()) {
            assertThatThrownBy(() -> client.scanSbom(r -> r.sbom(document("{\"bomFormat\":\"SPDX\"}"))))
                    .isInstanceOf(ValidationException.class);
        }
    }

    private static Document document(String json) {
        return JsonNodeParser.create().parse(json).visit(new DocumentUnmarshaller());
    }
}
