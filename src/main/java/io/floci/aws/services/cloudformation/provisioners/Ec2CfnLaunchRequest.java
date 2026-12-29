package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The RunInstances request that launches a stack's {@code AWS::EC2::Instance}, as EC2 takes it, so that the launch is
 * checked on what the same request made directly is, and takes from its launch template what that request takes
 * ({@link io.floci.aws.services.ec2.Ec2LaunchTemplateInputs#taken}).
 */
final class Ec2CfnLaunchRequest {

    /** The members the properties give, by the property. The others are given apart, or by a request of their own. */
    static final Map<String, String> MEMBERS = new TreeMap<>(Map.ofEntries(
            Map.entry("AdditionalInfo", "AdditionalInfo"),
            Map.entry("Affinity", "Placement.Affinity"),
            Map.entry("CpuOptions", "CpuOptions"),
            Map.entry("DisableApiTermination", "DisableApiTermination"),
            Map.entry("EbsOptimized", "EbsOptimized"),
            Map.entry("ElasticGpuSpecifications", "ElasticGpuSpecification"),
            Map.entry("ElasticInferenceAccelerators", "ElasticInferenceAccelerator"),
            Map.entry("EnclaveOptions", "EnclaveOptions"),
            Map.entry("HibernationOptions", "HibernationOptions"),
            Map.entry("HostId", "Placement.HostId"),
            Map.entry("HostResourceGroupArn", "Placement.HostResourceGroupArn"),
            Map.entry("ImageId", "ImageId"),
            Map.entry("InstanceInitiatedShutdownBehavior", "InstanceInitiatedShutdownBehavior"),
            Map.entry("InstanceType", "InstanceType"),
            Map.entry("Ipv6AddressCount", "Ipv6AddressCount"),
            Map.entry("Ipv6Addresses", "Ipv6Address"),
            Map.entry("KernelId", "KernelId"),
            Map.entry("KeyName", "KeyName"),
            Map.entry("LicenseSpecifications", "LicenseSpecification"),
            Map.entry("MetadataOptions", "MetadataOptions"),
            Map.entry("Monitoring", "Monitoring.Enabled"),
            Map.entry("PlacementGroupName", "Placement.GroupName"),
            Map.entry("PrivateDnsNameOptions", "PrivateDnsNameOptions"),
            Map.entry("PrivateIpAddress", "PrivateIpAddress"),
            Map.entry("RamdiskId", "RamdiskId"),
            Map.entry("SecurityGroupIds", "SecurityGroupId"),
            Map.entry("SecurityGroups", "SecurityGroup"),
            Map.entry("SubnetId", "SubnetId"),
            Map.entry("Tenancy", "Placement.Tenancy")));

    /** What the ID of a security group begins with, and the name of one can't: "Can't start with sg-." */
    private static final String GROUP_ID = "sg-";

    private Ec2CfnLaunchRequest() {
    }

    /**
     * The request for what {@code given} says of each property, a value that is not resolved left out. Its user data
     * and its credit option are not in it, as nothing that reads the request asks for them.
     *
     * @param template  the launch template with the version the launch takes as its latest one, or null for none: the
     *                  request names that version by its number, whatever {@code $Default} or {@code $Latest} becomes
     * @param zone      the Availability Zone the properties name, by its name or its ID, or null for none
     * @param tags      the tags the properties give the instance
     * @param onVolumes whether the volumes the launch makes get them too
     */
    static MultivaluedMap<String, String> of(Function<String, JsonNode> given, LaunchTemplate template, String zone,
                                             List<Tag> tags, boolean onVolumes) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle("MinCount", "1");
        request.putSingle("MaxCount", "1");
        MEMBERS.forEach((property, member) -> {
            JsonNode value = given.apply(property);
            if (gives(value)) {
                Ec2QueryForm.put(request, member, value);
            }
        });
        referencedGroupsById(request);
        JsonNode devices = given.apply("BlockDeviceMappings");
        if (gives(devices)) {
            Ec2QueryForm.put(request, "BlockDeviceMappings", devices(devices));
        }
        JsonNode interfaces = given.apply("NetworkInterfaces");
        if (gives(interfaces)) {
            Ec2QueryForm.put(request, "NetworkInterfaces", primaryFirst(interfaces));
        }
        JsonNode profile = given.apply("IamInstanceProfile");
        if (gives(profile)) {
            String named = JsonNodes.asText(profile);
            request.putSingle("IamInstanceProfile." + (AwsArnUtils.looksLikeArn(named) ? "Arn" : "Name"), named);
        }
        if (template != null) {
            request.putSingle("LaunchTemplate.LaunchTemplateId", template.getLaunchTemplateId());
            request.putSingle("LaunchTemplate.Version", template.getLatestVersionNumber());
        }
        if (zone != null) {
            request.putSingle("Placement.AvailabilityZone", zone);
        }
        Ec2QueryForm.tag(request, 1, "instance", tags);
        if (onVolumes) {
            Ec2QueryForm.tag(request, 2, "volume", tags);
        }
        return request;
    }

    /**
     * Gives by ID the groups of the instance's {@code SecurityGroups} that are references: "The list can contain both
     * the name of existing Amazon EC2 security groups or references to AWS::EC2::SecurityGroup resources created in
     * the template." A reference gives the group's ID, which no name begins like.
     */
    private static void referencedGroupsById(MultivaluedMap<String, String> request) {
        LaunchTemplateData groups = new LaunchTemplateData();
        groups.setSecurityGroupIds(taken(request, "SecurityGroupId"));
        groups.setSecurityGroups(taken(request, "SecurityGroup"));
        referencedGroupsById(groups);
        put(request, "SecurityGroupId", groups.getSecurityGroupIds());
        put(request, "SecurityGroup", groups.getSecurityGroups());
    }

    /** As {@link #referencedGroupsById(MultivaluedMap)}, those of a launch template of a stack. */
    static void referencedGroupsById(LaunchTemplateData data) {
        List<String> names = data.getSecurityGroups();
        data.setSecurityGroupIds(Stream.concat(data.getSecurityGroupIds().stream(),
                names.stream().filter(name -> name.startsWith(GROUP_ID))).distinct().toList());
        data.setSecurityGroups(names.stream().filter(name -> !name.startsWith(GROUP_ID)).distinct().toList());
    }

    private static List<String> taken(MultivaluedMap<String, String> request, String member) {
        List<String> values = new ArrayList<>();
        while (request.containsKey(member + "." + (values.size() + 1))) {
            values.add(request.getFirst(member + "." + (values.size() + 1)));
        }
        IntStream.rangeClosed(1, values.size()).forEach(number -> request.remove(member + "." + number));
        return values;
    }

    private static void put(MultivaluedMap<String, String> request, String member, List<String> values) {
        for (String value : values) {
            request.putSingle(member + "." + (values.indexOf(value) + 1), value);
        }
    }

    private static boolean gives(JsonNode value) {
        return value != null && !value.isNull() && !value.isMissingNode()
                && !(value.isString() && value.stringValue().isBlank());
    }

    /** CloudFormation has an empty map for the empty string with which EC2 suppresses a device. */
    private static ArrayNode devices(JsonNode mappings) {
        ArrayNode devices = JacksonConfig.jsonMapper().createArrayNode();
        for (JsonNode mapping : mappings) {
            if (mapping instanceof ObjectNode device && device.hasNonNull("NoDevice")) {
                devices.add(device.deepCopy().put("NoDevice", ""));
            } else {
                devices.add(mapping);
            }
        }
        return devices;
    }

    /** A launch reads its primary interface from the first one. */
    private static ArrayNode primaryFirst(JsonNode interfaces) {
        ArrayNode ordered = JacksonConfig.jsonMapper().createArrayNode();
        interfaces.valueStream().sorted(Comparator.comparing(each ->
                !"0".equals(JsonNodes.asText(each.path("DeviceIndex"))))).forEach(ordered::add);
        return ordered;
    }
}
