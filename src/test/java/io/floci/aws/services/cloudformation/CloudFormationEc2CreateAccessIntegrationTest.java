package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.PlacementGroup;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack makes an EC2 resource only where whoever runs it may make the same request: a policy that asks for encrypted
 * volumes, or for a peer it names, holds for a stack's as for a direct one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2CreateAccessIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aVolumeIsCheckedOnWhatItAsksFor() {
        String create = "ec2:CreateVolume";
        String others = allow("ec2:DeleteVolume", "ec2:DescribeVolumes", "ec2:CreateTags", "kms:*");
        String general = "{\"Effect\":\"Allow\",\"Action\":\"" + create + "\",\"Resource\":\"" + arn("volume/*")
                + "\",\"Condition\":{\"StringEquals\":{\"ec2:VolumeType\":\"gp3\"}}}";
        String plain = volume("\"VolumeType\":\"gp3\"");
        String encrypted = volume("\"VolumeType\":\"gp3\",\"Encrypted\":true");

        assertCreateRefused(caller(STACKS_ONLY, others, allow(create),
                on("Deny", create, "volume/*", "Bool", "ec2:Encrypted", "false")), plain, create, arn("volume/*"));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, others, general), volume("\"VolumeType\":\"gp2\""), create,
                arn("volume/*"));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, others, general,
                on("Deny", create, "volume/*", "Bool", "ec2:Encrypted", "false")), encrypted, "CREATE_COMPLETE");
    }

    @Test
    void aPeeringConnectionIsCheckedOnTheVpcsItConnects() {
        String create = "ec2:CreateVpcPeeringConnection";
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri)) {
            String own = vpc(ec2, "10.1.0.0/16");
            String trusted = vpc(ec2, "10.2.0.0/16");
            String other = vpc(ec2, "10.3.0.0/16");
            Map<String, String> caller = caller(STACKS_ONLY,
                    allow("ec2:DeleteVpcPeeringConnection", "ec2:AcceptVpcPeeringConnection"),
                    "{\"Effect\":\"Allow\",\"Action\":\"" + create + "\",\"Resource\":\"" + arn("vpc/*") + "\"}",
                    on("Allow", create, "vpc-peering-connection/*", "ArnEquals", "ec2:AccepterVpc",
                            arn("vpc/" + trusted)));

            assertCreateRefused(caller, peering(own, other), create, arn("vpc-peering-connection/*"));
            assertEquals(0, ec2.describeVpcPeeringConnections().vpcPeeringConnections().size());
            deleteStack(root);

            deploy("CreateStack", caller, peering(own, trusted), "CREATE_COMPLETE");
        }
    }

    @Test
    void aPlacementGroupIsMadeAndDeletedOnlyWithAStrategyThePolicyLetsThrough() {
        String create = "ec2:CreatePlacementGroup";
        String delete = "ec2:DeletePlacementGroup";
        String type = "AWS::EC2::PlacementGroup";
        String spread = resource(type, "\"Strategy\":\"spread\"");
        String notCluster = on("Deny", create, "placement-group/*", "StringEquals", "ec2:PlacementGroupStrategy",
                "cluster");
        Map<String, String> caller = caller(STACKS_ONLY, allow(create, delete), notCluster);

        assertCreateRefused(caller, resource(type, "\"Strategy\":\"cluster\""), create, arn("placement-group/"));
        deleteStack(root);
        // A template without a strategy makes a cluster placement group.
        assertCreateRefused(caller, resource(type, ""), create, arn("placement-group/"));
        deleteStack(root);
        deploy("CreateStack", caller, spread, "CREATE_COMPLETE");

        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri)) {
            PlacementGroup made = ec2.describePlacementGroups().placementGroups().getFirst();
            cfn("DeleteStack", caller(STACKS_ONLY, allow(delete), on("Deny", delete, "placement-group/*",
                    "StringEquals", "ec2:PlacementGroupStrategy", "spread"))).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
            assertThat(stackEvents(), containsString("is not authorized to perform: " + delete));
            assertEquals(made.groupId(), ec2.describePlacementGroups().placementGroups().getFirst().groupId());
        }
        deleteStack(caller(STACKS_ONLY, on("Allow", delete, "placement-group/*", "StringEquals",
                "ec2:PlacementGroupStrategy", "spread")));
    }

    /** The EC2 user guide's policy that restricts access to a Region, for a stack in that Region and in another. */
    @Test
    void aStackMakesNoEc2ResourceInARegionThePolicyRefuses() {
        String vpc = resource("AWS::EC2::VPC", "\"CidrBlock\":\"10.4.0.0/16\"");
        String elsewhere = "{\"Effect\":\"Deny\",\"Action\":\"ec2:*\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringNotEquals\":{\"ec2:Region\":\"%s\"}}}";
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"), elsewhere.formatted("eu-central-1")), vpc,
                "ec2:CreateVpc", arn("vpc/*"));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"), elsewhere.formatted("us-east-1")), vpc,
                "CREATE_COMPLETE");
    }

    /** A VPC has no instance type, so a policy by one covers none, a stack's no more than one made directly. */
    @Test
    void aKeyOfInstancesDecidesNothingInFavorOfAVpc() {
        String vpc = resource("AWS::EC2::VPC", "\"CidrBlock\":\"10.5.0.0/16\"");
        String type = ",\"Action\":\"ec2:*\",\"Resource\":\"*\",\"Condition\":{\"%s\":"
                + "{\"ec2:InstanceType\":\"t3.micro\"}}}";
        assertCreateRefused(caller(STACKS_ONLY, "{\"Effect\":\"Allow\"" + type.formatted("StringEquals")), vpc,
                "ec2:CreateVpc", arn("vpc/*"));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"),
                "{\"Effect\":\"Deny\"" + type.formatted("StringNotEquals")), vpc, "ec2:CreateVpc", arn("vpc/*"));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"),
                "{\"Effect\":\"Deny\"" + type.formatted("StringEquals")), vpc, "CREATE_COMPLETE");
    }

    private static String vpc(Ec2Client ec2, String block) {
        return ec2.createVpc(request -> request.cidrBlock(block)).vpc().vpcId();
    }

    private static String volume(String properties) {
        return resource("AWS::EC2::Volume", "\"AvailabilityZone\":\"us-east-1a\",\"Size\":8," + properties);
    }

    private static String peering(String own, String peer) {
        return resource("AWS::EC2::VPCPeeringConnection",
                "\"VpcId\":\"" + own + "\",\"PeerVpcId\":\"" + peer + "\"");
    }

    private String on(String effect, String action, String resource, String operator, String key, String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"" + arn(resource)
                + "\",\"Condition\":{\"" + operator + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    private String arn(String resource) {
        return "arn:aws:ec2:us-east-1:" + account + ":" + resource;
    }
}
