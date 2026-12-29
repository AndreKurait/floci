package io.floci.aws.services.transfer.model;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings of a server that Floci stores and returns and does nothing else with: Floci serves no SFTP, FTPS or
 * AS2 traffic, so a certificate, a banner or a workflow never takes effect. A member that is {@code null} was not
 * given. Each member is checked as the {@code CreateServer} and {@code UpdateServer} requests state it, and keeps
 * only the sub-members that request defines.
 */
@RegisterForReflection
public record ServerSettings(String certificate,
                             String ipAddressType,
                             String preAuthenticationLoginBanner,
                             String postAuthenticationLoginBanner,
                             Map<String, Object> protocolDetails,
                             Map<String, Object> s3StorageOptions,
                             List<String> structuredLogDestinations,
                             Map<String, Object> workflowDetails) {

    public static final ServerSettings NONE = new ServerSettings(null, null, null, null, null, null, null, null);

    private static final int MAX_CERTIFICATE = 1600;
    private static final int MAX_BANNER = 4096;
    private static final int MAX_PASSIVE_IP = 15;
    private static final List<String> DOMAINS = List.of("S3", "EFS");
    private static final List<String> PROTOCOLS = List.of("SFTP", "FTP", "FTPS", "AS2");
    private static final List<String> ENDPOINT_TYPES = List.of("PUBLIC", "VPC", "VPC_ENDPOINT");
    private static final List<String> IP_ADDRESS_TYPES = List.of("IPV4", "DUALSTACK");
    private static final List<String> SET_STAT_OPTIONS = List.of("DEFAULT", "ENABLE_NO_OP");
    private static final List<String> TLS_SESSION_RESUMPTION_MODES = List.of("DISABLED", "ENABLED", "ENFORCED");
    private static final List<String> AS2_TRANSPORTS = List.of("HTTP");
    private static final List<String> DIRECTORY_LISTING_OPTIMIZATIONS = List.of("ENABLED", "DISABLED");
    private static final List<String> WORKFLOW_EVENTS = List.of("OnUpload", "OnPartialUpload");

    public ServerSettings {
        requireLength("Certificate", certificate, MAX_CERTIFICATE);
        requireOneOf("IpAddressType", ipAddressType, IP_ADDRESS_TYPES);
        requireLength("PreAuthenticationLoginBanner", preAuthenticationLoginBanner, MAX_BANNER);
        requireLength("PostAuthenticationLoginBanner", postAuthenticationLoginBanner, MAX_BANNER);
        protocolDetails = checkedProtocolDetails(protocolDetails);
        s3StorageOptions = checkedS3StorageOptions(s3StorageOptions);
        structuredLogDestinations = checkedStructuredLogDestinations(structuredLogDestinations);
        workflowDetails = checkedWorkflowDetails(workflowDetails);
    }

    /** Refuses a value of what a server serves its files from and over that the API does not have; null is none. */
    public static void requireServed(String domain, List<String> protocols, String endpointType) {
        requireOneOf("Domain", domain, DOMAINS);
        if (protocols != null) {
            protocols.forEach(protocol -> requireOneOf("Protocols", protocol, PROTOCOLS));
        }
        requireOneOf("EndpointType", endpointType, ENDPOINT_TYPES);
    }

    /** The settings a request (or a template's properties, which name them alike) gives: none for what it omits. */
    public static ServerSettings of(JsonNode request) {
        if (request == null || !request.isObject()) {
            return NONE;
        }
        return new ServerSettings(text(request, "Certificate"), text(request, "IpAddressType"),
                text(request, "PreAuthenticationLoginBanner"), text(request, "PostAuthenticationLoginBanner"),
                object(request, "ProtocolDetails"), object(request, "S3StorageOptions"),
                strings(request, "StructuredLogDestinations"), object(request, "WorkflowDetails"));
    }

    /** These settings with each member {@code requested} gives in place of the one held, as an UpdateServer does. */
    public ServerSettings mergedWith(ServerSettings requested) {
        return new ServerSettings(
                requested.certificate != null ? requested.certificate : certificate,
                requested.ipAddressType != null ? requested.ipAddressType : ipAddressType,
                requested.preAuthenticationLoginBanner != null ? requested.preAuthenticationLoginBanner
                        : preAuthenticationLoginBanner,
                requested.postAuthenticationLoginBanner != null ? requested.postAuthenticationLoginBanner
                        : postAuthenticationLoginBanner,
                requested.protocolDetails != null ? requested.protocolDetails : protocolDetails,
                requested.s3StorageOptions != null ? requested.s3StorageOptions : s3StorageOptions,
                requested.structuredLogDestinations != null ? requested.structuredLogDestinations
                        : structuredLogDestinations,
                requested.workflowDetails != null ? requested.workflowDetails : workflowDetails);
    }

    /**
     * These settings as the update of a stack leaves them. AWS's handler sends an empty banner, list or workflow for
     * one that the template does not have, which takes it off the server, and nothing for the other settings, which
     * stay: translateToFirstUpdateRequest in
     * https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-transfer
     */
    public ServerSettings updatedByTemplate(ServerSettings template) {
        ServerSettings merged = mergedWith(template);
        return new ServerSettings(merged.certificate, merged.ipAddressType, template.preAuthenticationLoginBanner,
                template.postAuthenticationLoginBanner, merged.protocolDetails, merged.s3StorageOptions,
                template.structuredLogDestinations, template.workflowDetails);
    }

    private static String text(JsonNode request, String member) {
        JsonNode node = request.path(member);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw invalid(member + " must be a string.");
        }
        return node.asString();
    }

    private static Map<String, Object> object(JsonNode request, String member) {
        JsonNode node = request.path(member);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw invalid(member + " must be an object.");
        }
        return JacksonConfig.jsonMapper().convertValue(node, new TypeReference<Map<String, Object>>() {});
    }

    private static List<String> strings(JsonNode request, String member) {
        JsonNode node = request.path(member);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw invalid(member + " must be a list.");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw invalid(member + " must list strings.");
            }
            values.add(item.asString());
        }
        return values;
    }

    private static Map<String, Object> checkedProtocolDetails(Map<String, Object> given) {
        if (given == null) {
            return null;
        }
        Map<String, Object> kept = new LinkedHashMap<>();
        String passiveIp = memberText("ProtocolDetails.PassiveIp", given.get("PassiveIp"));
        requireLength("ProtocolDetails.PassiveIp", passiveIp, MAX_PASSIVE_IP);
        String setStatOption = memberText("ProtocolDetails.SetStatOption", given.get("SetStatOption"));
        requireOneOf("ProtocolDetails.SetStatOption", setStatOption, SET_STAT_OPTIONS);
        String tlsMode = memberText("ProtocolDetails.TlsSessionResumptionMode", given.get("TlsSessionResumptionMode"));
        requireOneOf("ProtocolDetails.TlsSessionResumptionMode", tlsMode, TLS_SESSION_RESUMPTION_MODES);
        List<String> transports = memberStrings("ProtocolDetails.As2Transports", given.get("As2Transports"));
        if (transports != null) {
            transports.forEach(transport -> requireOneOf("ProtocolDetails.As2Transports", transport, AS2_TRANSPORTS));
        }
        putIfPresent(kept, "PassiveIp", passiveIp);
        putIfPresent(kept, "TlsSessionResumptionMode", tlsMode);
        putIfPresent(kept, "SetStatOption", setStatOption);
        putIfPresent(kept, "As2Transports", transports);
        return kept;
    }

    private static Map<String, Object> checkedS3StorageOptions(Map<String, Object> given) {
        if (given == null) {
            return null;
        }
        Map<String, Object> kept = new LinkedHashMap<>();
        String optimization = memberText("S3StorageOptions.DirectoryListingOptimization",
                given.get("DirectoryListingOptimization"));
        requireOneOf("S3StorageOptions.DirectoryListingOptimization", optimization, DIRECTORY_LISTING_OPTIMIZATIONS);
        putIfPresent(kept, "DirectoryListingOptimization", optimization);
        return kept;
    }

    private static List<String> checkedStructuredLogDestinations(List<String> given) {
        if (given != null && given.size() > 1) {
            throw invalid("StructuredLogDestinations must list at most 1 destination.");
        }
        return given;
    }

    private static Map<String, Object> checkedWorkflowDetails(Map<String, Object> given) {
        if (given == null) {
            return null;
        }
        Map<String, Object> kept = new LinkedHashMap<>();
        for (String event : WORKFLOW_EVENTS) {
            Object workflows = given.get(event);
            if (workflows != null) {
                kept.put(event, checkedWorkflows("WorkflowDetails." + event, workflows));
            }
        }
        return kept;
    }

    private static List<Map<String, Object>> checkedWorkflows(String name, Object given) {
        if (!(given instanceof List<?> workflows)) {
            throw invalid(name + " must be a list.");
        }
        if (workflows.size() > 1) {
            throw invalid(name + " must list at most 1 workflow.");
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Object workflow : workflows) {
            if (!(workflow instanceof Map<?, ?> members)) {
                throw invalid(name + " must list objects.");
            }
            String workflowId = memberText(name + ".WorkflowId", members.get("WorkflowId"));
            String executionRole = memberText(name + ".ExecutionRole", members.get("ExecutionRole"));
            if (workflowId == null || executionRole == null) {
                throw invalid(name + " needs a WorkflowId and an ExecutionRole.");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("WorkflowId", workflowId);
            entry.put("ExecutionRole", executionRole);
            kept.add(entry);
        }
        return kept;
    }

    private static String memberText(String name, Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw invalid(name + " must be a string.");
        }
        return text;
    }

    private static List<String> memberStrings(String name, Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> items)) {
            throw invalid(name + " must be a list.");
        }
        List<String> strings = new ArrayList<>();
        for (Object item : items) {
            strings.add(memberText(name, item));
        }
        return strings;
    }

    private static void putIfPresent(Map<String, Object> members, String name, Object value) {
        if (value != null) {
            members.put(name, value);
        }
    }

    private static void requireLength(String name, String value, int max) {
        if (value != null && value.length() > max) {
            throw invalid(name + " must be at most " + max + " characters long.");
        }
    }

    private static void requireOneOf(String name, String value, List<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw invalid(name + " must be one of " + String.join(", ", allowed) + ".");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }
}
