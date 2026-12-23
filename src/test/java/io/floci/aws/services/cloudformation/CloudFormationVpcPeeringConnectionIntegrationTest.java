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
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.VpcPeeringConnection;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::EC2::VPCPeeringConnection} between VPCs of one account through the AWS SDK. */
@QuarkusTest
class CloudFormationVpcPeeringConnectionIntegrationTest {

    private static final String BEFORE = "\"PeerVpcId\":{\"Ref\":\"Peer\"},"
            + "\"VpcPeeringConnectionOptions\":{\"AllowDnsResolutionFromRemoteVpc\":true},"
            + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"},{\"Key\":\"dropped\",\"Value\":\"x\"}]";
    private static final String AFTER = "\"PeerVpcId\":{\"Ref\":\"Peer\"},"
            + "\"VpcPeeringConnectionOptions\":{\"AllowDnsResolutionFromRemoteVpc\":false},"
            + "\"PeerVpcPeeringConnectionOptions\":{\"AllowDnsResolutionFromRemoteVpc\":true},"
            + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";

    private final String stackName = "cfn-pcx-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;
    private boolean stackLive = true;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        try {
            if (stackLive) {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        } finally {
            ec2.close();
            cfn.close();
        }
    }

    @Test
    void aConnectionIsAcceptedChangedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template(BEFORE, ""), "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Id");
        VpcPeeringConnection made = connection(stack, "Peer");
        assertEquals(id, made.vpcPeeringConnectionId());
        assertEquals(id, CfnStackWaits.output(stack, "Attribute"));
        assertBefore(made);

        CfnStackWaits.updateStack(cfn, stackName, template(AFTER, CfnStackWaits.failingResourceAfter("Peering")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(connection(stack, "Peer"));

        CfnStackWaits.updateStack(cfn, stackName, template(AFTER, ""), "UPDATE_COMPLETE");
        VpcPeeringConnection updated = connection(stack, "Peer");
        assertEquals(id, updated.vpcPeeringConnectionId());
        assertFalse(updated.requesterVpcInfo().peeringOptions().allowDnsResolutionFromRemoteVpc());
        assertTrue(updated.accepterVpcInfo().peeringOptions().allowDnsResolutionFromRemoteVpc());
        assertEquals(Map.of("stage", "new"), tags(updated));

        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;
        assertEquals(List.of(), connections(stack, "Peer"));
    }

    @Test
    void anotherPeerReplacesTheConnection() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template("\"PeerVpcId\":{\"Ref\":\"Peer\"}", ""),
                "CREATE_COMPLETE");
        String id = CfnStackWaits.output(stack, "Id");
        String other = template("\"PeerVpcId\":{\"Ref\":\"Other\"}", "");

        CfnStackWaits.updateStack(cfn, stackName, template("\"PeerVpcId\":{\"Ref\":\"Other\"}",
                CfnStackWaits.failingResourceAfter("Peering")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(id, connection(stack, "Peer").vpcPeeringConnectionId());
        assertEquals(List.of(), connections(stack, "Other"));

        CfnStackWaits.updateStack(cfn, stackName, other, "UPDATE_COMPLETE");
        VpcPeeringConnection replacement = connection(stack, "Other");
        assertNotEquals(id, replacement.vpcPeeringConnectionId());
        assertEquals("active", replacement.status().codeAsString());
        assertEquals(List.of(), connections(stack, "Peer"));
    }

    @Test
    void aVpcOfAnotherRegionIsPeered() {
        try (Ec2Client west = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_WEST_2)) {
            String peer = west.createVpc(request -> request.cidrBlock("10.4.0.0/16")).vpc().vpcId();
            try {
                Stack stack = CfnStackWaits.createStack(cfn, stackName, template("\"PeerVpcId\":\"" + peer
                        + "\",\"PeerRegion\":\"us-west-2\"", ""), "CREATE_COMPLETE");
                VpcPeeringConnection made = west.describeVpcPeeringConnections(request -> request
                        .vpcPeeringConnectionIds(CfnStackWaits.output(stack, "Id"))).vpcPeeringConnections().getFirst();
                assertEquals("active", made.status().codeAsString());
                assertEquals(peer, made.accepterVpcInfo().vpcId());
                assertEquals("us-west-2", made.accepterVpcInfo().region());

                CfnStackWaits.deleteStack(cfn, stackName);
                stackLive = false;
            } finally {
                west.deleteVpc(request -> request.vpcId(peer));
            }
        }
    }

    private static void assertBefore(VpcPeeringConnection held) {
        assertEquals("active", held.status().codeAsString());
        assertTrue(held.requesterVpcInfo().peeringOptions().allowDnsResolutionFromRemoteVpc());
        assertFalse(held.accepterVpcInfo().peeringOptions().allowDnsResolutionFromRemoteVpc());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(held));
    }

    private static String template(String properties, String more) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.1.0.0/16"}},
                  "Peer": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.2.0.0/16"}},
                  "Other": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.3.0.0/16"}},
                  "Peering": {"Type": "AWS::EC2::VPCPeeringConnection", "Properties": {"VpcId": {"Ref": "Vpc"}, """
                + properties + "}}" + more + """
                },"Outputs": {
                  "Id": {"Value": {"Ref": "Peering"}},
                  "Attribute": {"Value": {"Fn::GetAtt": ["Peering", "Id"]}},
                  "Peer": {"Value": {"Ref": "Peer"}},
                  "Other": {"Value": {"Ref": "Other"}}}}""";
    }

    private VpcPeeringConnection connection(Stack stack, String peer) {
        return connections(stack, peer).getFirst();
    }

    private List<VpcPeeringConnection> connections(Stack stack, String peer) {
        return ec2.describeVpcPeeringConnections(request -> request.filters(Filter.builder()
                .name("accepter-vpc-info.vpc-id").values(CfnStackWaits.output(stack, peer)).build()))
                .vpcPeeringConnections();
    }

    private static Map<String, String> tags(VpcPeeringConnection held) {
        return held.tags().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
