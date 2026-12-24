package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * With IAM enforcement on, a stack encrypts the filter criteria of an event source mapping with a customer managed key,
 * or takes the key away, as whoever runs the stack operation: the stack's own role or, without one, the caller.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEventSourceMappingKeyIntegrationTest {

    private static final String ACCOUNT = "741681410051";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"cloudformation:*\",\"lambda:*\","
            + "\"kms:*\",\"iam:PassRole\"],\"Resource\":\"*\"}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String stack;
    private String role;
    private String key;

    @BeforeEach
    void prepare() {
        stack = "cfn-filter-key-" + suffix();
        role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", stack,
                IamTestPolicies.LAMBDA_TRUST_POLICY,
                policy("{\"Effect\":\"Allow\",\"Action\":\"kinesis:*\",\"Resource\":\"*\"}"));
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            key = kms.createKey(r -> r.description("filter criteria")).keyMetadata().arn();
        }
        cleanup.register(() -> asRoot(client -> CfnStackWaits.deleteStack(client, stack)));
    }

    @Test
    void theCallerHasToBeAllowedToEncryptWithTheKey() {
        asUser(denied("kms:GenerateDataKey"), client -> {
            CfnStackWaits.createStack(client, stack, template(key, "order"), "ROLLBACK_COMPLETE");
            assertRefused("kms:GenerateDataKey");
        });
        assertEquals(List.of(), mappings());
    }

    @Test
    void theStacksRoleIsAskedInPlaceOfTheCaller() {
        String stackRole = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "cfn-filter-key-role-" + suffix(), "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}",
                policy(ALLOW_ALL));
        asUser(denied("kms:*"), client -> {
            client.createStack(r -> r.stackName(stack).roleARN(stackRole).templateBody(template(key, "order")));
            CfnStackWaits.awaitStatus(client, stack, "CREATE_COMPLETE");
        });
        assertEquals(key, mappings().getFirst().kmsKeyArn());
    }

    @Test
    void anUpdateSetsTheKeyAndTakesItAway() {
        asRoot(client -> CfnStackWaits.createStack(client, stack, template(null, "order"), "CREATE_COMPLETE"));
        asUser(denied("kms:DescribeKey"), client -> {
            CfnStackWaits.updateStack(client, stack, template(key, "order"), "UPDATE_ROLLBACK_COMPLETE");
            assertRefused("kms:DescribeKey");
        });
        assertNull(mappings().getFirst().kmsKeyArn());

        asUser(policy(ALLOW_ALL), client -> {
            CfnStackWaits.updateStack(client, stack, template(key, "order"), "UPDATE_COMPLETE");
            assertEquals(key, mappings().getFirst().kmsKeyArn());
            CfnStackWaits.updateStack(client, stack, template(null, "order"), "UPDATE_COMPLETE");
        });
        assertNull(mappings().getFirst().kmsKeyArn());
    }

    /**
     * A statement on {@code lambda:FunctionArn}, the function a mapping is associated with, holds for a stack as for
     * the same request made directly: the one the template names, also in an update, and the one the stored mapping has.
     */
    @Test
    void theCallerHasToBeAllowedForTheFunctionOfTheMapping() {
        asUser(deniedForFunction("lambda:CreateEventSourceMapping"), client -> {
            CfnStackWaits.createStack(client, stack, template(null, "order"), "ROLLBACK_COMPLETE");
            assertRefused("lambda:CreateEventSourceMapping");
            CfnStackWaits.deleteStack(client, stack);
        });
        assertEquals(List.of(), mappings());

        asRoot(client -> CfnStackWaits.createStack(client, stack, template(null, "order"), "CREATE_COMPLETE"));
        asUser(deniedForFunction("lambda:UpdateEventSourceMapping"), client -> {
            CfnStackWaits.updateStack(client, stack, template(null, "invoice"), "UPDATE_ROLLBACK_COMPLETE");
            assertRefused("lambda:UpdateEventSourceMapping");
        });
        String moved = stack + "-moved";
        asUser(deniedForFunction("lambda:UpdateEventSourceMapping", moved), client -> {
            CfnStackWaits.updateStack(client, stack, template(null, "order").replace(
                    "\"FunctionName\": {\"Ref\": \"Fn\"}", "\"FunctionName\": \"" + moved + "\""),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertRefused("lambda:UpdateEventSourceMapping");
        });
        asUser(deniedForFunction("lambda:DeleteEventSourceMapping"), client -> {
            client.deleteStack(r -> r.stackName(stack));
            CfnStackWaits.awaitStatus(client, stack, "DELETE_FAILED");
        });
        assertEquals(1, mappings().size());
    }

    private String template(String key, String type) {
        return """
                {"Resources": {
                  "Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                    "FunctionName": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                    "Code": {"ZipFile": "exports.handler = async () => 'ok';"}}},
                  "Mapping": {"Type": "AWS::Lambda::EventSourceMapping", "Properties": {
                    "FunctionName": {"Ref": "Fn"}, "Enabled": false, "StartingPosition": "LATEST", %s
                    "EventSourceArn": "arn:aws:kinesis:us-east-1:%s:stream/orders",
                    "FilterCriteria": {"Filters": [{"Pattern": "{\\"data\\":{\\"type\\":[\\"%s\\"]}}"}]}}}}}
                """.formatted(stack, role, key == null ? "" : "\"KmsKeyArn\": \"" + key + "\",", ACCOUNT, type);
    }

    private List<EventSourceMappingConfiguration> mappings() {
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            return lambda.listEventSourceMappings(r -> r.functionName(stack)).eventSourceMappings();
        }
    }

    private void assertRefused(String action) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString(action));
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    private String denied(String action) {
        return policy(ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\"}");
    }

    private String deniedForFunction(String action) {
        return deniedForFunction(action, stack);
    }

    private static String deniedForFunction(String action, String function) {
        return policy(ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"lambda:FunctionArn\":\"arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + function
                + "\"}}}");
    }

    private void asRoot(Consumer<CloudFormationClient> body) {
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION,
                endpoint)) {
            body.accept(client);
        }
    }

    private void asUser(String policy, Consumer<CloudFormationClient> body) {
        String name = "cfn-filter-key-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), REGION, endpoint)) {
            body.accept(client);
        }
    }
}
