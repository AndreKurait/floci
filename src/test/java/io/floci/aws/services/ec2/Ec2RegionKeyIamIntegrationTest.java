package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@code ec2:Region}, which "is specific to Amazon EC2 and is supported by all Amazon EC2 API actions", in the EC2 user
 * guide's example policies that restrict access to a Region.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2RegionKeyIamIntegrationTest extends Ec2IamFixture {

    private static final String DENY_ELSEWHERE = policy(allowAll("ec2:*", "s3:ListAllMyBuckets"),
            deny("ec2:*", "*", "StringNotEquals", "ec2:Region", "eu-central-1"));
    private static final String ALLOW_THERE = policy(
            allow("ec2:*", "*", "StringEquals", "ec2:Region", "eu-central-1"));

    @Test
    void everyKindOfRequestIsKeptToTheRegionOfThePolicy() {
        for (String policy : List.of(DENY_ELSEWHERE, ALLOW_THERE)) {
            Ec2Client there = account.userClient(Ec2Client.builder(), Region.EU_CENTRAL_1, policy);
            assertFalse(there.describeVpcs().vpcs().isEmpty());
            String vpc = there.createVpc(r -> r.cidrBlock("10.9.0.0/16").tagSpecifications(tags ->
                    tags.resourceType("vpc").tags(tag -> tag.key("team").value("red")))).vpc().vpcId();
            there.modifyVpcAttribute(r -> r.vpcId(vpc).enableDnsHostnames(host -> host.value(true)));
            there.createPlacementGroup(r -> r.groupName("region-key").strategy("spread"));
            there.deletePlacementGroup(r -> r.groupName("region-key"));
            there.deleteVpc(r -> r.vpcId(vpc));
            allowed(() -> there.runInstances(dryRun(launch -> { })));
            as(policy, elsewhere -> {
                refused(elsewhere::describeVpcs);
                refused(() -> elsewhere.createVpc(r -> r.cidrBlock("10.9.0.0/16")));
                refused(() -> elsewhere.createPlacementGroup(r -> r.groupName("region-key").strategy("spread")));
                refused(elsewhere::describePlacementGroups);
                refused(() -> elsewhere.runInstances(dryRun(launch -> { })));
            });
        }
    }
}
