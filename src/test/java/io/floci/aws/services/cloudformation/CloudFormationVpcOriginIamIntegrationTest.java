package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack changes, tags and deletes a VPC origin only for who may do it to that one. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationVpcOriginIamIntegrationTest extends CloudFormationEnforcementFixture {

    @Inject
    CloudFrontService cloudFront;

    @Test
    void aVpcOriginIsChangedOnlyByWhoMayChangeThatOne() {
        String network = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.79.0.0/16"}},
                  "Gateway": {"Type": "AWS::EC2::InternetGateway"},
                  "Attachment": {"Type": "AWS::EC2::VPCGatewayAttachment", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "InternetGatewayId": {"Ref": "Gateway"}}},
                  "One": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.79.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "Two": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.79.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "internal"}},
                  "Inner": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                    "Scheme": "internal", "Subnets": [{"Ref": "One"}, {"Ref": "Two"}],
                    "SecurityGroups": [{"Ref": "Group"}]}}%s}}""";
        deploy("CreateStack", root, network.formatted(""), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("cloudfront:UpdateVpcOrigin")),
                network.formatted(origin(80, "")), "cloudfront:CreateVpcOrigin");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudfront:CreateVpcOrigin")),
                network.formatted(origin(80, "")), "UPDATE_COMPLETE");
        String arn = RequestScopes.callAs(account, "us-east-1", () -> cloudFront.listVpcOrigins(null, 0))
                .getFirst().arn();
        String other = arn.substring(0, arn.length() - 1) + "_";

        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "cloudfront:*", other)),
                network.formatted(origin(8080, "")), "cloudfront:UpdateVpcOrigin");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "cloudfront:UpdateVpcOrigin", arn)),
                network.formatted(origin(8080, "")), "UPDATE_COMPLETE");

        String tagged = network.formatted(origin(8080, ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]"));
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "cloudfront:TagResource", other)), tagged,
                "cloudfront:TagResource");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "cloudfront:TagResource", arn)), tagged,
                "UPDATE_COMPLETE");

        String rest = allow("ec2:*", "elasticloadbalancing:*");
        cfn("DeleteStack", caller(STACKS_ONLY, rest, statement("Allow", "cloudfront:*", other))).when().post("/")
                .then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: cloudfront:DeleteVpcOrigin"));
        deleteStack(caller(STACKS_ONLY, rest, statement("Allow", "cloudfront:DeleteVpcOrigin", arn)));
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private static String origin(int port, String more) {
        return """
                ,
                  "Origin": {"Type": "AWS::CloudFront::VpcOrigin", "Properties": {"VpcOriginEndpointConfig": {
                    "Name": "inner", "Arn": {"Ref": "Inner"}, "HTTPPort": %d}%s}}""".formatted(port, more);
    }
}
