package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The placement settings of an {@code AWS::EC2::Instance} through the AWS SDK: a create places the
 * instance in the zone the {@code AvailabilityZoneId} names and gives its primary interface the IPv6
 * addresses, a change to the id replaces the instance, and a subnet with no IPv6 block fails the stack
 * and removes the instance it launched. The placement group, CPU and hibernation options are recorded on
 * the instance, a change replaces it, and a group that does not exist fails the stack before a launch.
 */
@QuarkusTest
class CloudFormationEc2InstancePlacementIntegrationTest {

    private static final Region REGION = Region.of("ap-southeast-2");

    private final String stackName = "cfn-ec2-place-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private String placementGroup;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", REGION);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", REGION);
    }

    @AfterEach
    void cleanUp() {
        try {
            CfnStackWaits.deleteStack(cfn, stackName);
            if (placementGroup != null) {
                ec2.deletePlacementGroup(request -> request.groupName(placementGroup));
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void theAvailabilityZoneIdPlacesTheInstanceAndAChangeReplacesIt() {
        String zoneB = AvailabilityZoneIds.forIndex(REGION.id(), 2);
        String zoneA = AvailabilityZoneIds.forIndex(REGION.id(), 1);

        Stack created = CfnStackWaits.createStack(cfn, stackName, zoneTemplate(zoneB), "CREATE_COMPLETE");
        String first = CfnStackWaits.output(created, "InstanceId");

        assertEquals("ap-southeast-2b", describe(first).placement().availabilityZone());

        Stack updated = CfnStackWaits.updateStack(cfn, stackName, zoneTemplate(zoneA), "UPDATE_COMPLETE");
        String second = CfnStackWaits.output(updated, "InstanceId");

        assertNotEquals(first, second, "AvailabilityZoneId is createOnly, so a change replaces the instance");
        assertEquals("ap-southeast-2a", describe(second).placement().availabilityZone());
        assertTrue(Set.of("shutting-down", "terminated").contains(describe(first).state().nameAsString()),
                describe(first).state().nameAsString());
    }

    @Test
    void theIpv6AddressCountGivesThePrimaryInterfaceItsAddresses() {
        Stack created = CfnStackWaits.createStack(cfn, stackName, ipv6Template("2"), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(created, "InstanceId");

        InstanceNetworkInterface primary = describe(id).networkInterfaces().getFirst();

        assertEquals(2, primary.ipv6Addresses().size(), primary.ipv6Addresses().toString());
    }

    @Test
    void aSubnetWithNoIpv6BlockFailsTheStackAndRemovesTheInstance() {
        String marker = UUID.randomUUID().toString();
        String template = """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                  "ImageId": "ami-12345678", "InstanceType": "t3.micro", "Ipv6AddressCount": 1,
                  "Tags": [{"Key": "placement-test", "Value": "%s"}]}}}}
                """.formatted(marker);

        CfnStackWaits.createStack(cfn, stackName, template, "ROLLBACK_COMPLETE");

        List<Instance> launched = ec2.describeInstances(request -> request.filters(
                filter -> filter.name("tag:placement-test").values(marker)))
                .reservations().stream().flatMap(reservation -> reservation.instances().stream()).toList();
        assertEquals(1, launched.size());
        assertTrue(Set.of("shutting-down", "terminated").contains(launched.getFirst().state().nameAsString()),
                launched.getFirst().state().nameAsString());
    }

    @Test
    void thePlacementGroupAndLaunchOptionsAreAppliedAndAChangeReplacesTheInstance() {
        placementGroup = "cfn-pg-" + UUID.randomUUID();
        ec2.createPlacementGroup(request -> request.groupName(placementGroup).strategy("cluster"));

        Stack created = CfnStackWaits.createStack(cfn, stackName, launchSettingsTemplate(placementGroup, 2),
                "CREATE_COMPLETE");
        String first = CfnStackWaits.output(created, "InstanceId");

        Instance launched = describe(first);
        assertEquals(placementGroup, launched.placement().groupName());
        assertEquals(2, launched.cpuOptions().coreCount());
        assertEquals(1, launched.cpuOptions().threadsPerCore());
        assertTrue(launched.hibernationOptions().configured());

        Stack updated = CfnStackWaits.updateStack(cfn, stackName, launchSettingsTemplate(placementGroup, 4),
                "UPDATE_COMPLETE");
        String second = CfnStackWaits.output(updated, "InstanceId");

        assertNotEquals(first, second, "CpuOptions is createOnly, so a change replaces the instance");
        assertEquals(4, describe(second).cpuOptions().coreCount());
        assertEquals(placementGroup, describe(second).placement().groupName());
    }

    @Test
    void aPlacementGroupThatDoesNotExistFailsTheStackBeforeAnythingLaunches() {
        String marker = UUID.randomUUID().toString();
        String template = """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                  "ImageId": "ami-12345678", "InstanceType": "t3.micro",
                  "PlacementGroupName": "cfn-pg-missing-%s",
                  "Tags": [{"Key": "placement-test", "Value": "%s"}]}}}}
                """.formatted(marker, marker);

        CfnStackWaits.createStack(cfn, stackName, template, "ROLLBACK_COMPLETE");

        List<Instance> launched = ec2.describeInstances(request -> request.filters(
                filter -> filter.name("tag:placement-test").values(marker)))
                .reservations().stream().flatMap(reservation -> reservation.instances().stream()).toList();
        assertEquals(0, launched.size(), launched.toString());
    }

    private Instance describe(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId))
                .reservations().getFirst().instances().getFirst();
    }

    private static String launchSettingsTemplate(String group, int cores) {
        return """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                  "ImageId": "ami-12345678", "InstanceType": "t3.micro", "PlacementGroupName": "%s",
                  "CpuOptions": {"CoreCount": %d, "ThreadsPerCore": 1},
                  "HibernationOptions": {"Configured": true}}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """.formatted(group, cores);
    }

    private static String zoneTemplate(String zoneId) {
        return """
                {"Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                  "ImageId": "ami-12345678", "InstanceType": "t3.micro", "AvailabilityZoneId": "%s"}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """.formatted(zoneId);
    }

    private static String ipv6Template(String count) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.231.0.0/16"}},
                  "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "AmazonProvidedIpv6CidrBlock": true}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "DependsOn": "Ipv6", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.231.1.0/24",
                    "Ipv6CidrBlock": {"Fn::Select": [0, {"Fn::Cidr": [
                      {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 4, "64"]}]}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "ImageId": "ami-12345678", "InstanceType": "t3.micro", "SubnetId": {"Ref": "Subnet"},
                    "Ipv6AddressCount": %s}}},
                 "Outputs": {"InstanceId": {"Value": {"Ref": "Server"}}}}
                """.formatted(count);
    }
}
