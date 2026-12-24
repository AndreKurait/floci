package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionConfigurationResponse;
import software.amazon.awssdk.services.lambda.model.Layer;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URI;
import java.util.List;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, a stack gives a function a layer only for whoever may {@code lambda:GetLayerVersion} on that
 * layer version, as {@code CreateFunction} and {@code UpdateFunctionConfiguration} ask of their caller: the stack's own
 * role or, without one, the caller of the operation.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLambdaLayerIamIntegrationTest {

    private static final String ACCOUNT = "741681410047";
    private static final Region REGION = Region.US_EAST_1;
    private static final String FUNCTIONS = statement("Allow", "iam:PassRole", "*") + ","
            + statement("Allow", "lambda:CreateFunction", "*") + ","
            + statement("Allow", "lambda:UpdateFunctionConfiguration", "*") + ","
            + statement("Allow", "lambda:DeleteFunction", "*");
    private static final String STACKS = statement("Allow", "cloudformation:*", "*") + "," + FUNCTIONS;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "cfn-layer-" + suffix();
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private LambdaClient lambda;
    private String user;
    private String role;
    private String allowed;
    private String other;

    @BeforeEach
    void setUp() throws Exception {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION, endpoint);
        lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint);
        role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        allowed = publishLayerVersion(lambda, "allowed-" + suffix(), ACCOUNT, REGION, endpoint, cleanup)
                .layerVersionArn();
        other = publishLayerVersion(lambda, "other-" + suffix(), ACCOUNT, REGION, endpoint, cleanup)
                .layerVersionArn();
        user = "cfn-" + suffix();
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCOUNT, REGION.id(), "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION, endpoint);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        root.close();
        caller.close();
        lambda.close();
    }

    @Test
    void aFunctionsLayersNeedThePermissionOfTheCallerOfTheStackOperation() {
        allow(STACKS + "," + statement("Allow", "lambda:GetLayerVersion", allowed));
        create(template(other, 128), null, "ROLLBACK_COMPLETE");
        assertRefused();
        assertThrows(ResourceNotFoundException.class, this::function);
        CfnStackWaits.deleteStack(root, name);

        create(template(allowed, 128), null, "CREATE_COMPLETE");
        assertEquals(List.of(allowed), layers());

        CfnStackWaits.updateStack(caller, name, template(other, 128), "UPDATE_ROLLBACK_COMPLETE");
        assertRefused();
        assertEquals(List.of(allowed), layers());

        // An update that leaves the layers as they are needs no permission for them.
        allow(STACKS);
        CfnStackWaits.updateStack(caller, name, template(allowed, 256), "UPDATE_COMPLETE");
        assertEquals(256, function().memorySize());
    }

    @Test
    void aFunctionsLayersNeedThePermissionOfTheStacksRoleWhateverItsCallerMayDo() {
        String stackRole = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "cfn-layer-role-" + suffix(), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"cloudformation.amazonaws.com"}}]}""",
                policyOf(FUNCTIONS + "," + statement("Allow", "lambda:GetLayerVersion", allowed)));
        allow(STACKS + "," + statement("Allow", "lambda:GetLayerVersion", other));

        create(template(other, 128), stackRole, "ROLLBACK_COMPLETE");
        assertRefused();
        CfnStackWaits.deleteStack(root, name);

        create(template(allowed, 128), stackRole, "CREATE_COMPLETE");
        assertEquals(List.of(allowed), layers());
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION.id(), "iam"), user, "stacks",
                policyOf(statements));
    }

    private void create(String template, String stackRole, String status) {
        caller.createStack(request -> request.stackName(name).templateBody(template).roleARN(stackRole));
        CfnStackWaits.awaitStatus(root, name, status);
    }

    private void assertRefused() {
        assertThat(CfnStackWaits.failedResourceReason(name, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString("lambda:GetLayerVersion on resource: " + other));
    }

    private GetFunctionConfigurationResponse function() {
        return lambda.getFunctionConfiguration(request -> request.functionName(name));
    }

    private List<String> layers() {
        return function().layers().stream().map(Layer::arn).toList();
    }

    private String template(String layer, int memory) {
        return """
                {"Resources": {"Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                  "FunctionName": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                  "Code": {"ZipFile": "exports.handler = async () => 'ok';"}, "MemorySize": %d,
                  "Layers": ["%s"]}}}}
                """.formatted(name, role, memory, layer);
    }
}
