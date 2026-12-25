package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.lambda.model.UpdateRuntimeOn;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An AWS::Lambda::Version whose FunctionName moves to another function is replaced by a version of that one. */
@QuarkusTest
class CloudFormationLambdaVersionReplacementIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String FUNCTION = """
            "%1$s": {"Type": "AWS::Lambda::Function", "Properties": {
              "FunctionName": "%2$s", "Runtime": "python3.12", "Handler": "index.handler",
              "Role": "arn:aws:iam::000000000000:role/lambda-role",
              "Code": {"ZipFile": "def handler(event, context):\\n    return '%2$s'\\n"}}},
            """;

    private final String suffix = Long.toString(System.nanoTime(), 36);
    private final String stack = "cfn-version-replace-" + suffix;
    private final String from = "version-from-" + suffix;
    private final String to = "version-to-" + suffix;

    private CloudFormationClient cfn;
    private LambdaClient lambda;

    @BeforeEach
    void publishAVersionOfTheFirstFunction() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1);
        CfnStackWaits.createStack(cfn, stack, template("", "From", "first", ""), "CREATE_COMPLETE");
        assertVersions(from, "1");
    }

    @AfterEach
    void deleteTheStack() {
        try (CloudFormationClient stacks = cfn; LambdaClient functions = lambda) {
            CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
            CfnStackWaits.deleteStack(stacks, stack);
        }
    }

    @Test
    void theVersionOfTheFormerFunctionIsDeletedOnceTheUpdateCommits() {
        CfnStackWaits.updateStack(cfn, stack, template("", "To", "first", ""), "UPDATE_COMPLETE");

        assertVersions(from);
        assertVersions(to, "1");
        assertStackHas(to);
    }

    @Test
    void theVersionOfTheFormerFunctionIsRetainedWhereTheTemplateSaysSo() {
        CfnStackWaits.updateStack(cfn, stack,
                template("\"UpdateReplacePolicy\": \"Retain\",", "To", "first", ""), "UPDATE_COMPLETE");

        assertVersions(from, "1");
        assertVersions(to, "1");
        assertStackHas(to);
    }

    @Test
    void aRollbackDeletesTheNewVersionAndKeepsTheFormerOne() {
        CfnStackWaits.updateStack(cfn, stack,
                template("", "To", "first", CfnStackWaits.failingResourceAfter("Version")), "UPDATE_ROLLBACK_COMPLETE");

        assertVersions(from, "1");
        assertVersions(to);
        assertStackHas(from);
    }

    /** Publishing gives the version that is there when the function has not changed since. */
    @Test
    void aRollbackLeavesAVersionTheUpdateDidNotPublish() {
        lambda.publishVersion(request -> request.functionName(to).description("first"));

        CfnStackWaits.updateStack(cfn, stack,
                template("", "To", "first", CfnStackWaits.failingResourceAfter("Version")), "UPDATE_ROLLBACK_COMPLETE");

        assertVersions(from, "1");
        assertVersions(to, "1");
        assertStackHas(from);
    }

    @Test
    void aVersionTheUpdateKeptNeedsNoRollback() {
        CfnStackWaits.updateStack(cfn, stack,
                template("", "From", "second", CfnStackWaits.failingResourceAfter("Version")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertVersions(from, "1");
        assertStackHas(from);
    }

    /** Another version of the stack is given the one that is there, as its function has not changed since. */
    @Test
    void aVersionAnotherResourceNamesByNowStays() {
        CfnStackWaits.updateStack(cfn, stack, template("", "To", "first", other()), "UPDATE_COMPLETE");

        assertVersions(from, "1");
        assertVersions(to, "1");
        assertStackHas(to);
        assertStackHas("Other", from);

        CfnStackWaits.updateStack(cfn, stack, template("", "From", "first", ""), "UPDATE_COMPLETE");

        assertVersions(from, "1");
        assertVersions(to);
        assertStackHas(from);
    }

    @Test
    void aVersionGivenToASecondResourceStaysWhenThatOneIsRolledBack() {
        CfnStackWaits.updateStack(cfn, stack,
                template("", "From", "first", other() + CfnStackWaits.failingResourceAfter("Other")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertVersions(from, "1");
        assertStackHas(from);
    }

    @Test
    void theRollbackOfACreateLeavesAVersionThatWasThere() {
        lambda.publishVersion(request -> request.functionName(to).description("first"));
        String second = stack + "-second";

        CfnStackWaits.createStack(cfn, second, """
                {"Resources": {"Version": {"Type": "AWS::Lambda::Version", "Properties": {
                  "FunctionName": "%s", "Description": "first"}}%s}}
                """.formatted(to, CfnStackWaits.failingResourceAfter("Version")), "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(cfn, second);

        assertVersions(to, "1");
    }

    @Test
    void theRollbackOfACreateGivesAVersionThatWasThereItsRuntimeSettingsBack() {
        lambda.publishVersion(request -> request.functionName(to).description("first"));
        lambda.putRuntimeManagementConfig(request -> request.functionName(to).qualifier("1")
                .updateRuntimeOn(UpdateRuntimeOn.FUNCTION_UPDATE));
        String second = stack + "-second";

        CfnStackWaits.createStack(cfn, second, """
                {"Resources": {"Version": {"Type": "AWS::Lambda::Version", "Properties": {
                  "FunctionName": "%s", "Description": "first", "RuntimePolicy": {"UpdateRuntimeOn": "Auto"}}}%s}}
                """.formatted(to, CfnStackWaits.failingResourceAfter("Version")), "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(cfn, second);

        assertVersions(to, "1");
        assertEquals(UpdateRuntimeOn.FUNCTION_UPDATE, lambda.getRuntimeManagementConfig(request -> request
                .functionName(to).qualifier("1")).updateRuntimeOn());
    }

    private static String other() {
        return """
                ,
                "Other": {"Type": "AWS::Lambda::Version", "DependsOn": ["Version"], "Properties": {
                  "FunctionName": {"Ref": "From"}, "Description": "first"}}""";
    }

    private void assertVersions(String function, String... published) {
        assertEquals(List.of(published), lambda.listVersionsByFunction(request -> request.functionName(function))
                .versions().stream().map(FunctionConfiguration::version).filter(version -> !"$LATEST".equals(version))
                .toList());
    }

    private void assertStackHas(String function) {
        assertStackHas("Version", function);
    }

    private void assertStackHas(String resource, String function) {
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:" + function + ":1",
                cfn.describeStackResource(request -> request.stackName(stack).logicalResourceId(resource))
                        .stackResourceDetail().physicalResourceId());
    }

    private String template(String policy, String function, String description, String later) {
        return "{\"Resources\": {" + FUNCTION.formatted("From", from) + FUNCTION.formatted("To", to) + """
                "Version": {"Type": "AWS::Lambda::Version", %s"DependsOn": ["From", "To"], "Properties": {
                  "FunctionName": {"Ref": "%s"}, "Description": "%s"}}%s}}
                """.formatted(policy, function, description, later);
    }
}
