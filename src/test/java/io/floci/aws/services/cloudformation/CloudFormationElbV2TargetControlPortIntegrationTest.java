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
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroup;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetGroupNotFoundException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code TargetControlPort} of an {@code AWS::ElasticLoadBalancingV2::TargetGroup} through the AWS SDK: a create
 * stores it, an update changes it, a dropped property leaves it, a failed update restores it, and a port outside
 * 1 to 65535 fails the stack and leaves no target group.
 */
@QuarkusTest
class CloudFormationElbV2TargetControlPortIntegrationTest {

    private static final Region REGION = Region.of("us-east-1");

    private final String stackName = "cfn-tg-ctl-" + UUID.randomUUID().toString().substring(0, 12);
    private final String groupName = "ctl-" + UUID.randomUUID().toString().substring(0, 12);
    private CloudFormationClient cfn;
    private ElasticLoadBalancingV2Client elb;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000000", REGION);
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "000000000000", REGION);
    }

    @AfterEach
    void cleanUp() {
        try {
            CfnStackWaits.deleteStack(cfn, stackName);
        } finally {
            elb.close();
            cfn.close();
        }
    }

    @Test
    void thePortIsStoredChangedKeptWhenDroppedAndRestoredAfterAFailedUpdate() {
        Stack created = CfnStackWaits.createStack(cfn, stackName, template("8081", false), "CREATE_COMPLETE");
        String arn = CfnStackWaits.output(created, "Group");
        assertEquals(8081, describe(arn).targetControlPort());

        CfnStackWaits.updateStack(cfn, stackName, template("9000", false), "UPDATE_COMPLETE");
        assertEquals(9000, describe(arn).targetControlPort());

        CfnStackWaits.updateStack(cfn, stackName, template(null, false), "UPDATE_COMPLETE");
        assertEquals(9000, describe(arn).targetControlPort());

        CfnStackWaits.updateStack(cfn, stackName, template("9500", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(9000, describe(arn).targetControlPort());
    }

    @Test
    void aTargetGroupThatDeclaresNoPortReportsNone() {
        Stack created = CfnStackWaits.createStack(cfn, stackName, template(null, false), "CREATE_COMPLETE");
        assertNull(describe(CfnStackWaits.output(created, "Group")).targetControlPort());
    }

    @Test
    void aPortOutsideTheRangeFailsTheStackAndLeavesNoTargetGroup() {
        CfnStackWaits.createStack(cfn, stackName, template("70000", false), "ROLLBACK_COMPLETE");
        assertThrows(TargetGroupNotFoundException.class,
                () -> elb.describeTargetGroups(request -> request.names(groupName)));
    }

    private TargetGroup describe(String arn) {
        return elb.describeTargetGroups(request -> request.targetGroupArns(arn)).targetGroups().getFirst();
    }

    private String template(String controlPort, boolean fail) {
        String setting = controlPort == null ? "" : ",\"TargetControlPort\":" + controlPort;
        String failure = fail ? """
                ,"Failure":{"Type":"AWS::ElasticLoadBalancingV2::TargetGroup","DependsOn":"Group",
                "Properties":{"Protocol":"HTTP","Port":0,"TargetType":"ip","VpcId":{"Ref":"Vpc"}}}
                """ : "";
        return """
                {
                  "Resources":{
                    "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.96.0.0/16"}},
                    "Group":{"Type":"AWS::ElasticLoadBalancingV2::TargetGroup","Properties":{
                      "Name":"%s","Protocol":"HTTP","Port":80,"TargetType":"ip",
                      "VpcId":{"Ref":"Vpc"}%s
                    }}%s
                  },
                  "Outputs":{"Group":{"Value":{"Ref":"Group"}}}
                }
                """.formatted(groupName, setting, failure);
    }
}
