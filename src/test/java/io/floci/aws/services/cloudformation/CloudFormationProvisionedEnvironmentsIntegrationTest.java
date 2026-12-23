package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetProvisionedConcurrencyConfigResponse;
import software.amazon.awssdk.services.lambda.model.ProvisionedConcurrencyStatusEnum;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code floci.services.lambda.max-provisioned-environments=1} and
 * {@code floci.services.lambda.provisioned-concurrency-in-background}: a stack gets more than this machine has room for and
 * waits for nothing, and its calls find an environment that has started since.
 */
@QuarkusTest
@TestProfile(ContainerBackedEc2Profile.class)
class CloudFormationProvisionedEnvironmentsIntegrationTest {

    private static final String ACCOUNT = "815670000043";
    private static final int PROVISIONED = 700;

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aStackIsCompleteBeforeTheEnvironmentsItAsksForStart() {
        String name = "provisioned-" + UUID.randomUUID();
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint);
                LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            stacks.createStack(request -> request.stackName(name).templateBody("""
                    {"Resources": {
                      "Function": {"Type": "AWS::Lambda::Function", "Properties": {
                        "FunctionName": "%1$s", "Runtime": "nodejs20.x", "Handler": "index.handler", "Timeout": 30,
                        "Role": "arn:aws:iam::%2$s:role/any",
                        "Code": {"ZipFile": "exports.handler = async () => process.env.AWS_LAMBDA_INITIALIZATION_TYPE === 'provisioned-concurrency';"}}},
                      "Version": {"Type": "AWS::Lambda::Version", "Properties": {"FunctionName": {"Ref": "Function"}}},
                      "Alias": {"Type": "AWS::Lambda::Alias", "Properties": {
                        "Name": "live", "FunctionName": {"Ref": "Function"},
                        "FunctionVersion": {"Fn::GetAtt": ["Version", "Version"]},
                        "ProvisionedConcurrencyConfig": {"ProvisionedConcurrentExecutions": %3$d}}}}}
                    """.formatted(name, ACCOUNT, PROVISIONED)));

            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100)).until(() ->
                    !"CREATE_IN_PROGRESS".equals(stack(stacks, name).stackStatusAsString()));
            assertEquals("CREATE_COMPLETE", stack(stacks, name).stackStatusAsString());
            assertPublishedNumber(lambda, name);
            assertEquals(1000 - PROVISIONED, lambda.getAccountSettings().accountLimit().unreservedConcurrentExecutions());
            await("a call that runs in the provisioned environment").atMost(Duration.ofSeconds(60))
                    .pollInterval(Duration.ofMillis(200)).until(() -> "true".equals(lambda.invoke(request -> request
                            .functionName(name).qualifier("live")).payload().asUtf8String()));
            assertPublishedNumber(lambda, name);

            stacks.deleteStack(request -> request.stackName(name));
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                    assertEquals(1000, lambda.getAccountSettings().accountLimit().unreservedConcurrentExecutions()));
        }
    }

    private static Stack stack(CloudFormationClient stacks, String name) {
        return stacks.describeStacks(request -> request.stackName(name)).stacks().getFirst();
    }

    private static void assertPublishedNumber(LambdaClient lambda, String name) {
        GetProvisionedConcurrencyConfigResponse published = lambda.getProvisionedConcurrencyConfig(request -> request
                .functionName(name).qualifier("live"));
        assertEquals(ProvisionedConcurrencyStatusEnum.READY, published.status());
        assertEquals(PROVISIONED, published.requestedProvisionedConcurrentExecutions());
        assertEquals(PROVISIONED, published.allocatedProvisionedConcurrentExecutions());
        assertEquals(PROVISIONED, published.availableProvisionedConcurrentExecutions());
    }
}
