package io.floci.aws.services.inspectorscan;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

@QuarkusTest
class InspectorScanIntegrationTest {
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/inspector-scan/aws4_request";
    private static final String SBOM = "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.5\",\"version\":1,"
            + "\"metadata\":{\"component\":{\"type\":\"application\",\"name\":\"plugin\"}},"
            + "\"components\":[{\"type\":\"library\",\"name\":\"lib\",\"version\":\"1.0\"}]}";

    @Test
    void scanSbomInspectorFormatReportsNoFindings() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"outputFormat\":\"INSPECTOR\",\"sbom\":" + SBOM + "}")
                .post("/scan/sbom").then().statusCode(200)
                .body("sbom.vulnerabilities", hasSize(0))
                .body("sbom.messages", hasSize(0))
                .body("sbom.vulnerability_count.critical", equalTo(0))
                .body("sbom.vulnerability_count.high", equalTo(0))
                .body("sbom.vulnerability_count.medium", equalTo(0))
                .body("sbom.vulnerability_count.low", equalTo(0))
                .body("sbom.vulnerability_count.other", equalTo(0));
    }

    @Test
    void scanSbomDefaultFormatIsInspectorReport() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"sbom\":" + SBOM + "}")
                .post("/scan/sbom").then().statusCode(200)
                .body("sbom.keySet()", containsInAnyOrder("messages", "vulnerabilities", "vulnerability_count"))
                .body("sbom.vulnerability_count.critical", equalTo(0));
    }

    @Test
    void scanSbomCycloneDxFormatReturnsTheRewrittenDocument() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"outputFormat\":\"CYCLONE_DX_1_5\",\"sbom\":" + SBOM + "}")
                .post("/scan/sbom").then().statusCode(200)
                .body("sbom.keySet()", containsInAnyOrder("bomFormat", "components", "metadata", "serialNumber",
                        "specVersion", "vulnerabilities"))
                .body("sbom.bomFormat", equalTo("CycloneDX"))
                .body("sbom.components[0].name", equalTo("lib"))
                .body("sbom.metadata.tools.services[0].name", equalTo("Amazon Inspector Scan SBOM API"))
                .body("sbom.vulnerabilities", hasSize(0));
    }

    @Test
    void scanSbomWithoutBomFormatIsValidationException() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"sbom\":{}}")
                .post("/scan/sbom").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Input SBOM failed validation: Invalid value for \"bomFormat\""));
    }

    @Test
    void scanSbomWithoutSbomIsValidationException() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"outputFormat\":\"INSPECTOR\"}")
                .post("/scan/sbom").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("reason", equalTo("FIELD_VALIDATION_FAILED"));
    }

    @Test
    void scanSbomWithUnknownOutputFormatIsValidationException() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"outputFormat\":\"SPDX\",\"sbom\":" + SBOM + "}")
                .post("/scan/sbom").then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }
}
