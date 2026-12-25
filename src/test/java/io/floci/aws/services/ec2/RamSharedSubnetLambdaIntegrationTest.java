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

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Lambda function names the subnet that another member of the organization shares through AWS RAM. Lambda does not
 * take a shared subnet yet: it answers as for a subnet that is not there, and makes no network interface in the
 * owner's subnet. The owner is not refused for its own subnet, so it is the share that is not taken, not the request.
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
    void aFunctionOfAMemberIsNotPutInASubnetSharedWithIt() {
        Network network = network("10.97", false);
        share(network);
        String group = group(memberEc2, network.vpc());
        String ownersGroup = group(ownerEc2, network.vpc());

        AwsServiceException refused = assertAwsError("InvalidParameterValueException", 400,
                () -> createFunction(memberLambda, member, network.shared(), group));
        assertTrue(refused.getMessage().contains("One or more subnet IDs in VpcConfig do not exist"),
                refused.getMessage());
        assertEquals(0, memberLambda.listFunctions().functions().size());

        String owned = createFunction(ownerLambda, OWNER, network.shared(), ownersGroup);
        assertEquals(List.of(network.shared()), ownerLambda.getFunctionConfiguration(request -> request
                .functionName(owned)).vpcConfig().subnetIds());
        assertEquals(0, memberEc2.describeNetworkInterfaces().networkInterfaces().size());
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
