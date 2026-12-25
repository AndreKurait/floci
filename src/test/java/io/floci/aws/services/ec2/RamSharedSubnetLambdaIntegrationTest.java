package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionCode;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.lambda.model.VpcConfig;
import software.amazon.awssdk.services.lambda.model.VpcConfigResponse;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Lambda function that a member of the organization makes in a subnet that another member shares with it through AWS
 * RAM. It goes in the owner's subnet and VPC, takes the member's own security groups of that VPC and not the owner's,
 * and pins the subnet against the owner's DeleteSubnet while it exists, also once the share has ended. A subnet that is
 * not shared, and a subnet whose share has ended, take no new function.
 */
@QuarkusTest
class RamSharedSubnetLambdaIntegrationTest extends RamSharedSubnetFixture {

    private LambdaClient memberLambda;
    private LambdaClient ownerLambda;

    @BeforeEach
    void lambdaClients() {
        memberLambda = AwsTestClients.create(LambdaClient.builder(), member, Region.US_EAST_1);
        ownerLambda = AwsTestClients.create(LambdaClient.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(() -> {
            memberLambda.close();
            ownerLambda.close();
        });
    }

    @Test
    void aMemberPutsAFunctionInASubnetSharedWithItAndNamesItsOwnGroupOfTheVpc() {
        Network network = network("10.97", false);
        share(network);
        String group = group(memberEc2, network.vpc());
        String ownersGroup = group(ownerEc2, network.vpc());

        String function = createFunction(memberLambda, member, network.shared(), group);

        VpcConfigResponse vpcConfig = memberLambda.getFunctionConfiguration(request -> request.functionName(function))
                .vpcConfig();
        assertEquals(List.of(network.shared()), vpcConfig.subnetIds());
        assertEquals(List.of(group), vpcConfig.securityGroupIds());
        assertEquals(network.vpc(), vpcConfig.vpcId());
        assertEquals(0, ownerLambda.listFunctions().functions().size());

        AwsServiceException refused = assertAwsError("InvalidParameterValueException", 400,
                () -> createFunction(memberLambda, member, network.shared(), ownersGroup));
        assertTrue(refused.getMessage().contains("One or more security group IDs in VpcConfig do not exist"),
                refused.getMessage());
        assertEquals(1, memberLambda.listFunctions().functions().size());
    }

    @Test
    void aSubnetThatIsNotSharedTakesNoFunctionOfAMember() {
        Network network = network("10.96", false);
        share(network);
        String group = group(memberEc2, network.vpc());

        AwsServiceException refused = assertAwsError("InvalidParameterValueException", 400,
                () -> createFunction(memberLambda, member, network.unshared(), group));
        assertTrue(refused.getMessage().contains("One or more subnet IDs in VpcConfig do not exist"),
                refused.getMessage());

        assertEquals(0, memberLambda.listFunctions().functions().size());
    }

    @Test
    void theOwnerKeepsASubnetWhileAFunctionOfAMemberIsInItAlsoAfterTheShareEnds() {
        Network network = network("10.95", false);
        String share = share(network);
        String group = group(memberEc2, network.vpc());
        String function = createFunction(memberLambda, member, network.shared(), group);

        assertKept(network.shared());
        unshare(share);
        assertKept(network.shared());

        memberLambda.deleteFunction(request -> request.functionName(function));
        ownerEc2.deleteSubnet(request -> request.subnetId(network.shared()));
    }

    @Test
    void aFunctionOfAMemberKeepsWorkingWhenTheShareEndsAndNothingNewGoesIn() {
        Network network = network("10.92", false);
        String share = share(network);
        String group = group(memberEc2, network.vpc());
        String function = createFunction(memberLambda, member, network.shared(), group);

        unshare(share);

        assertEquals(List.of(network.shared()), memberLambda.getFunctionConfiguration(request -> request
                .functionName(function)).vpcConfig().subnetIds());
        memberLambda.updateFunctionConfiguration(request -> request.functionName(function).description("kept"));
        assertEquals("kept", memberLambda.getFunctionConfiguration(request -> request.functionName(function))
                .description());
        assertAwsError("InvalidParameterValueException", 400,
                () -> createFunction(memberLambda, member, network.shared(), group));
        assertEquals(1, memberLambda.listFunctions().functions().size());
    }

    private String createFunction(LambdaClient client, String account, String subnet, String group) {
        String name = name();
        String role;
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1)) {
            role = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                    "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                    """)).role().arn();
            cleanup.register(() -> {
                try (IamClient again = AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1)) {
                    again.deleteRole(request -> request.roleName(name));
                }
            });
        }
        byte[] zip = LambdaCodeFixtures.nodeJsZip("exports.handler = async event => event;");
        cleanup.register(() -> {
            try {
                client.deleteFunction(request -> request.functionName(name));
            } catch (AwsServiceException ignored) {
                // A refused create, or a function the test deleted, leaves none to delete.
            }
        });
        client.createFunction(request -> request.functionName(name).runtime(Runtime.NODEJS22_X).role(role)
                .handler("index.handler").code(FunctionCode.builder().zipFile(SdkBytes.fromByteArray(zip)).build())
                .vpcConfig(VpcConfig.builder().subnetIds(subnet).securityGroupIds(group).build()));
        return name;
    }
}
