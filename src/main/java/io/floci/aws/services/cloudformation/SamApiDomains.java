package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The {@code Domain} of the {@code AWS::Serverless::HttpApi}, {@code AWS::Serverless::WebSocketApi} and
 * {@code AWS::Serverless::Api} resources of a template: each domain name, its mappings to the API and its Route 53
 * records. The rules are those of {@code apiv2_generator.py} and {@code api_generator.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamApiDomains {

    private static final Set<String> MUTUAL_TLS_PROPERTIES = Set.of("TruststoreUri", "TruststoreVersion");
    private static final Pattern BASE_PATH = Pattern.compile("[0-9a-zA-Z/_-]*");

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final UnaryOperator<JsonNode> parameters;
    private final Function<JsonNode, String> hash;

    /**
     * @param parameters replaces the references to template parameters in a node, as SAM does before it reads one
     * @param hash       the hash SAM makes of a node that is no string
     */
    SamApiDomains(ObjectMapper mapper, ObjectNode resources, UnaryOperator<JsonNode> parameters,
                      Function<JsonNode, String> hash) {
        this.mapper = mapper;
        this.resources = resources;
        this.parameters = parameters;
        this.hash = hash;
    }

    /**
     * Adds what the {@code Domain} of an HTTP API expands into.
     *
     * @param source the API as the template declares it
     * @return the logical ID of the domain name, or empty for an API without a {@code Domain}
     */
    Optional<String> expandHttpApi(String apiId, String stageId, JsonNode source, JsonNode domain) {
        return expandV2(apiId, stageId, source, domain, mapper.createObjectNode().put("httpapi:createdBy", "SAM"));
    }

    /** Adds what the {@code Domain} of a WebSocket API expands into: no mutual TLS, and the tags of the stage. */
    Optional<String> expandWebSocketApi(String apiId, String stageId, JsonNode source, JsonNode domain) {
        for (String setting : List.of("MutualTlsAuthentication", "OwnershipVerificationCertificateArn")) {
            if (SamTransformProcessor.isTruthy(domain.path(setting))) {
                throw invalid(apiId, "Mutual TLS domain name association is not supported for Websocket APIs.");
            }
        }
        return expandV2(apiId, stageId, source, domain,
                resources.path(stageId).path("Properties").path("Tags").deepCopy());
    }

    private Optional<String> expandV2(String apiId, String stageId, JsonNode source, JsonNode domain,
                                      JsonNode tags) {
        if (domain.isMissingNode() || domain.isNull()) {
            return Optional.empty();
        }
        if (!domain.hasNonNull("DomainName") || !domain.hasNonNull("CertificateArn")) {
            throw invalid(apiId, "Custom Domains only works if both DomainName and CertificateArn are provided.");
        }
        String domainId = "ApiGatewayDomainNameV2" + hash(domain.path("DomainName"));
        add(domainId, "AWS::ApiGatewayV2::DomainName", domainName(apiId, domain, tags), source);
        for (String basePath : basePaths(apiId, parameters.apply(domain.path("BasePath")))) {
            ObjectNode mapping = mapper.createObjectNode();
            mapping.set("DomainName", reference(domainId));
            mapping.set("ApiId", reference(apiId));
            mapping.set("Stage", reference(stageId));
            String key = basePath.replaceAll("^/+|/+$", "");
            if (!key.isEmpty()) {
                mapping.put("ApiMappingKey", key);
            }
            add(SamTransformProcessor.uniqueId(apiId + basePath.replaceAll("[-_/]", "") + "ApiMapping", resources),
                    "AWS::ApiGatewayV2::ApiMapping", mapping, source);
        }
        JsonNode route53 = domain.path("Route53");
        if (!route53.isMissingNode() && !route53.isNull()) {
            addRecords(apiId, domain.path("DomainName"), route53, false, regionalTarget(domainId), source);
        }
        return Optional.of(domainId);
    }

    /** Adds what the {@code Domain} of a REST API expands into, as {@link #expandHttpApi} does for an HTTP API. */
    Optional<String> expandRestApi(String apiId, String stageId, JsonNode source, JsonNode domain) {
        if (domain.isMissingNode() || domain.isNull()) {
            return Optional.empty();
        }
        if (!domain.isObject()) {
            throw invalid(apiId, "Property 'Domain' should be a map.");
        }
        for (String required : List.of("DomainName", "CertificateArn")) {
            if (!domain.hasNonNull(required)) {
                throw invalid(apiId, "Property 'Domain." + required + "' is required.");
            }
        }
        JsonNode declaredEndpoint = parameters.apply(domain.path("EndpointConfiguration"));
        String endpoint = declaredEndpoint.isMissingNode() || declaredEndpoint.isNull() ? "REGIONAL"
                : JsonNodes.asText(declaredEndpoint, "");
        String domainId = "ApiGatewayDomainName" + hash(domain.path("DomainName"));
        add(domainId, "AWS::ApiGateway::DomainName", restDomainName(apiId, endpoint, domain), source);

        JsonNode normalize = parameters.apply(domain.path("NormalizeBasePath"));
        boolean normalized = normalize.isMissingNode() || SamTransformProcessor.isTruthy(normalize);
        for (String basePath : restBasePaths(apiId, parameters.apply(domain.path("BasePath")))) {
            ObjectNode mapping = mapper.createObjectNode();
            mapping.set("DomainName", reference(domainId));
            mapping.set("RestApiId", reference(apiId));
            mapping.set("Stage", reference(stageId));
            String alphanumeric = basePath.replaceAll("[^\\p{L}\\p{N}]", "");
            String mapped = normalized ? alphanumeric : basePath;
            if (!mapped.isEmpty()) {
                mapping.put("BasePath", mapped);
            }
            add(SamTransformProcessor.uniqueId(apiId + alphanumeric + "BasePathMapping", resources),
                    "AWS::ApiGateway::BasePathMapping", mapping, source);
        }
        JsonNode route53 = domain.path("Route53");
        if (!route53.isMissingNode() && !route53.isNull()) {
            JsonNode separate = parameters.apply(route53.path("SeparateRecordSetGroup"));
            if (SamTransformProcessor.isTruthy(separate) && !separate.isBoolean()) {
                throw invalid(apiId, "Property 'Domain.Route53.SeparateRecordSetGroup' should be a boolean.");
            }
            addRecords(apiId, domain.path("DomainName"), route53, SamTransformProcessor.isTruthy(separate),
                    "EDGE".equals(endpoint) ? edgeTarget(domainId, route53) : regionalTarget(domainId), source);
        }
        return Optional.of(domainId);
    }

    private ObjectNode restDomainName(String apiId, String endpoint, JsonNode domain) {
        ObjectNode properties = mapper.createObjectNode();
        properties.set("DomainName", domain.path("DomainName").deepCopy());
        switch (endpoint) {
            case "EDGE" -> properties.set("CertificateArn", domain.path("CertificateArn").deepCopy());
            case "REGIONAL" -> properties.set("RegionalCertificateArn", domain.path("CertificateArn").deepCopy());
            case "PRIVATE" -> throw invalid(apiId, "EndpointConfiguration PRIVATE for Custom Domains is not "
                    + "supported.");
            default -> throw invalid(apiId, "EndpointConfiguration for Custom Domains must be one of ['EDGE', "
                    + "'REGIONAL', 'PRIVATE'].");
        }
        ObjectNode configuration = properties.putObject("EndpointConfiguration");
        configuration.putArray("Types").add(endpoint);
        if (SamTransformProcessor.isTruthy(domain.path("IpAddressType"))) {
            configuration.set("IpAddressType", domain.path("IpAddressType").deepCopy());
        }
        if (SamTransformProcessor.isTruthy(domain.path("Policy"))) {
            throw invalid(apiId, "Policy for Custom Domains works only with EndpointConfiguration PRIVATE.");
        }
        for (String setting : List.of("SecurityPolicy", "EndpointAccessMode", "OwnershipVerificationCertificateArn")) {
            if (SamTransformProcessor.isTruthy(domain.path(setting))) {
                properties.set(setting, domain.path(setting).deepCopy());
            }
        }
        JsonNode mutualTls = domain.path("MutualTlsAuthentication");
        if (SamTransformProcessor.isTruthy(mutualTls)) {
            if (!mutualTls.isObject()) {
                throw invalid(apiId, "Property 'Domain.MutualTlsAuthentication' should be a map.");
            }
            if (!MUTUAL_TLS_PROPERTIES.containsAll(mutualTls.propertyNames())) {
                throw invalid(apiId, "Available Domain.MutualTlsAuthentication fields are ['TruststoreUri', "
                        + "'TruststoreVersion'].");
            }
            properties.set("MutualTlsAuthentication", mutualTls.deepCopy());
        }
        return properties;
    }

    private static List<String> restBasePaths(String apiId, JsonNode value) {
        if (!SamTransformProcessor.isTruthy(value) || !value.isString() && !value.isArray()) {
            return List.of("");
        }
        List<String> paths = new ArrayList<>();
        for (JsonNode path : value.isArray() ? value : List.of(value)) {
            if (!path.isString()) {
                throw invalid(apiId, "Property 'Domain.BasePath' should be a list of strings.");
            }
            paths.add(JsonNodes.asText(path));
        }
        return paths;
    }

    private ObjectNode domainName(String apiId, JsonNode domain, JsonNode tags) {
        ObjectNode properties = mapper.createObjectNode();
        properties.set("DomainName", domain.path("DomainName").deepCopy());
        ObjectNode configuration = properties.putArray("DomainNameConfigurations").addObject();
        configuration.set("CertificateArn", domain.path("CertificateArn").deepCopy());
        JsonNode endpoint = parameters.apply(domain.path("EndpointConfiguration"));
        if (!endpoint.isMissingNode() && !endpoint.isNull() && !"REGIONAL".equals(JsonNodes.asText(endpoint))) {
            throw invalid(apiId, "EndpointConfiguration for Custom Domains must be one of ['REGIONAL'].");
        }
        configuration.put("EndpointType", "REGIONAL");
        for (String setting : List.of("OwnershipVerificationCertificateArn", "SecurityPolicy")) {
            if (SamTransformProcessor.isTruthy(domain.path(setting))) {
                configuration.set(setting, domain.path(setting).deepCopy());
            }
        }
        JsonNode mutualTls = domain.path("MutualTlsAuthentication");
        if (SamTransformProcessor.isTruthy(mutualTls)) {
            if (!mutualTls.isObject()) {
                throw invalid(apiId, "MutualTlsAuthentication must be a map with at least one of the following fields "
                        + "['TruststoreUri', 'TruststoreVersion'].");
            }
            Set<String> unknown = new TreeSet<>(mutualTls.propertyNames());
            unknown.removeAll(MUTUAL_TLS_PROPERTIES);
            if (!unknown.isEmpty()) {
                throw invalid(String.join(",", unknown), "Available MutualTlsAuthentication fields are "
                        + "['TruststoreUri', 'TruststoreVersion'].");
            }
            properties.set("MutualTlsAuthentication", mutualTls.deepCopy());
        }
        properties.set("Tags", tags);
        return properties;
    }

    /** The paths the API is mapped under, one empty path for the domain's root when there is no {@code BasePath}. */
    private static List<String> basePaths(String apiId, JsonNode value) {
        if (!SamTransformProcessor.isTruthy(value) || !value.isString() && !value.isArray()) {
            return List.of("");
        }
        List<String> paths = new ArrayList<>();
        for (JsonNode path : value.isArray() ? value : List.of(value)) {
            if (!path.isString()) {
                throw invalid(apiId, "Basepath must be a string.");
            }
            if (!BASE_PATH.matcher(JsonNodes.asText(path)).matches()) {
                throw invalid(apiId, "Invalid Basepath name provided.");
            }
            paths.add(JsonNodes.asText(path));
        }
        return paths;
    }

    private ObjectNode regionalTarget(String domainId) {
        ObjectNode target = mapper.createObjectNode();
        target.putObject("HostedZoneId").putArray("Fn::GetAtt").add(domainId).add("RegionalHostedZoneId");
        target.putObject("DNSName").putArray("Fn::GetAtt").add(domainId).add("RegionalDomainName");
        return target;
    }

    private ObjectNode edgeTarget(String domainId, JsonNode route53) {
        ObjectNode target = mapper.createObjectNode();
        // SAM writes the ID of CloudFront's hosted zone, which is what the attribute holds.
        target.putObject("HostedZoneId").putArray("Fn::GetAtt").add(domainId).add("DistributionHostedZoneId");
        if (route53.hasNonNull("DistributionDomainName")) {
            target.set("DNSName", route53.path("DistributionDomainName").deepCopy());
        } else {
            target.putObject("DNSName").putArray("Fn::GetAtt").add(domainId).add("DistributionDomainName");
        }
        return target;
    }

    /**
     * Adds the domain's alias records to the record set group that the template's APIs share for a hosted zone, or to
     * a {@code separate} one.
     */
    private void addRecords(String apiId, JsonNode domainName, JsonNode route53, boolean separate, ObjectNode target,
                            JsonNode source) {
        if (!route53.isObject()) {
            throw invalid(apiId, "Property 'Domain.Route53' should be a map.");
        }
        String zone = route53.hasNonNull("HostedZoneId") ? "HostedZoneId" : "HostedZoneName";
        if (!route53.hasNonNull(zone)) {
            throw invalid(apiId, "HostedZoneId or HostedZoneName is required to enable Route53 support on Custom "
                    + "Domains.");
        }
        String groupId = "RecordSetGroup" + hash(separate
                ? mapper.createArrayNode().add(route53.path(zone)).add(domainName) : route53.path(zone));
        if (!resources.has(groupId)) {
            ObjectNode group = mapper.createObjectNode();
            group.set(zone, route53.path(zone).deepCopy());
            group.putArray("RecordSets");
            add(groupId, "AWS::Route53::RecordSetGroup", group, source);
        }
        if (!(resources.path(groupId).path("Properties").path("RecordSets") instanceof ArrayNode records)) {
            throw invalid(apiId, "The template already has a resource called '" + groupId + "'.");
        }
        JsonNode ipv6 = parameters.apply(route53.path("IpV6"));
        for (String type : ipv6.isBoolean() && ipv6.booleanValue() ? List.of("A", "AAAA") : List.of("A")) {
            ObjectNode entry = records.addObject();
            entry.set("Name", domainName.deepCopy());
            entry.put("Type", type);
            ObjectNode alias = entry.putObject("AliasTarget");
            if (route53.hasNonNull("EvaluateTargetHealth")) {
                alias.set("EvaluateTargetHealth", route53.path("EvaluateTargetHealth").deepCopy());
            }
            alias.setAll(target.deepCopy());
            for (String routing : List.of("Region", "SetIdentifier")) {
                if (route53.hasNonNull(routing)) {
                    entry.set(routing, route53.path(routing).deepCopy());
                }
            }
        }
    }

    private void add(String logicalId, String type, ObjectNode properties, JsonNode source) {
        ObjectNode resource = mapper.createObjectNode().put("Type", type);
        resource.set("Properties", properties);
        SamTransformProcessor.passThrough(source, resource);
        resources.set(logicalId, resource);
    }

    /** The first ten hex digits of the SHA-1 of a value, which SAM ends the logical ID of its resource with. */
    private String hash(JsonNode value) {
        JsonNode resolved = parameters.apply(value);
        return resolved.isString() ? Digests.sha1Hex(JsonNodes.asText(resolved)).substring(0, 10)
                : hash.apply(resolved);
    }

    private ObjectNode reference(String logicalId) {
        return mapper.createObjectNode().put("Ref", logicalId);
    }

    private static AwsException invalid(String logicalId, String reason) {
        return SamTransformProcessor.invalidResource(logicalId, reason);
    }
}
