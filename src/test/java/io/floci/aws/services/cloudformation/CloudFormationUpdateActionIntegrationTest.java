package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** An update needs an action that writes the property it changes: the right to change another one is not enough. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUpdateActionIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PASS = allow("iam:PassRole");

    @Test
    void aFunctionGetsOtherCodeOnlyFromWhoMayChangeItsCode() {
        String role = EnforcementFixtures.createLambdaRole(cleanup, port(), account);
        deploy("CreateStack", root, function(role, "one", 128, ""), "CREATE_COMPLETE");

        assertUpdateRefused(function(role, "two", 128, ""), "lambda:UpdateFunctionCode",
                allow("lambda:PutFunctionConcurrency", "lambda:UpdateFunctionConfiguration", "lambda:TagResource"));
        assertUpdateRefused(function(role, "one", 256, ""), "lambda:UpdateFunctionConfiguration",
                allow("lambda:PutFunctionConcurrency", "lambda:UpdateFunctionCode"));
        assertUpdateRefused(function(role, "two", 256, ""), "lambda:UpdateFunctionCode",
                allow("lambda:UpdateFunctionConfiguration"));

        // What allowed the change allows taking it back, and nothing else is asked for.
        String code = allow("lambda:UpdateFunctionCode");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, code),
                function(role, "two", 128, CfnStackWaits.failingResourceAfter("Function")),
                "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, code), function(role, "two", 128, ""), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, allow("lambda:UpdateFunctionConfiguration")),
                function(role, "two", 256, ""), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aStackSetGetsAnotherTemplateOnlyFromWhoMayUpdateIt() {
        deploy("CreateStack", root, stackSet("SQS::Queue"), "CREATE_COMPLETE");

        assertUpdateRefused(stackSet("SNS::Topic"), "cloudformation:UpdateStackSet",
                "{\"Effect\": \"Deny\", \"Action\": \"cloudformation:UpdateStackSet\", \"Resource\": \"*\"}");

        deploy("UpdateStack", caller(STACKS_ONLY, PASS), stackSet("SNS::Topic"), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private void assertUpdateRefused(String template, String action, String statement) {
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, statement), template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("perform: " + action));
    }

    private String function(String role, String code, int memory, String more) {
        return """
                {"Resources": {"Function": {"Type": "AWS::Lambda::Function", "Properties": {
                  "Runtime": "python3.13", "Handler": "index.handler", "Role": "%s", "MemorySize": %d,
                  "Code": {"ZipFile": "def handler(event, context): return '%s'"}}}%s}}"""
                .formatted(role, memory, code, more);
    }

    private String stackSet(String type) {
        return """
                {"Resources": {"Set": {"Type": "AWS::CloudFormation::StackSet", "Properties": {
                  "StackSetName": "set-%s", "PermissionModel": "SELF_MANAGED",
                  "TemplateBody": "{\\"Resources\\": {\\"Made\\": {\\"Type\\": \\"AWS::%s\\"}}}"}}}}"""
                .formatted(suffix, type);
    }
}
