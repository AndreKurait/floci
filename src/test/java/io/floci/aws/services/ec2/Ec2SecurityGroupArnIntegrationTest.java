package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateSecurityGroupResponse;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A security group's ARN and tags as
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/security-group-rule-lifecycle.json">
 * AWS answers them</a>.
 */
@QuarkusTest
class Ec2SecurityGroupArnIntegrationTest {

    private static final String ACCOUNT = "555566668264";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aGroupIsAnsweredWithItsArnAndTags() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.CN_NORTH_1);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.97.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        CreateSecurityGroupResponse created = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName("web")
                .description("web").tagSpecifications(tags -> tags.resourceType(ResourceType.SECURITY_GROUP)
                        .tags(tag -> tag.key("team").value("red"))));
        cleanup.register(() -> ec2.deleteSecurityGroup(request -> request.groupId(created.groupId())));

        String arn = "arn:aws-cn:ec2:cn-north-1:" + ACCOUNT + ":security-group/" + created.groupId();
        assertEquals(arn, created.securityGroupArn());
        assertEquals(List.of(Tag.builder().key("team").value("red").build()), created.tags());
        SecurityGroup described = ec2.describeSecurityGroups(request -> request.groupIds(created.groupId()))
                .securityGroups().getFirst();
        assertEquals(arn, described.securityGroupArn());
        assertEquals(created.tags(), described.tags());
    }
}
