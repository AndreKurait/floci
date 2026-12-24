package io.floci.aws.services.cloudformation;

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
import software.amazon.awssdk.services.ec2.model.CustomerGateway;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Ec2InstanceConnectEndpoint;
import software.amazon.awssdk.services.ec2.model.PlacementGroup;
import software.amazon.awssdk.services.ec2.model.SubnetCidrReservation;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TransitGatewayPeeringAttachment;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Customer gateways, EC2 Instance Connect Endpoints, gateway peerings, placement groups and subnet CIDR reservations
 * through the AWS SDK.
 */
@QuarkusTest
class CloudFormationEc2TaggedResourceIntegrationTest {

    private static final String OLD = "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"},"
            + "{\"Key\":\"dropped\",\"Value\":\"x\"}]";
    private static final String NEW = "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";

    private final String suffix = UUID.randomUUID().toString();
    private final String stackName = "cfn-ec2-tagged-" + suffix;
    private CloudFormationClient cfn;
    private Ec2Client ec2;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        ec2.close();
        cfn.close();
    }

    @Test
    void aCustomerGatewayIsMadeTaggedReplacedAndRemovedWithTheStack() {
        String id = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, customerGateway("7", OLD, ""),
                "CREATE_COMPLETE"), "Id");
        CustomerGateway made = customerGateway(id);
        assertEquals("198.51.100.7", made.ipAddress());
        assertEquals("4200000001", made.bgpAsnExtended());
        assertEquals(suffix, made.deviceName());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(made.tags()));

        CfnStackWaits.updateStack(cfn, stackName, customerGateway("7", NEW, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(customerGateway(id).tags()));
        CfnStackWaits.updateStack(cfn, stackName, customerGateway("7", NEW, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new"), tags(customerGateway(id).tags()));

        String replacement = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                customerGateway("8", NEW, ""), "UPDATE_COMPLETE"), "Id");
        assertNotEquals(id, replacement);
        assertEquals("deleted", customerGateway(id).state());
        assertEquals("available", customerGateway(replacement).state());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals("deleted", customerGateway(replacement).state());
    }

    @Test
    void aConnectEndpointIsMadeTaggedReplacedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, connectEndpoint("SubnetA", OLD, ""),
                "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Id");
        Ec2InstanceConnectEndpoint made = endpoint(id);
        assertEquals(CfnStackWaits.output(stack, "SubnetA"), made.subnetId());
        assertEquals(List.of(CfnStackWaits.output(stack, "Group")), made.securityGroupIds());
        assertTrue(made.preserveClientIp());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(made.tags()));
        assertEquals(made.instanceConnectEndpointArn(), CfnStackWaits.output(stack, "Arn"));
        assertEquals(made.networkInterfaceIds().getFirst(), CfnStackWaits.output(stack, "Interface"));
        assertEquals(made.vpcId(), CfnStackWaits.output(stack, "VpcId"));

        CfnStackWaits.updateStack(cfn, stackName, connectEndpoint("SubnetB", NEW,
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, endpoint(id));
        CfnStackWaits.updateStack(cfn, stackName, connectEndpoint("SubnetA", NEW, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new"), tags(endpoint(id).tags()));

        String replacement = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                connectEndpoint("SubnetB", NEW, ""), "UPDATE_COMPLETE"), "Id");
        assertEquals(CfnStackWaits.output(stack, "SubnetB"), endpoint(replacement).subnetId());
        assertThrows(Ec2Exception.class, () -> endpoint(id));

        CfnStackWaits.deleteStack(cfn, stackName);
        assertThrows(Ec2Exception.class, () -> endpoint(replacement));
    }

    /** A changed description replaces it, and the new one has the range that the old one still has then. */
    @Test
    void aCidrReservationIsMadeTaggedReplacedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, cidrReservation("first", OLD, ""), "CREATE_COMPLETE");
        String subnet = CfnStackWaits.output(stack, "Subnet");
        SubnetCidrReservation made = onlyReservation(subnet);
        String id = made.subnetCidrReservationId();
        assertEquals(id, CfnStackWaits.output(stack, "Id"));
        assertEquals(id, CfnStackWaits.output(stack, "ReservationId"));
        assertEquals("arn:aws:ec2:us-east-1:" + made.ownerId() + ":subnet-cidr-reservation/" + id,
                CfnStackWaits.output(stack, "Arn"));
        assertEquals(made.ownerId(), CfnStackWaits.output(stack, "Owner"));
        assertEquals("10.94.1.64/28", made.cidr());
        assertEquals("explicit", made.reservationTypeAsString());
        assertEquals("first", made.description());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(made.tags()));

        CfnStackWaits.updateStack(cfn, stackName, cidrReservation("second", NEW,
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, onlyReservation(subnet));
        CfnStackWaits.updateStack(cfn, stackName, cidrReservation("first", NEW, ""), "UPDATE_COMPLETE");
        assertEquals(id, onlyReservation(subnet).subnetCidrReservationId());
        assertEquals(Map.of("stage", "new"), tags(onlyReservation(subnet).tags()));

        String replacement = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                cidrReservation("second", NEW, ""), "UPDATE_COMPLETE"), "Id");
        assertNotEquals(id, replacement);
        assertEquals(replacement, onlyReservation(subnet).subnetCidrReservationId());
        assertEquals("second", onlyReservation(subnet).description());
        CfnStackWaits.deleteStack(cfn, stackName);
        assertThrows(Ec2Exception.class, () -> onlyReservation(subnet));
    }

    /** Whether the peer accepts it is no part of the stack: AcceptTransitGatewayPeeringAttachment is another call. */
    @Test
    void aGatewayPeeringWaitsForItsPeerAndIsRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, gatewayPeering("us-west-2", OLD, ""),
                "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Id");
        TransitGatewayPeeringAttachment made = peering(id);
        assertEquals("pendingAcceptance", made.stateAsString());
        assertEquals("pendingAcceptance", CfnStackWaits.output(stack, "State"));
        assertEquals(CfnStackWaits.output(stack, "Gateway"), made.requesterTgwInfo().transitGatewayId());
        assertEquals("tgw-0123456789abcdef0", made.accepterTgwInfo().transitGatewayId());
        assertEquals("us-west-2", made.accepterTgwInfo().region());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(made.tags()));

        CfnStackWaits.updateStack(cfn, stackName, gatewayPeering("us-west-2", NEW,
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(made, peering(id));
        CfnStackWaits.updateStack(cfn, stackName, gatewayPeering("us-west-2", NEW, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new"), tags(peering(id).tags()));

        String replacement = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                gatewayPeering("eu-west-1", NEW, ""), "UPDATE_COMPLETE"), "Id");
        assertEquals("deleted", peering(id).stateAsString());
        assertEquals("eu-west-1", peering(replacement).accepterTgwInfo().region());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals("deleted", peering(replacement).stateAsString());
    }

    @Test
    void aPlacementGroupIsReplacedByEveryChangeUnlessItIsNamed() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, placementGroup(OLD), "CREATE_COMPLETE");
        String name = CfnStackWaits.output(stack, "Id");
        assertThat(name, startsWith(stackName + "-It-"));
        PlacementGroup made = placementGroups(name).getFirst();
        assertEquals("cluster", made.strategyAsString());
        assertEquals(made.groupId(), CfnStackWaits.output(stack, "GroupId"));
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(made.tags()));

        String spread = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                placementGroup("\"Strategy\":\"spread\""), "UPDATE_COMPLETE"), "Id");
        assertNotEquals(name, spread);
        assertEquals("rack", placementGroups(spread).getFirst().spreadLevelAsString());
        assertEquals(List.of(), placementGroups(name));

        String named = "\"GroupName\":\"" + suffix + "\",\"Strategy\":\"partition\",\"PartitionCount\":";
        assertEquals(suffix, CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                placementGroup(named + 2), "UPDATE_COMPLETE"), "Id"));
        CfnStackWaits.updateStack(cfn, stackName, placementGroup(named + 3), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString("custom-named"));
        assertEquals(2, placementGroups(suffix).getFirst().partitionCount());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertEquals(List.of(), placementGroups(suffix));
    }

    private String customerGateway(String host, String tags, String more) {
        return """
                {"Resources": {"It": {"Type": "AWS::EC2::CustomerGateway", "Properties": {"Type": "ipsec.1",
                  "IpAddress": "198.51.100.%s", "BgpAsnExtended": 4200000001, "DeviceName": "%s", %s}}%s},
                 "Outputs": {"Id": {"Value": {"Fn::GetAtt": ["It", "CustomerGatewayId"]}}}}"""
                .formatted(host, suffix, tags, more);
    }

    private static String connectEndpoint(String subnet, String tags, String more) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.6.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.6.1.0/24"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.6.2.0/24"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "endpoint"}},
                  "It": {"Type": "AWS::EC2::InstanceConnectEndpoint", "Properties": {"SubnetId": {"Ref": "%s"},
                    "SecurityGroupIds": [{"Fn::GetAtt": ["Group", "GroupId"]}], "PreserveClientIp": true, %s}}%s},
                 "Outputs": {
                  "Id": {"Value": {"Ref": "It"}},
                  "Arn": {"Value": {"Fn::GetAtt": ["It", "InstanceConnectEndpointArn"]}},
                  "Interface": {"Value": {"Fn::Select": [0, {"Fn::GetAtt": ["It", "NetworkInterfaceIds"]}]}},
                  "VpcId": {"Value": {"Fn::GetAtt": ["It", "VpcId"]}},
                  "Group": {"Value": {"Fn::GetAtt": ["Group", "GroupId"]}},
                  "SubnetA": {"Value": {"Ref": "SubnetA"}},
                  "SubnetB": {"Value": {"Ref": "SubnetB"}}}}""".formatted(subnet, tags, more);
    }

    private static String gatewayPeering(String peerRegion, String tags, String more) {
        return """
                {"Resources": {
                  "Gateway": {"Type": "AWS::EC2::TransitGateway"},
                  "It": {"Type": "AWS::EC2::TransitGatewayPeeringAttachment", "Properties": {
                    "TransitGatewayId": {"Ref": "Gateway"}, "PeerTransitGatewayId": "tgw-0123456789abcdef0",
                    "PeerAccountId": "111122223333", "PeerRegion": "%s", %s}}%s},
                 "Outputs": {"Id": {"Value": {"Ref": "It"}}, "Gateway": {"Value": {"Ref": "Gateway"}},
                   "State": {"Value": {"Fn::GetAtt": ["It", "State"]}}}}""".formatted(peerRegion, tags, more);
    }

    private static String cidrReservation(String description, String tags, String more) {
        return """
                {"Resources": {
                  "Net": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.94.0.0/16"}},
                  "Part": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Net"},
                    "CidrBlock": "10.94.1.0/24"}},
                  "It": {"Type": "AWS::EC2::SubnetCidrReservation", "Properties": {"SubnetId": {"Ref": "Part"},
                    "Cidr": "10.94.1.64/28", "ReservationType": "explicit", "Description": "%s", %s}}%s},
                 "Outputs": {"Id": {"Value": {"Ref": "It"}}, "Subnet": {"Value": {"Ref": "Part"}},
                   "ReservationId": {"Value": {"Fn::GetAtt": ["It", "SubnetCidrReservationId"]}},
                   "Arn": {"Value": {"Fn::GetAtt": ["It", "Arn"]}},
                   "Owner": {"Value": {"Fn::GetAtt": ["It", "OwnerId"]}}}}""".formatted(description, tags, more);
    }

    private SubnetCidrReservation onlyReservation(String subnet) {
        List<SubnetCidrReservation> held = ec2.getSubnetCidrReservations(request -> request.subnetId(subnet))
                .subnetIpv4CidrReservations();
        assertEquals(1, held.size());
        return held.getFirst();
    }

    private static String placementGroup(String properties) {
        return """
                {"Resources": {"It": {"Type": "AWS::EC2::PlacementGroup", "Properties": {%s}}},
                 "Outputs": {"Id": {"Value": {"Ref": "It"}},
                   "GroupId": {"Value": {"Fn::GetAtt": ["It", "GroupId"]}}}}""".formatted(properties);
    }

    private CustomerGateway customerGateway(String id) {
        return ec2.describeCustomerGateways(request -> request.customerGatewayIds(id)).customerGateways().getFirst();
    }

    private Ec2InstanceConnectEndpoint endpoint(String id) {
        return ec2.describeInstanceConnectEndpoints(request -> request.instanceConnectEndpointIds(id))
                .instanceConnectEndpoints().getFirst();
    }

    private TransitGatewayPeeringAttachment peering(String id) {
        return ec2.describeTransitGatewayPeeringAttachments(request -> request.transitGatewayAttachmentIds(id))
                .transitGatewayPeeringAttachments().getFirst();
    }

    private List<PlacementGroup> placementGroups(String name) {
        return ec2.describePlacementGroups(request -> request.filters(with -> with.name("group-name").values(name)))
                .placementGroups();
    }

    private static Map<String, String> tags(List<Tag> tags) {
        return tags.stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
