package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionEventInvokeConfigResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An event invoke configuration that a function version already has is not the stack's to take: a create, or a
 * move onto that version, is refused and the configuration is left as it was, whether the stack rolls back or is
 * deleted afterwards.
 */
@QuarkusTest
class LambdaEventInvokeConfigTakenCfnIntegrationTest {

    /** Registered first, so the stack that uses the function is deleted before the function's. */
    @RegisterExtension
    final CfnTestStack functionStack = new CfnTestStack("cfn-eic-fn");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-eic-taken");

    private static final String FUNCTION_TEMPLATE = """
            {"Resources": {
              "Role": {"Type": "AWS::IAM::Role", "Properties": {
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}}},
              "Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                "Runtime": "python3.12", "Handler": "index.handler", "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                "Code": {"ZipFile": "def handler(e, c): return 'ok'"}}},
              "Ver": {"Type": "AWS::Lambda::Version", "Properties": {"FunctionName": {"Ref": "Fn"}}}},
             "Outputs": {"Name": {"Value": {"Ref": "Fn"}}, "Version": {"Value": {"Fn::GetAtt": ["Ver", "Version"]}}}}
            """;

    private static final String CONFIG_TEMPLATE = """
            {"Resources": {"Config": {"Type": "AWS::Lambda::EventInvokeConfig", "Properties": {
              "FunctionName": "%s", "Qualifier": "%s", "MaximumRetryAttempts": 0}}}}
            """;

    private LambdaClient lambda() {
        return stack.client(LambdaClient.builder());
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private void configure(String function, String qualifier, int retries) {
        lambda().putFunctionEventInvokeConfig(request -> request.functionName(function).qualifier(qualifier)
                .maximumRetryAttempts(retries));
    }

    private int retries(String function, String qualifier) {
        GetFunctionEventInvokeConfigResponse found = lambda().getFunctionEventInvokeConfig(request -> request
                .functionName(function).qualifier(qualifier));
        return found.maximumRetryAttempts();
    }

    // Catches: a stack create that puts over a configuration that was there and counts it as its own.
    @Test
    void aCreateNamingAConfiguredVersionIsRefusedAndTheConfigurationIsLeftAsItWas() {
        Stack made = functionStack.create(FUNCTION_TEMPLATE);
        String function = CfnStackWaits.output(made, "Name");
        configure(function, "$LATEST", 2);

        CfnStackWaits.createStack(cloudFormation(), stack.name(), CONFIG_TEMPLATE.formatted(function, "$LATEST"),
                "ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
        assertEquals(2, retries(function, "$LATEST"));
        CfnStackWaits.deleteStack(cloudFormation(), stack.name());
        assertEquals(2, retries(function, "$LATEST"));
    }

    // Catches: a stack update that moves the configuration onto one that was there and counts it as its own.
    @Test
    void aMoveOntoAConfiguredVersionIsRefusedAndBothConfigurationsAreLeftAsTheyWere() {
        Stack made = functionStack.create(FUNCTION_TEMPLATE);
        String function = CfnStackWaits.output(made, "Name");
        String version = CfnStackWaits.output(made, "Version");
        configure(function, version, 2);
        stack.create(CONFIG_TEMPLATE.formatted(function, "$LATEST"));
        assertEquals(0, retries(function, "$LATEST"));

        stack.update(CONFIG_TEMPLATE.formatted(function, version), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
        assertEquals(2, retries(function, version));
        assertEquals(0, retries(function, "$LATEST"));
        CfnStackWaits.deleteStack(cloudFormation(), stack.name());
        assertEquals(2, retries(function, version));
    }
}
