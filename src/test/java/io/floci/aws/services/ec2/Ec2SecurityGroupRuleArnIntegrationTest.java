package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Every security group rule an authorize or a describe returns names itself with a {@code SecurityGroupRuleArn}, of the
 * form {@code arn:<partition>:ec2:<region>:<owner>:security-group-rule/<id>} (measured in us-east-1, authorize and describe
 * responses alike).
 */
@QuarkusTest
class Ec2SecurityGroupRuleArnIntegrationTest extends Ec2SecurityGroupFixture {

    @Test
    void anAuthorizedRuleNamesItsArn() {
        SecurityGroupRule created = authorize(false, tcp(443, "172.31.0.10/32")).getFirst();

        assertEquals(expectedArn(created.securityGroupRuleId()), created.securityGroupRuleArn());
    }

    @Test
    void everyDescribedRuleNamesItsArnTheDefaultEgressIncluded() {
        authorize(true, tcp(80, "172.31.0.11/32"));

        List<SecurityGroupRule> rules = rules(group);

        assertEquals(2, rules.size());
        for (SecurityGroupRule rule : rules) {
            assertNotNull(rule.securityGroupRuleArn());
            assertEquals(expectedArn(rule.securityGroupRuleId()), rule.securityGroupRuleArn());
        }
    }

    private String expectedArn(String ruleId) {
        return "arn:aws:ec2:us-east-1:" + account.id() + ":security-group-rule/" + ruleId;
    }
}
