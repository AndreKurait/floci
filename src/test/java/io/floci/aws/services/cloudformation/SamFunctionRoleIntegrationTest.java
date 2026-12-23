package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionUrlAuthType;
import software.amazon.awssdk.services.lambda.model.GetFunctionConfigurationResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.floci.aws.testing.AwsTestClients.create;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The policies, boundary, dead-letter queue and URL of a SAM function are in place while its template has them. */
@QuarkusTest
class SamFunctionRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SETTINGS = """
                  Policies:
                    - AmazonS3ReadOnlyAccess
                    - SQSSendMessagePolicy: {QueueName: !GetAtt Queue.QueueName}
                    - !If [Never, {Statement: [{Effect: Allow, Action: '*', Resource: '*'}]}, !Ref AWS::NoValue]
                  PermissionsBoundary: !Ref Limit
                  RolePath: /team/
                  Tags: {team: data}
                  Tracing: Active
                  DeadLetterQueue: {Type: SQS, TargetArn: !GetAtt Queue.Arn}
                  FunctionUrlConfig: {AuthType: NONE, Cors: {AllowOrigins: ['*']}}
            """;

    @Inject
    CloudFormationService cloudFormationService;

    private final String stackName = "sam-function-role-" + UUID.randomUUID();

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void theRoleAndTheUrlFollowTheTemplate() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             LambdaClient lambda = create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = create(IamClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template(SETTINGS))
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND, Capability.CAPABILITY_IAM));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

            String function = physicalId("Fn");
            Role role = iam.getRole(request -> request.roleName(physicalId("FnRole"))).role();
            assertEquals("/team/", role.path());
            assertEquals(physicalId("Limit"), role.permissionsBoundary().permissionsBoundaryArn());
            assertEquals(List.of("SAM", "data"), role.tags().stream()
                    .filter(tag -> List.of("lambda:createdBy", "team").contains(tag.key())).map(tag -> tag.value())
                    .sorted().toList());
            assertEquals(List.of("AWSLambdaBasicExecutionRole", "AWSXrayWriteOnlyAccess", "AmazonS3ReadOnlyAccess"),
                    attachedPolicies(iam));
            assertEquals(List.of("DeadLetterQueuePolicy", "FnRolePolicy1"), iam.listRolePolicies(
                    request -> request.roleName(role.roleName())).policyNames().stream().sorted().toList());
            String document = URLDecoder.decode(iam.getRolePolicy(request -> request.roleName(role.roleName())
                    .policyName("FnRolePolicy1")).policyDocument(), StandardCharsets.UTF_8);
            assertTrue(document.contains("\"arn:aws:sqs:us-east-1:" + ACCOUNT + ":" + queueName() + "\""), document);

            GetFunctionConfigurationResponse configuration = lambda.getFunctionConfiguration(
                    request -> request.functionName(function));
            assertTrue(configuration.deadLetterConfig().targetArn().endsWith(":" + queueName()));
            assertEquals("Active", configuration.tracingConfig().modeAsString());
            assertEquals(FunctionUrlAuthType.NONE, lambda.getFunctionUrlConfig(
                    request -> request.functionName(function)).authType());
            String policy = lambda.getPolicy(request -> request.functionName(function)).policy();
            assertTrue(policy.contains("\"lambda:InvokeFunctionUrl\"") && policy.contains("\"lambda:FunctionUrlAuthType\"")
                    && policy.contains("\"lambda:InvokedViaFunctionUrl\""), policy);

            cfn.updateStack(request -> request.stackName(stackName)
                    .templateBody(template("      RolePath: /team/\n"))
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND, Capability.CAPABILITY_IAM));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(List.of("AWSLambdaBasicExecutionRole"), attachedPolicies(iam));
            assertEquals(List.of(), iam.listRolePolicies(request -> request.roleName(role.roleName())).policyNames());
            assertNull(iam.getRole(request -> request.roleName(role.roleName())).role().permissionsBoundary());
            assertThrows(ResourceNotFoundException.class,
                    () -> lambda.getFunctionUrlConfig(request -> request.functionName(function)));
            assertThrows(ResourceNotFoundException.class,
                    () -> lambda.getPolicy(request -> request.functionName(function)));
        }
    }

    private List<String> attachedPolicies(IamClient iam) {
        return iam.listAttachedRolePolicies(request -> request.roleName(physicalId("FnRole"))).attachedPolicies()
                .stream().map(AttachedPolicy::policyName).sorted().toList();
    }

    private String queueName() {
        String url = physicalId("Queue");
        return url.substring(url.lastIndexOf('/') + 1);
    }

    private String physicalId(String logicalId) {
        return stack(cloudFormationService, stackName).getResources().get(logicalId).getPhysicalId();
    }

    private static String template(String settings) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Conditions:
                  Never: !Equals [a, b]
                Resources:
                  Queue: {Type: AWS::SQS::Queue}
                  Limit:
                    Type: AWS::IAM::ManagedPolicy
                    Properties:
                      PolicyDocument:
                        Version: '2012-10-17'
                        Statement: [{Effect: Allow, Action: '*', Resource: '*'}]
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e, c): return {}'
                """ + settings;
    }
}
