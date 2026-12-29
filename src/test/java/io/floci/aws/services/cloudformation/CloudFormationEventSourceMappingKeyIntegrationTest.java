package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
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
class CloudFormationEventSourceMappingKeyIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String LAMBDA = allow("lambda:*", "iam:PassRole");
    private static final String KMS = allow("kms:*");

    private String key;
    private String role;

    @BeforeEach
    void prepare() {
        key = EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/" + stack);
        role = EnforcementFixtures.createRole(cleanup, port(), account, "/", stack,
                IamTestPolicies.LAMBDA_TRUST_POLICY, policyOf(allow("kinesis:*")));
    }

    @Test
    void theCallerHasToBeAllowedToEncryptWithTheKey() {
        assertRefused("CreateStack", denied("kms:GenerateDataKey"), template(key, "order"), "kms:GenerateDataKey");
        assertEquals(List.of(), mappings());
    }

    @Test
    void theStacksRoleIsAskedInPlaceOfTheCaller() {
        createAs(denied("kms:*"), template(key, "order"), serviceRole("stack", LAMBDA + "," + KMS));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(key, mappings().getFirst().kmsKeyArn());
    }

    @Test
    void anUpdateSetsTheKeyAndTakesItAway() {
        deploy("CreateStack", root, template(null, "order"), "CREATE_COMPLETE");
        assertRefused("UpdateStack", denied("kms:DescribeKey"), template(key, "order"), "kms:DescribeKey");
        assertNull(mappings().getFirst().kmsKeyArn());

        Map<String, String> user = caller(STACKS_ONLY, LAMBDA, KMS);
        deploy("UpdateStack", user, template(key, "order"), "UPDATE_COMPLETE");
        assertEquals(key, mappings().getFirst().kmsKeyArn());
        deploy("UpdateStack", user, template(null, "order"), "UPDATE_COMPLETE");
        assertNull(mappings().getFirst().kmsKeyArn());
    }

    /**
     * A statement on {@code lambda:FunctionArn}, the function a mapping is associated with, holds for a stack as for
     * the same request made directly: the one the template names, also in an update, and the one the stored mapping has.
     */
    @Test
    void theCallerHasToBeAllowedForTheFunctionOfTheMapping() {
        String template = template(null, "order");
        assertRefused("CreateStack", deniedForFunction("lambda:CreateEventSourceMapping", stack), template,
                "lambda:CreateEventSourceMapping");
        deleteStack(root);
        assertEquals(List.of(), mappings());

        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        assertRefused("UpdateStack", deniedForFunction("lambda:UpdateEventSourceMapping", stack),
                template(null, "invoice"), "lambda:UpdateEventSourceMapping");
        String moved = stack + "-moved";
        assertRefused("UpdateStack", deniedForFunction("lambda:UpdateEventSourceMapping", moved),
                template.replace("\"FunctionName\": {\"Ref\": \"Fn\"}", "\"FunctionName\": \"" + moved + "\""),
                "lambda:UpdateEventSourceMapping");
        cfn("DeleteStack", deniedForFunction("lambda:DeleteEventSourceMapping", stack)).post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertEquals(1, mappings().size());
    }

    private void assertRefused(String operation, Map<String, String> caller, String template, String action) {
        deploy(operation, caller, template, "CreateStack".equals(operation) ? "ROLLBACK_COMPLETE"
                : "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(action));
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
                """.formatted(stack, role, key == null ? "" : "\"KmsKeyArn\": \"" + key + "\",", account, type);
    }

    private List<EventSourceMappingConfiguration> mappings() {
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1)) {
            return lambda.listEventSourceMappings(r -> r.functionName(stack)).eventSourceMappings();
        }
    }

    private Map<String, String> denied(String action) {
        return caller(STACKS_ONLY, LAMBDA, KMS, statement("Deny", action, key));
    }

    private Map<String, String> deniedForFunction(String action, String function) {
        return caller(STACKS_ONLY, LAMBDA, KMS, """
                {"Effect":"Deny","Action":"%s","Resource":"*","Condition":{"StringEquals":{
                  "lambda:FunctionArn":"arn:aws:lambda:us-east-1:%s:function:%s"}}}"""
                .formatted(action, account, function));
    }
}
