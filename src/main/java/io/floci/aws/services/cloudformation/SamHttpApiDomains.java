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
 * The {@code Domain} of the {@code AWS::Serverless::HttpApi} resources of a template: each domain name, its mappings to
 * the API and its Route 53 records. The rules are those of {@code apiv2_generator.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamHttpApiDomains {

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
    SamHttpApiDomains(ObjectMapper mapper, ObjectNode resources, UnaryOperator<JsonNode> parameters,
                      Function<JsonNode, String> hash) {
        this.mapper = mapper;
        this.resources = resources;
        this.parameters = parameters;
        this.hash = hash;
    }

    /**
     * Adds what the {@code Domain} of an API expands into.
     *
     * @param source the API as the template declares it
     * @return the logical ID of the domain name, or empty for an API without a {@code Domain}
     */
    Optional<String> expand(String apiId, String stageId, JsonNode source, JsonNode domain) {
        if (domain.isMissingNode() || domain.isNull()) {
            return Optional.empty();
        }
        if (!domain.hasNonNull("DomainName") || !domain.hasNonNull("CertificateArn")) {
            throw invalid(apiId, "Custom Domains only works if both DomainName and CertificateArn are provided.");
        }
        String domainId = "ApiGatewayDomainNameV2" + hash(domain.path("DomainName"));
        add(domainId, "AWS::ApiGatewayV2::DomainName", domainName(apiId, domain), source);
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
            addRecords(apiId, domainId, domain.path("DomainName"), route53, source);
        }
        return Optional.of(domainId);
    }

    private ObjectNode domainName(String apiId, JsonNode domain) {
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
        properties.putObject("Tags").put("httpapi:createdBy", "SAM");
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

    /** Adds the domain's alias records to the record set group that the template's APIs share for a hosted zone. */
    private void addRecords(String apiId, String domainId, JsonNode domainName, JsonNode route53, JsonNode source) {
        if (!route53.isObject()) {
            throw invalid(apiId, "Property 'Domain.Route53' should be a map.");
        }
        String zone = route53.hasNonNull("HostedZoneId") ? "HostedZoneId" : "HostedZoneName";
        if (!route53.hasNonNull(zone)) {
            throw invalid(apiId, "HostedZoneId or HostedZoneName is required to enable Route53 support on Custom "
                    + "Domains.");
        }
        String groupId = "RecordSetGroup" + hash(route53.path(zone));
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
            alias.putObject("HostedZoneId").putArray("Fn::GetAtt").add(domainId).add("RegionalHostedZoneId");
            alias.putObject("DNSName").putArray("Fn::GetAtt").add(domainId).add("RegionalDomainName");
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
