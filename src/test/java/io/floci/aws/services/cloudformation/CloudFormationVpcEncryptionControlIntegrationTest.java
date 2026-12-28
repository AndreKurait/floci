package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.VpcEncryptionControl;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Encryption controls in stacks: as a resource of their own, and as a property of the VPC. */
@QuarkusTest
class CloudFormationVpcEncryptionControlIntegrationTest {

    private static final String ACCOUNT = "555566668201";

    private final String stack = "vpc-encryption-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private Ec2Client ec2;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        cfn.close();
        ec2.close();
    }

    @Test
    void aControlFollowsTheTemplateAndComesBackWhenAnUpdateFails() {
        String first = control("\"Mode\": \"enforce\", \"NatGatewayExclusionInput\": \"enable\"", "one");
        String second = control("\"Mode\": \"enforce\", \"NatGatewayExclusionInput\": \"disable\","
                + " \"LambdaExclusionInput\": \"enable\"", "two");
        Stack created = CfnStackWaits.createStack(cfn, stack, first.formatted(""), "CREATE_COMPLETE");
        String id = output(created, "Ref");
        assertEquals(id, output(created, "Id"));
        assertExclusions(id, created, "enabled", "disabled", "one");

        Stack undone = CfnStackWaits.updateStack(cfn, stack, second.formatted(failingResourceAfter("Control")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(id, output(undone, "Ref"));
        assertExclusions(id, undone, "enabled", "disabled", "one");

        Stack updated = CfnStackWaits.updateStack(cfn, stack, second.formatted(""), "UPDATE_COMPLETE");
        assertEquals(id, output(updated, "Ref"));
        assertExclusions(id, updated, "disabled", "enabled", "two");

        Stack monitoring = CfnStackWaits.updateStack(cfn, stack,
                control("\"Mode\": \"monitor\"", "two").formatted(""), "UPDATE_COMPLETE");
        assertEquals("disabled", output(monitoring, "Lambda"));
        VpcEncryptionControl monitors = control(id);
        assertEquals("monitor", monitors.modeAsString());
        assertNull(monitors.resourceExclusions());

        CfnStackWaits.deleteStack(cfn, stack);
        assertAwsError("InvalidVpcEncryptionControlId.NotFound", 400, () -> control(id));
    }

    @Test
    void whatTheVpcHoldsFailsTheResourceAndTheControlMonitorsAsBefore() {
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.71.0.0/16")).vpc().vpcId();
        String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(r -> r.vpcId(vpc).internetGatewayId(gateway));

        CfnStackWaits.createStack(cfn, stack, controlOf(vpc, "\"Mode\": \"enforce\""), "ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("enforce-failed"));
        assertThat(failure(), containsString(gateway));
        assertNull(encryptionOf(vpc));
        CfnStackWaits.deleteStack(cfn, stack);
        CfnStackWaits.createStack(cfn, stack, controlOf(vpc, "\"InternetGatewayExclusionInput\": \"enable\""),
                "ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("Exclusions cannot be enabled in monitor mode."));
        assertNull(encryptionOf(vpc));
        CfnStackWaits.deleteStack(cfn, stack);

        Stack created = CfnStackWaits.createStack(cfn, stack, controlOf(vpc, "\"Mode\": \"monitor\""),
                "CREATE_COMPLETE");
        CfnStackWaits.updateStack(cfn, stack, controlOf(vpc, "\"Mode\": \"enforce\""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString(gateway));
        VpcEncryptionControl kept = control(output(created, "Ref"));
        assertEquals("monitor", kept.modeAsString());
        assertEquals("available", kept.stateAsString());
        CfnStackWaits.updateStack(cfn, stack,
                controlOf(vpc, "\"Mode\": \"enforce\", \"InternetGatewayExclusionInput\": \"enable\""),
                "UPDATE_COMPLETE");
        assertEquals("enforce", encryptionOf(vpc).modeAsString());

        // The exclusion the template keeps is one that monitor mode cannot have.
        CfnStackWaits.updateStack(cfn, stack,
                controlOf(vpc, "\"Mode\": \"monitor\", \"InternetGatewayExclusionInput\": \"enable\""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("Exclusions cannot be enabled in monitor mode."));
        assertEquals("enforce", encryptionOf(vpc).modeAsString());

        // A control that is gone already is no reason for the stack to stay.
        ec2.deleteVpcEncryptionControl(r -> r.vpcEncryptionControlId(output(created, "Ref")));
        CfnStackWaits.deleteStack(cfn, stack);
    }

    @Test
    void aVpcIsReplacedForAnotherEncryptionControl() {
        String monitored = vpc(", \"VpcEncryptionControl\": {\"Mode\": \"monitor\"}");
        String enforced = vpc(", \"VpcEncryptionControl\": {\"Mode\": \"enforce\", \"LambdaExclusion\": \"enable\"}");
        String first = output(CfnStackWaits.createStack(cfn, stack, monitored.formatted(""), "CREATE_COMPLETE"),
                "Ref");
        String id = encryptionOf(first).vpcEncryptionControlId();
        assertEquals("monitor", control(id).modeAsString());
        assertEquals(List.of(tag("team", "red")), control(id).tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).toList());

        Stack undone = CfnStackWaits.updateStack(cfn, stack, enforced.formatted(failingResourceAfter("Vpc")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, output(undone, "Ref"));
        assertEquals(id, encryptionOf(first).vpcEncryptionControlId());

        String second = output(CfnStackWaits.updateStack(cfn, stack, enforced.formatted(""), "UPDATE_COMPLETE"),
                "Ref");
        assertNotEquals(first, second);
        VpcEncryptionControl enforcing = encryptionOf(second);
        assertEquals("enforce", enforcing.modeAsString());
        assertEquals("enabled", enforcing.resourceExclusions().lambda().stateAsString());
        assertAwsError("InvalidVpcEncryptionControlId.NotFound", 400, () -> control(id));

        String third = output(CfnStackWaits.updateStack(cfn, stack, vpc("").formatted(""), "UPDATE_COMPLETE"), "Ref");
        assertNotEquals(second, third);
        assertNull(encryptionOf(third));
        CfnStackWaits.updateStack(cfn, stack,
                vpc(", \"VpcEncryptionControl\": {\"Mode\": \"monitor\", \"LambdaExclusion\": \"enable\"}")
                        .formatted(""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("Exclusions cannot be enabled in monitor mode."));
        assertNull(encryptionOf(third));
        CfnStackWaits.deleteStack(cfn, stack);
    }

    private void assertExclusions(String id, Stack stack, String nat, String lambda, String step) {
        VpcEncryptionControl control = control(id);
        assertEquals("enforce", control.modeAsString());
        assertEquals("available", control.stateAsString());
        assertEquals(nat, control.resourceExclusions().natGateway().stateAsString());
        assertEquals(lambda, control.resourceExclusions().lambda().stateAsString());
        assertEquals("available", output(stack, "State"));
        assertEquals(nat, output(stack, "Nat"));
        assertEquals(lambda, output(stack, "Lambda"));
        assertEquals(List.of(tag("step", step)), control.tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:")).toList());
    }

    private VpcEncryptionControl control(String id) {
        return ec2.describeVpcEncryptionControls(r -> r.vpcEncryptionControlIds(id)).vpcEncryptionControls()
                .getFirst();
    }

    private VpcEncryptionControl encryptionOf(String vpc) {
        return ec2.describeVpcs(r -> r.vpcIds(vpc)).vpcs().getFirst().encryptionControl();
    }

    private String failure() {
        return CfnStackWaits.failedResourceReason(stack, EnforcementFixtures.auth(ACCOUNT, "cloudformation"));
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static String control(String properties, String step) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.70.0.0/16"}},
                  "Control": {"Type": "AWS::EC2::VPCEncryptionControl", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "Tags": [{"Key": "step", "Value": "%s"}], %s}}%%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Control"}},
                  "Id": {"Value": {"Fn::GetAtt": ["Control", "VpcEncryptionControlId"]}},
                  "State": {"Value": {"Fn::GetAtt": ["Control", "State"]}},
                  "Nat": {"Value": {"Fn::GetAtt": ["Control", "ResourceExclusions.NatGateway.State"]}},
                  "Lambda": {"Value": {"Fn::GetAtt": ["Control", "ResourceExclusions.Lambda.State"]}}}}"""
                .formatted(step, properties);
    }

    private static String controlOf(String vpc, String properties) {
        return """
                {"Resources": {"Control": {"Type": "AWS::EC2::VPCEncryptionControl",
                  "Properties": {"VpcId": "%s", %s}}},
                 "Outputs": {"Ref": {"Value": {"Ref": "Control"}}}}""".formatted(vpc, properties);
    }

    private static String vpc(String properties) {
        return """
                {"Resources": {"Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.72.0.0/16",
                  "Tags": [{"Key": "team", "Value": "red"}]%s}}%%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Vpc"}}}}""".formatted(properties);
    }
}
