package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionConfigurationResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a failed update of an {@code AWS::Lambda::Function} leaves on the function once the stack rolls back. */
@QuarkusTest
class CloudFormationLambdaFunctionRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "RoleA": {"Type": "AWS::IAM::Role", "Properties": {
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "RoleB": {"Type": "AWS::IAM::Role", "Properties": {
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                "FunctionName": "%1$s-fn", "Runtime": "python3.12", "Handler": "index.handler",
                "Role": {"Fn::GetAtt": ["%2$s", "Arn"]}, "Timeout": %3$d, "MemorySize": %4$d,
                "Description": "%5$s", "Environment": {"Variables": %6$s},
                "Code": {"ZipFile": "def handler(e, c): return '%5$s'"},
                "Tags": %7$s%8$s
              }}%9$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lambda-fn-rollback");

    private String original() {
        return TEMPLATE.formatted(stack.name(), "RoleA", 10, 256, "original", "{\"A\": \"one\"}",
                "[{\"Key\": \"team\", \"Value\": \"a\"}, {\"Key\": \"stage\", \"Value\": \"prod\"}]",
                ", \"ReservedConcurrentExecutions\": 3", "");
    }

    private String attempted(String laterResource) {
        return TEMPLATE.formatted(stack.name(), "RoleB", 30, 512, "attempted", "{\"A\": \"two\", \"B\": \"three\"}",
                "[{\"Key\": \"team\", \"Value\": \"b\"}, {\"Key\": \"added\", \"Value\": \"yes\"}]", "", laterResource);
    }

    @Test
    void failedUpdateThatOnlyChangesTheHandlerGivesTheFunctionItsCodeBack() {
        stack.create(original());
        LambdaClient lambda = stack.client(LambdaClient.builder());
        GetFunctionConfigurationResponse before = lambda.getFunctionConfiguration(request -> request.functionName(stack.name() + "-fn"));

        stack.update(TEMPLATE.formatted(stack.name(), "RoleA", 10, 256, "original", "{\"A\": \"one\"}",
                "[{\"Key\": \"team\", \"Value\": \"a\"}, {\"Key\": \"stage\", \"Value\": \"prod\"}]",
                ", \"ReservedConcurrentExecutions\": 3", CfnStackWaits.failingResourceAfter("Fn"))
                .replace("index.handler", "main.handler"), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that compared the function's code only when the template's Code differs, which left
        // the code the attempted Handler gave the function (the zip names the file after it) and still reported
        // UPDATE_ROLLBACK_COMPLETE.
        GetFunctionConfigurationResponse after = lambda.getFunctionConfiguration(request -> request.functionName(stack.name() + "-fn"));
        assertEquals("index.handler", after.handler());
        assertEquals(before.codeSha256(), after.codeSha256());
    }

    @Test
    void failedUpdateGivesTheFunctionItsRoleConfigurationCodeAndTagsBack() {
        stack.create(original());
        LambdaClient lambda = stack.client(LambdaClient.builder());
        GetFunctionConfigurationResponse before = lambda.getFunctionConfiguration(request -> request.functionName(stack.name() + "-fn"));

        stack.update(attempted(CfnStackWaits.failingResourceAfter("Fn")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that failed with "Rollback is not implemented for AWS::Lambda::Function", or one
        // that left the function on the role, code, settings and tags the update gave it.
        GetFunctionConfigurationResponse after = lambda.getFunctionConfiguration(request -> request.functionName(stack.name() + "-fn"));
        assertEquals(before.role(), after.role());
        assertEquals(10, after.timeout());
        assertEquals(256, after.memorySize());
        assertEquals("original", after.description());
        assertEquals(Map.of("A", "one"), after.environment().variables());
        assertEquals(before.codeSha256(), after.codeSha256());
        assertEquals(Map.of("team", "a", "stage", "prod"),
                lambda.listTags(request -> request.resource(after.functionArn())).tags());
        assertEquals(3, lambda.getFunctionConcurrency(request -> request.functionName(stack.name() + "-fn"))
                .reservedConcurrentExecutions());
    }
}
