package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.DomainEndpointOptions;
import io.floci.aws.services.opensearch.model.EbsOptions;
import io.floci.aws.services.opensearch.model.EncryptionAtRestOptions;
import io.floci.aws.services.opensearch.model.NodeToNodeEncryptionOptions;
import io.floci.aws.services.opensearch.model.OffPeakWindowOptions;
import io.floci.aws.services.opensearch.model.SoftwareUpdateOptions;
import io.floci.aws.services.opensearch.model.VpcOptions;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads what a request says of a domain. {@code CreateDomain}, {@code UpdateDomainConfig} and the properties of
 * {@code AWS::OpenSearchService::Domain} share the names and shapes of these members.
 */
public final class OpenSearchRequests {

    private static final int TAG_KEY_MAX_LENGTH = 128;
    private static final int TAG_VALUE_MAX_LENGTH = 256;

    private OpenSearchRequests() {
    }

    /** The optional configuration blocks of {@code request}; each one it leaves out is null. */
    public static OpenSearchService.DomainOptions domainOptions(JsonNode request) {
        return domainOptions(request, null);
    }

    /** As above, the endpoint options that {@code DomainEndpointOptions} leaves out as they are in {@code current}. */
    static OpenSearchService.DomainOptions domainOptions(JsonNode request, DomainEndpointOptions current) {
        return new OpenSearchService.DomainOptions(
                vpcOptions(request.path("VPCOptions")),
                advancedSecurityOptions(request.path("AdvancedSecurityOptions")),
                encryptionAtRestOptions(request.path("EncryptionAtRestOptions")),
                nodeToNodeEncryptionOptions(request.path("NodeToNodeEncryptionOptions")),
                domainEndpointOptions(request.path("DomainEndpointOptions"), current),
                advancedOptions(request.path("AdvancedOptions")),
                JsonNodes.asText(request.path("IPAddressType"), null),
                offPeakWindowOptions(request.path("OffPeakWindowOptions")),
                softwareUpdateOptions(request.path("SoftwareUpdateOptions")),
                OpenSearchSettings.of(request));
    }

    public static ClusterConfig clusterConfig(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        // Omitted fields stay null so the service only applies what the request supplied.
        ClusterConfig cc = new ClusterConfig();
        cc.setInstanceType(node.hasNonNull("InstanceType") ? JsonNodes.asText(node.get("InstanceType")) : null);
        cc.setInstanceCount(node.hasNonNull("InstanceCount") ? JsonNodes.asInt(node.get("InstanceCount"), 0) : null);
        cc.setDedicatedMasterEnabled(node.hasNonNull("DedicatedMasterEnabled")
                ? JsonNodes.asBoolean(node.get("DedicatedMasterEnabled"), false) : null);
        cc.setZoneAwarenessEnabled(node.hasNonNull("ZoneAwarenessEnabled")
                ? JsonNodes.asBoolean(node.get("ZoneAwarenessEnabled"), false) : null);
        JsonNode azCount = node.path("ZoneAwarenessConfig").path("AvailabilityZoneCount");
        cc.setAvailabilityZoneCount(azCount.isNumber() ? JsonNodes.asInt(azCount, 0) : null);
        cc.setDedicatedMasterType(node.hasNonNull("DedicatedMasterType") ? JsonNodes.asText(node.get("DedicatedMasterType")) : null);
        cc.setDedicatedMasterCount(node.hasNonNull("DedicatedMasterCount") ? JsonNodes.asInt(node.get("DedicatedMasterCount"), 0) : null);
        return cc;
    }

    public static EbsOptions ebsOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        // Omitted fields stay null so the service only applies what the request supplied.
        EbsOptions ebs = new EbsOptions();
        ebs.setEbsEnabled(node.hasNonNull("EBSEnabled") ? JsonNodes.asBoolean(node.get("EBSEnabled"), false) : null);
        ebs.setVolumeType(node.hasNonNull("VolumeType") ? JsonNodes.asText(node.get("VolumeType")) : null);
        ebs.setVolumeSize(node.hasNonNull("VolumeSize") ? JsonNodes.asInt(node.get("VolumeSize"), 0) : null);
        ebs.setIops(node.hasNonNull("Iops") ? JsonNodes.asInt(node.get("Iops"), 0) : null);
        ebs.setThroughput(node.hasNonNull("Throughput") ? JsonNodes.asInt(node.get("Throughput"), 0) : null);
        return ebs;
    }

    /** {@code AdvancedOptions} as given; null when the request leaves it out. */
    private static Map<String, String> advancedOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> options = new LinkedHashMap<>();
        node.properties().forEach(entry -> options.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return options;
    }

    private static OffPeakWindowOptions offPeakWindowOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode start = node.path("OffPeakWindow").path("WindowStartTime");
        return new OffPeakWindowOptions(
                node.hasNonNull("Enabled") ? JsonNodes.asBoolean(node.get("Enabled"), false) : null,
                start.path("Hours").isNumber() ? JsonNodes.asLong(start.get("Hours"), 0L) : null,
                start.path("Minutes").isNumber() ? JsonNodes.asLong(start.get("Minutes"), 0L) : null);
    }

    private static SoftwareUpdateOptions softwareUpdateOptions(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return new SoftwareUpdateOptions(node.hasNonNull("AutoSoftwareUpdateEnabled")
                ? JsonNodes.asBoolean(node.get("AutoSoftwareUpdateEnabled"), false) : null);
    }

    static VpcOptions vpcOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        VpcOptions opts = new VpcOptions();
        List<String> subnets = new ArrayList<>();
        node.path("SubnetIds").forEach(n -> subnets.add(JsonNodes.asText(n)));
        opts.setSubnetIds(subnets);
        List<String> sgs = new ArrayList<>();
        node.path("SecurityGroupIds").forEach(n -> sgs.add(JsonNodes.asText(n)));
        opts.setSecurityGroupIds(sgs);
        // AvailabilityZones / VPCId are AWS-derived in real life (placement
        // engine reads them from the subnets), but Terraform plans round-trip
        // whatever was last seen, so accept them on update too.
        List<String> azs = new ArrayList<>();
        node.path("AvailabilityZones").forEach(n -> azs.add(JsonNodes.asText(n)));
        opts.setAvailabilityZones(azs);
        if (node.hasNonNull("VPCId")) {
            opts.setVpcId(JsonNodes.asText(node.get("VPCId")));
        }
        return opts;
    }

    private static AdvancedSecurityOptions advancedSecurityOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        AdvancedSecurityOptions opts = new AdvancedSecurityOptions();
        if (node.hasNonNull("Enabled")) {
            opts.setEnabled(JsonNodes.asBoolean(node.get("Enabled"), false));
        }
        if (node.hasNonNull("InternalUserDatabaseEnabled")) {
            opts.setInternalUserDatabaseEnabled(JsonNodes.asBoolean(node.get("InternalUserDatabaseEnabled"), false));
        }
        if (node.hasNonNull("AnonymousAuthEnabled")) {
            opts.setAnonymousAuthEnabled(JsonNodes.asBoolean(node.get("AnonymousAuthEnabled"), false));
        }
        if (node.hasNonNull("AnonymousAuthDisableDate")) {
            opts.setAnonymousAuthDisableDate(JsonNodes.asText(node.get("AnonymousAuthDisableDate")));
        }
        JsonNode mu = node.path("MasterUserOptions");
        if (!mu.isMissingNode() && !mu.isNull()) {
            AdvancedSecurityOptions.MasterUserOptions m = new AdvancedSecurityOptions.MasterUserOptions();
            if (mu.hasNonNull("MasterUserName")) {
                m.setMasterUserName(JsonNodes.asText(mu.get("MasterUserName")));
            }
            if (mu.hasNonNull("MasterUserARN")) {
                m.setMasterUserArn(JsonNodes.asText(mu.get("MasterUserARN")));
            }
            if (mu.hasNonNull("MasterUserPassword")) {
                // Held only until the service hashes it; it is never stored or answered.
                m.setMasterUserPassword(JsonNodes.asText(mu.get("MasterUserPassword")));
            }
            opts.setMasterUserOptions(m);
        }
        return opts;
    }

    private static EncryptionAtRestOptions encryptionAtRestOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        EncryptionAtRestOptions opts = new EncryptionAtRestOptions();
        if (node.hasNonNull("Enabled")) {
            opts.setEnabled(JsonNodes.asBoolean(node.get("Enabled"), false));
        }
        if (node.hasNonNull("KmsKeyId")) {
            opts.setKmsKeyId(JsonNodes.asText(node.get("KmsKeyId")));
        }
        return opts;
    }

    private static NodeToNodeEncryptionOptions nodeToNodeEncryptionOptions(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        NodeToNodeEncryptionOptions opts = new NodeToNodeEncryptionOptions();
        if (node.hasNonNull("Enabled")) {
            opts.setEnabled(JsonNodes.asBoolean(node.get("Enabled"), false));
        }
        return opts;
    }

    private static DomainEndpointOptions domainEndpointOptions(JsonNode node, DomainEndpointOptions current) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        DomainEndpointOptions opts = new DomainEndpointOptions();
        if (current != null) {
            opts.setEnforceHttps(current.isEnforceHttps());
            opts.setTlsSecurityPolicy(current.getTlsSecurityPolicy());
            opts.setCustomEndpointEnabled(current.isCustomEndpointEnabled());
            opts.setCustomEndpoint(current.getCustomEndpoint());
            opts.setCustomEndpointCertificateArn(current.getCustomEndpointCertificateArn());
        }
        if (node.hasNonNull("EnforceHTTPS")) {
            opts.setEnforceHttps(JsonNodes.asBoolean(node.get("EnforceHTTPS"), false));
        }
        if (node.hasNonNull("TLSSecurityPolicy")) {
            opts.setTlsSecurityPolicy(JsonNodes.asText(node.get("TLSSecurityPolicy")));
        }
        if (node.hasNonNull("CustomEndpointEnabled")) {
            opts.setCustomEndpointEnabled(JsonNodes.asBoolean(node.get("CustomEndpointEnabled"), false));
        }
        if (node.hasNonNull("CustomEndpoint")) {
            opts.setCustomEndpoint(JsonNodes.asText(node.get("CustomEndpoint")));
        }
        if (node.hasNonNull("CustomEndpointCertificateArn")) {
            opts.setCustomEndpointCertificateArn(JsonNodes.asText(node.get("CustomEndpointCertificateArn")));
        }
        return opts;
    }

    /**
     * The tags a request carries, refused unless as the model has them: a list of structures, each with a {@code Key}
     * and a {@code Value} of text within their lengths. What the IAM check reads as tags is then what a domain gets.
     */
    public static Map<String, String> tags(JsonNode node) {
        Map<String, String> tags = new HashMap<>();
        if (node == null || node.isMissingNode() || node.isNull()) {
            return tags;
        }
        if (!node.isArray()) {
            throw new AwsException("ValidationException", "TagList must be a list of tags.", 400);
        }
        for (JsonNode tag : node) {
            JsonNode key = tag.path("Key");
            JsonNode value = tag.path("Value");
            if (!key.isString() || JsonNodes.asText(key).isEmpty() || JsonNodes.asText(key).length() > TAG_KEY_MAX_LENGTH
                    || !value.isString() || JsonNodes.asText(value).length() > TAG_VALUE_MAX_LENGTH) {
                throw new AwsException("ValidationException", "Each tag needs a Key of 1 to " + TAG_KEY_MAX_LENGTH
                        + " characters and a Value of up to " + TAG_VALUE_MAX_LENGTH + " characters.", 400);
            }
            tags.put(JsonNodes.asText(key), JsonNodes.asText(value));
        }
        return tags;
    }
}
