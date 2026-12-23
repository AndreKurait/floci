package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::Lambda::Permission} leaves on the functions once the stack rolls back. */
@QuarkusTest
class CloudFormationLambdaPermissionRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Role": {"Type": "AWS::IAM::Role", "Properties": {
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "FnA": {"Type": "AWS::Lambda::Function", "Properties": {
                "FunctionName": "%1$s-a", "Runtime": "python3.12", "Handler": "index.handler",
                "Role": {"Fn::GetAtt": ["Role", "Arn"]}, "Code": {"ZipFile": "def handler(e, c): return 'ok'"}
              }},
              "FnB": {"Type": "AWS::Lambda::Function", "Properties": {
                "FunctionName": "%1$s-b", "Runtime": "python3.12", "Handler": "index.handler",
                "Role": {"Fn::GetAtt": ["Role", "Arn"]}, "Code": {"ZipFile": "def handler(e, c): return 'ok'"}
              }},
              "Perm": {"Type": "AWS::Lambda::Permission", "Properties": {
                "FunctionName": {"Ref": "%2$s"}, "Action": "lambda:InvokeFunction",
                "Principal": "%3$s", "SourceArn": "arn:aws:s3:::%4$s"
              }}%5$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lambda-perm-rollback");

    @Test
    void failedUpdateRestoresTheStatementTheStackHadGranted() {
        stack.create(TEMPLATE.formatted(stack.name(), "FnA", "s3.amazonaws.com", "bucket-original", ""));
        LambdaClient lambda = stack.client(LambdaClient.builder());
        assertTrue(policyOf(lambda, "-a").contains("bucket-original"));

        stack.update(TEMPLATE.formatted(stack.name(), "FnA", "sns.amazonaws.com", "bucket-attempted",
                CfnStackWaits.failingResourceAfter("Perm")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a permission rolled back to UPDATE_ROLLBACK_FAILED, or rolled back
        // while the function kept the principal and source the update granted.
        assertPermissionRestoredOn("-a");
        String policy = policyOf(lambda, "-a");
        assertTrue(policy.contains("s3.amazonaws.com") && policy.contains("bucket-original"), policy);
        assertFalse(policy.contains("sns.amazonaws.com") || policy.contains("bucket-attempted"), policy);
    }

    @Test
    void failedUpdateThatMovedThePermissionToAnotherFunctionPutsBothFunctionsBack() {
        stack.create(TEMPLATE.formatted(stack.name(), "FnA", "s3.amazonaws.com", "bucket-original", ""));
        LambdaClient lambda = stack.client(LambdaClient.builder());
        assertEquals("", policyOf(lambda, "-b"));

        stack.update(TEMPLATE.formatted(stack.name(), "FnB", "sns.amazonaws.com", "bucket-attempted",
                CfnStackWaits.failingResourceAfter("Perm")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the grant the update made on the second function, or never put the
        // statement back on the first one, which loses the access its callers had before the update.
        assertPermissionRestoredOn("-a");
        String original = policyOf(lambda, "-a");
        assertTrue(original.contains("s3.amazonaws.com") && original.contains("bucket-original"), original);
        assertEquals("", policyOf(lambda, "-b"));
    }

    private String policyOf(LambdaClient lambda, String functionSuffix) {
        try {
            return lambda.getPolicy(request -> request.functionName(stack.name() + functionSuffix)).policy();
        } catch (ResourceNotFoundException noStatement) {
            return "";
        }
    }

    private void assertPermissionRestoredOn(String functionSuffix) {
        StackResourceDetail resource = stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Perm")).stackResourceDetail();
        // The status the permission had before the update: the provisioner undid the update itself.
        assertEquals("CREATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
        assertEquals(stack.name() + functionSuffix + "|Perm", resource.physicalResourceId());
    }
}
