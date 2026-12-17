package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Every security group rule an authorize or a describe returns names itself with a {@code SecurityGroupRuleArn}, of the
 * form {@code arn:<partition>:ec2:<region>:<owner>:security-group-rule/<id>} (measured in us-east-1, authorize and describe
 * responses alike).
 */
@QuarkusTest
class Ec2SecurityGroupRuleArnIntegrationTest {

    private final String name = "rule-arn-" + UUID.randomUUID();
    private String account;
    private Ec2Client ec2;
    private String vpc;
    private String group;

    @BeforeEach
    void createGroup() {
        account = String.format(Locale.ROOT, "%012d", ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.96.0.0/16")).vpc().vpcId();
        group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name)
                .description("Rule ARN target")).groupId();
    }

    @AfterEach
    void cleanup() {
        try {
            ec2.deleteSecurityGroup(request -> request.groupId(group));
            ec2.deleteVpc(request -> request.vpcId(vpc));
        } finally {
            ec2.close();
        }
    }

    @Test
    void anAuthorizedRuleNamesItsArn() {
        SecurityGroupRule created = ec2.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.10/32").build()).build()))
                .securityGroupRules().getFirst();

        assertEquals(expectedArn(created.securityGroupRuleId()), created.securityGroupRuleArn());
    }

    @Test
    void everyDescribedRuleNamesItsArnTheDefaultEgressIncluded() {
        ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(80).toPort(80)
                        .ipRanges(IpRange.builder().cidrIp("172.31.0.11/32").build()).build()));

        List<SecurityGroupRule> rules = ec2.describeSecurityGroupRules(request -> request.filters(
                filter -> filter.name("group-id").values(group))).securityGroupRules();

        assertEquals(2, rules.size());
        for (SecurityGroupRule rule : rules) {
            assertNotNull(rule.securityGroupRuleArn());
            assertEquals(expectedArn(rule.securityGroupRuleId()), rule.securityGroupRuleArn());
        }
    }

    private String expectedArn(String ruleId) {
        return "arn:aws:ec2:us-east-1:" + account + ":security-group-rule/" + ruleId;
    }
}
