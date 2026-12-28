package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.VpcEncryptionControl;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack makes, changes and deletes the encryption control of a VPC as its caller may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationVpcEncryptionControlIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "ec2:CreateVpcEncryptionControl";
    private static final String MODIFY = "ec2:ModifyVpcEncryptionControl";
    private static final String DELETE = "ec2:DeleteVpcEncryptionControl";

    private Ec2Client ec2;

    @BeforeEach
    void client() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aControlThatEnforcesNeedsTheRightToChangeItToo() {
        String vpc = vpc();
        String other = vpc();
        String enforcing = control(vpc, "\"Mode\": \"enforce\"");
        String arn = "arn:aws:ec2:us-east-1:" + account + ":";
        assertCreateRefused(caller(STACKS_ONLY, allow(MODIFY, DELETE), statement("Allow", CREATE, arn + "vpc/" + other),
                statement("Allow", CREATE, arn + "vpc-encryption-control/*")),
                control(vpc, "\"Mode\": \"monitor\""), CREATE, vpc);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE, DELETE)), enforcing, MODIFY, "vpc-encryption-control/");
        assertEquals(List.of(), controls());
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(CREATE)), control(vpc, "\"Mode\": \"monitor\""),
                "CREATE_COMPLETE");

        updateRefused(caller(STACKS_ONLY, allow(CREATE)), enforcing, MODIFY);
        deploy("UpdateStack", caller(STACKS_ONLY, allow(MODIFY)), enforcing, "UPDATE_COMPLETE");
        cfn("DeleteStack", caller(STACKS_ONLY, allow(MODIFY))).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DELETE));
        deleteStack(caller(STACKS_ONLY, allow(DELETE)));
        assertEquals(List.of(), controls());
    }

    /** A policy may name what a control must not exclude, as {@code ec2:Attribute/LambdaExclusion}. */
    @Test
    void anExclusionThatAPolicyForbidsIsRefusedOnTheCreateAndOnTheUpdate() {
        String vpc = vpc();
        String noLambda = "{\"Effect\":\"Deny\",\"Action\":\"" + MODIFY + "\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"ec2:Attribute/LambdaExclusion\":\"enable\"}}}";
        Map<String, String> caller = caller(STACKS_ONLY, allow(CREATE, MODIFY, DELETE), noLambda);
        String excluding = control(vpc, "\"Mode\": \"enforce\", \"LambdaExclusionInput\": \"enable\"");

        assertCreateRefused(caller, excluding, MODIFY, "");
        assertEquals(List.of(), controls());
        deleteStack(root);
        deploy("CreateStack", caller, control(vpc, "\"Mode\": \"enforce\", \"NatGatewayExclusionInput\": \"enable\""),
                "CREATE_COMPLETE");
        updateRefused(caller, excluding, MODIFY);
        assertEquals("disabled", controls().getFirst().resourceExclusions().lambda().stateAsString());
        deploy("UpdateStack", root, excluding, "UPDATE_COMPLETE");
        assertEquals("enabled", controls().getFirst().resourceExclusions().lambda().stateAsString());
        deleteStack(root);
    }

    @Test
    void aVpcWithAControlNeedsTheRightToMakeOne() {
        String template = resource("AWS::EC2::VPC",
                "\"CidrBlock\": \"10.81.0.0/16\", \"VpcEncryptionControl\": {\"Mode\": \"enforce\"}");
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:CreateVpc", "ec2:DeleteVpc", "ec2:ModifyVpcAttribute")),
                template, CREATE, "");
        assertEquals(List.of(), ec2.describeVpcs(r -> r.filters(f -> f.name("cidr").values("10.81.0.0/16"))).vpcs());
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:CreateVpc", CREATE)), template, "CREATE_COMPLETE");
        assertEquals("enforce", controls().getFirst().modeAsString());
        deleteStack(root);
        assertEquals(List.of(), controls());
    }

    private String vpc() {
        return ec2.createVpc(r -> r.cidrBlock("10.80.0.0/16")).vpc().vpcId();
    }

    private List<VpcEncryptionControl> controls() {
        return ec2.describeVpcEncryptionControls(r -> { }).vpcEncryptionControls();
    }

    private static String control(String vpc, String properties) {
        return resource("AWS::EC2::VPCEncryptionControl", "\"VpcId\": \"" + vpc + "\", " + properties);
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }
}
