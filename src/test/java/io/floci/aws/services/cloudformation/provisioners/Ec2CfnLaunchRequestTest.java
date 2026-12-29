package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The RunInstances request a stack launches its instance with: each member under the name EC2 takes it by. */
class Ec2CfnLaunchRequestTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final JsonNode EC2 = VendoredResources.read("aws/stepfunctions-compute-shapes.json", "EC2's model",
            stream -> MAPPER.readTree(stream).path("services").path("ec2").path("shapes"));
    /** What a request gives apart: under a name that says how the instance names it, or resolved. */
    private static final Set<String> APART = Set.of("AvailabilityZone", "AvailabilityZoneId", "BlockDeviceMappings",
            "IamInstanceProfile", "LaunchTemplate", "NetworkInterfaces", "PropagateTagsToVolumeOnCreation", "Tags");
    /** What the request has no member for, or one nothing asks for. */
    private static final Set<String> NOT_GIVEN = Set.of("CreditSpecification", "SourceDestCheck", "SsmAssociations",
            "UserData", "Volumes");
    private static final Set<String> READ_ONLY = Set.of("InstanceId", "PrivateDnsName", "PrivateIp", "PublicDnsName",
            "PublicIp", "State", "VpcId");

    @Test
    void everyPropertyOfAnInstanceIsAccountedFor() {
        JsonNode properties = VendoredResources.read("aws/cfn-property-types.json", "CloudFormation's types",
                stream -> MAPPER.readTree(stream).path("shapes").path("AWS::EC2::Instance").path("members"));
        Set<String> accounted = new TreeSet<>(Ec2CfnLaunchRequest.MEMBERS.keySet());
        List.of(APART, NOT_GIVEN, READ_ONLY).forEach(accounted::addAll);

        assertEquals(new TreeSet<>(properties.propertyNames()), accounted);
    }

    @Test
    void everyMemberHasTheNameEc2TakesItBy() {
        Map<String, String> request = request("""
                {"AdditionalInfo":"x","Affinity":"host","CpuOptions":{"CoreCount":2,"ThreadsPerCore":1},
                 "DisableApiTermination":true,"EbsOptimized":true,"ElasticGpuSpecifications":[{"Type":"eg1.medium"}],
                 "ElasticInferenceAccelerators":[{"Type":"eia1.medium","Count":1}],"EnclaveOptions":{"Enabled":false},
                 "HibernationOptions":{"Configured":false},"HostId":"h-1","HostResourceGroupArn":"arn:x",
                 "ImageId":"ami-1","InstanceInitiatedShutdownBehavior":"stop","InstanceType":"t3.micro",
                 "Ipv6AddressCount":1,"Ipv6Addresses":[{"Ipv6Address":"::1"}],"KernelId":"aki-1","KeyName":"key",
                 "LicenseSpecifications":[{"LicenseConfigurationArn":"arn:l"}],
                 "MetadataOptions":{"HttpTokens":"required","HttpEndpoint":"enabled"},"Monitoring":true,
                 "PlacementGroupName":"group","PrivateDnsNameOptions":{"HostnameType":"ip-name"},
                 "PrivateIpAddress":"10.0.0.4","RamdiskId":"ari-1","SecurityGroupIds":["sg-1","sg-2"],
                 "SecurityGroups":["named"],"SubnetId":"subnet-1","Tenancy":"default",
                 "BlockDeviceMappings":[{"DeviceName":"/dev/sda1","Ebs":{"SnapshotId":"snap-1","VolumeSize":8}},
                   {"DeviceName":"/dev/sdb","NoDevice":{}},{"DeviceName":"/dev/sdc","VirtualName":"ephemeral0"}],
                 "NetworkInterfaces":[{"DeviceIndex":1,"SubnetId":"subnet-2"},{"DeviceIndex":"0",
                   "NetworkInterfaceId":"eni-1","AssociatePublicIpAddress":true,"GroupSet":["sg-3"],
                   "PrivateIpAddresses":[{"PrivateIpAddress":"10.0.0.5","Primary":true}],
                   "Ipv6Addresses":[{"Ipv6Address":"::2"}]}],
                 "IamInstanceProfile":"profile"}
                """, List.of(new Tag("team", "red")));

        request.keySet().forEach(Ec2CfnLaunchRequestTest::assertEc2Takes);
        Set<String> members = new HashSet<>();
        Ec2CfnLaunchRequest.MEMBERS.values().stream().filter(member -> request.keySet().stream()
                .anyMatch(name -> name.equals(member) || name.startsWith(member + "."))).forEach(members::add);
        assertEquals(new HashSet<>(Ec2CfnLaunchRequest.MEMBERS.values()), members);
        // The primary interface comes first, where a launch reads it.
        assertEquals("eni-1", request.get("NetworkInterface.1.NetworkInterfaceId"));
        assertEquals("sg-3", request.get("NetworkInterface.1.SecurityGroupId.1"));
        assertEquals("subnet-2", request.get("NetworkInterface.2.SubnetId"));
        assertEquals("", request.get("BlockDeviceMapping.2.NoDevice"));
        assertEquals("snap-1", request.get("BlockDeviceMapping.1.Ebs.SnapshotId"));
        assertEquals("profile", request.get("IamInstanceProfile.Name"));
        assertEquals("instance", request.get("TagSpecification.1.ResourceType"));
        assertEquals("red", request.get("TagSpecification.1.Tag.1.Value"));
        assertEquals("volume", request.get("TagSpecification.2.ResourceType"));
        assertEquals("red", request.get("TagSpecification.2.Tag.1.Value"));
        assertEquals("us-east-1b", request.get("Placement.AvailabilityZone"));
        assertEquals("lt-1", request.get("LaunchTemplate.LaunchTemplateId"));
        assertEquals("7", request.get("LaunchTemplate.Version"));
    }

    @Test
    void whatAnInstanceDoesNotSayIsNotInItsRequest() {
        assertEquals(new TreeMap<>(Map.of("MinCount", "1", "MaxCount", "1", "LaunchTemplate.LaunchTemplateId", "lt-1",
                "LaunchTemplate.Version", "7", "Placement.AvailabilityZone", "us-east-1b",
                "IamInstanceProfile.Arn", "arn:aws:iam::000000000000:instance-profile/p")), request("""
                {"ImageId":"","KeyName":null,"SecurityGroupIds":[],"UserData":"c2VjcmV0",
                 "IamInstanceProfile":"arn:aws:iam::000000000000:instance-profile/p"}
                """, List.of()));
    }

    /** A reference among the {@code SecurityGroups} gives an ID, which no name begins like. */
    @Test
    void aGroupGivenByAReferenceGoesWithThoseGivenById() {
        Map<String, String> request = request("""
                {"SecurityGroupIds":["sg-1","sg-2"],"SecurityGroups":["web","sg-3","sg-1","db"]}
                """, List.of());

        assertEquals(Map.of("SecurityGroupId.1", "sg-1", "SecurityGroupId.2", "sg-2", "SecurityGroupId.3", "sg-3",
                "SecurityGroup.1", "web", "SecurityGroup.2", "db"), request.entrySet().stream()
                .filter(member -> member.getKey().startsWith("SecurityGroup"))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    private static Map<String, String> request(String properties, List<Tag> tags) {
        LaunchTemplate template = new LaunchTemplate();
        template.setLaunchTemplateId("lt-1");
        template.setDefaultVersionNumber("1");
        template.setLatestVersionNumber("7");
        return new TreeMap<>(SentRequest.form(Ec2CfnLaunchRequest.of(MAPPER.readTree(properties)::get, template,
                "us-east-1b", tags, true)).form());
    }

    /** Whether {@code name} is a path through the members of RunInstances, each as EC2's model spells it on the wire. */
    private static void assertEc2Takes(String name) {
        JsonNode shape = EC2.path("RunInstancesRequest");
        for (String part : name.split("\\.")) {
            if ("list".equals(shape.path("type").stringValue(""))) {
                assertNotNull(Integer.valueOf(part), name);
                shape = EC2.path(shape.path("member").path("shape").stringValue(""));
                continue;
            }
            String next = shape.path("members").properties().stream().filter(member -> part.equals(wireName(member)))
                    .map(member -> member.getValue().path("shape").stringValue("")).findFirst().orElse(null);
            assertNotNull(next, name + ": EC2 has no " + part);
            shape = EC2.path(next);
        }
    }

    private static String wireName(Map.Entry<String, JsonNode> member) {
        String located = member.getValue().path("locationName").stringValue(member.getKey());
        return member.getValue().path("queryName").stringValue(
                Character.toUpperCase(located.charAt(0)) + located.substring(1));
    }
}
