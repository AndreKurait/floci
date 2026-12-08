package io.floci.aws.services.inspectorscan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Amazon Inspector Scan {@code ScanSbom}, emulated without a vulnerability database.
 *
 * <p>Floci has no vulnerability feed, so every scan reports no findings: {@code vulnerabilities} is always empty
 * and every count is zero. The request is validated the way AWS validates it: an SBOM document is required, it must
 * declare {@code "bomFormat": "CycloneDX"} (a missing value fails too), it carries at most 5000 components, and
 * {@code outputFormat} is one of the modeled values and defaults to {@code INSPECTOR}. SBOM content failures use the
 * messages AWS returns, prefixed {@code Input SBOM failed validation:}. The response is the report shape of the
 * requested format with nothing in it:
 * <ul>
 *   <li>{@code INSPECTOR} and {@code INSPECTOR_ALT}: exactly {@code messages} (empty), {@code vulnerabilities}
 *   (empty) and {@code vulnerability_count} (zero for critical, high, medium, low and other);</li>
 *   <li>{@code CYCLONE_DX_1_5}: a CycloneDX 1.5 document with the submitted {@code components}, a new
 *   {@code serialNumber}, service-written {@code metadata} (a {@code tools.services} entry naming the scanner,
 *   zero-valued {@code amazon:inspector:sbom_scanner:*} count properties and the scan {@code timestamp}) and an
 *   empty {@code vulnerabilities} array. Like AWS, the submitted {@code version} and {@code metadata} are not
 *   returned.</li>
 * </ul>
 * Per-component {@code messages} such as skipped-component notices are not modelled. The service keeps no state,
 * so there is nothing to persist or reset.
 */
@ApplicationScoped
public class InspectorScanService {
    static final String CYCLONE_DX_1_5 = "CYCLONE_DX_1_5";
    static final String INSPECTOR = "INSPECTOR";
    static final String INSPECTOR_ALT = "INSPECTOR_ALT";
    static final Set<String> OUTPUT_FORMATS = Set.of(CYCLONE_DX_1_5, INSPECTOR, INSPECTOR_ALT);
    static final int MAX_COMPONENTS = 5000;
    static final List<String> SEVERITIES = List.of("critical", "high", "medium", "low", "other");
    static final String SCANNER_NAME = "Amazon Inspector Scan SBOM API";
    static final String SCANNER_VERSION = "floci";
    static final String PROPERTY_PREFIX = "amazon:inspector:sbom_scanner:";
    static final List<String> COUNT_PROPERTIES = List.of("critical_vulnerabilities", "high_vulnerabilities",
            "medium_vulnerabilities", "low_vulnerabilities", "other_vulnerabilities", "malicious_packages");
    private static final String INVALID_SBOM = "Input SBOM failed validation: ";

    private final ObjectMapper objectMapper;

    @Inject
    public InspectorScanService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Validates a {@code ScanSbom} request and returns its report document, the value of the response's
     * {@code sbom} member.
     */
    public ObjectNode scanSbom(JsonNode request) {
        JsonNode sbom = request.get("sbom");
        if (sbom == null || sbom.isNull()) {
            throw validation("FIELD_VALIDATION_FAILED", "sbom", "sbom is required.");
        }
        if (!sbom.isObject()) {
            throw validation("CANNOT_PARSE", "sbom", "sbom must be a CycloneDX 1.5 JSON document.");
        }
        String outputFormat = outputFormat(request.get("outputFormat"));

        JsonNode bomFormat = sbom.get("bomFormat");
        if (bomFormat == null || !bomFormat.isTextual() || !"CycloneDX".equals(bomFormat.asText())) {
            throw validation("UNSUPPORTED_SBOM_TYPE", "sbom", INVALID_SBOM + "Invalid value for \"bomFormat\"");
        }
        JsonNode components = sbom.get("components");
        if (components != null && components.isArray() && components.size() > MAX_COMPONENTS) {
            throw validation("FIELD_VALIDATION_FAILED", "sbom",
                    INVALID_SBOM + "Max number of components exceeded (" + MAX_COMPONENTS + ")");
        }

        if (CYCLONE_DX_1_5.equals(outputFormat)) {
            return cycloneDxReport(components);
        }
        return inspectorReport();
    }

    private ObjectNode cycloneDxReport(JsonNode components) {
        ObjectNode report = objectMapper.createObjectNode();
        report.put("bomFormat", "CycloneDX");
        report.put("specVersion", "1.5");
        report.put("serialNumber", "urn:uuid:" + UUID.randomUUID());
        ObjectNode metadata = report.putObject("metadata");
        metadata.putObject("tools").putArray("services").addObject()
                .put("name", SCANNER_NAME)
                .put("version", SCANNER_VERSION);
        ArrayNode properties = metadata.putArray("properties");
        for (String property : COUNT_PROPERTIES) {
            properties.addObject().put("name", PROPERTY_PREFIX + property).put("value", "0");
        }
        metadata.put("timestamp", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString());
        if (components != null && components.isArray()) {
            report.set("components", components.deepCopy());
        } else {
            report.putArray("components");
        }
        report.putArray("vulnerabilities");
        return report;
    }

    private ObjectNode inspectorReport() {
        ObjectNode report = objectMapper.createObjectNode();
        report.putArray("messages");
        report.putArray("vulnerabilities");
        ObjectNode counts = report.putObject("vulnerability_count");
        for (String severity : SEVERITIES) {
            counts.put(severity, 0);
        }
        return report;
    }

    private String outputFormat(JsonNode value) {
        if (value == null || value.isNull()) {
            return INSPECTOR;
        }
        String format = value.asText();
        if (!value.isTextual() || !OUTPUT_FORMATS.contains(format)) {
            throw validation("FIELD_VALIDATION_FAILED", "outputFormat",
                    "outputFormat must be one of CYCLONE_DX_1_5, INSPECTOR, INSPECTOR_ALT.");
        }
        return format;
    }

    private static AwsException validation(String reason, String field, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        data.put("fields", List.of(Map.of("name", field, "message", message)));
        return new AwsException("ValidationException", message, 400, data);
    }
}
