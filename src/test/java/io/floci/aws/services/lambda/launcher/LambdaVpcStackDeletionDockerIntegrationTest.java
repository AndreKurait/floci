package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackStatus;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A stack that owns a function and the VPC it runs in, deleted while a call of the function runs. */
@QuarkusTest
@TestProfile(LambdaVpcFirewallDockerIntegrationTest.Enforced.class)
class LambdaVpcStackDeletionDockerIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.75.0.0/16"}},
              "Subnet": {"Type": "AWS::EC2::Subnet",
                         "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.75.1.0/24"}},
              "Group": {"Type": "AWS::EC2::SecurityGroup",
                        "Properties": {"VpcId": {"Ref": "Vpc"}, "GroupDescription": "function"}},
              "Role": {"Type": "AWS::IAM::Role", "Properties": {
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]},
                "ManagedPolicyArns": ["arn:aws:iam::aws:policy/service-role/AWSLambdaVPCAccessExecutionRole"]}},
              "Function": {"Type": "AWS::Lambda::Function", "Properties": {
                "FunctionName": "%s", "Runtime": "nodejs20.x", "Handler": "index.handler", "Timeout": 30,
                "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                "Code": {"ZipFile": "%s"},
                "VpcConfig": {"SubnetIds": [{"Ref": "Subnet"}],
                              "SecurityGroupIds": [{"Fn::GetAtt": ["Group", "GroupId"]}]}}}
            }}
            """;
    private static final String CODE = "exports.handler = event => new Promise(answer => "
            + "setTimeout(() => answer('answered'), event.millis));";

    @Inject DockerClient docker;
    @TestHTTPResource("/") URI endpoint;

    @Test
    void theStackWaitsForTheCallAndThenDeletesTheVpc() throws Exception {
        DockerAvailability.assumeLinuxDocker(docker);
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create("111111111111", "test"));
        String name = "vpc-deletion-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient stacks = CloudFormationClient.builder().endpointOverride(endpoint)
                     .region(Region.US_EAST_1).credentialsProvider(credentials)
                     .httpClientBuilder(UrlConnectionHttpClient.builder()).build();
             LambdaClient lambda = LambdaClient.builder().endpointOverride(endpoint)
                     .region(Region.US_EAST_1).credentialsProvider(credentials)
                     .httpClientBuilder(UrlConnectionHttpClient.builder().socketTimeout(Duration.ofMinutes(2))).build();
             ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor()) {
            String stack = stacks.createStack(request -> request.stackName(name)
                    .templateBody(TEMPLATE.formatted(name, CODE)).capabilities(Capability.CAPABILITY_IAM)).stackId();
            assertEquals(StackStatus.CREATE_COMPLETE, ended(stacks, stack), () -> failures(stacks, stack));
            invoke(lambda, name, 0);

            Future<InvokeResponse> running = caller.submit(() -> invoke(lambda, name, 6000));
            Thread.sleep(2000);
            stacks.deleteStack(request -> request.stackName(stack));

            assertEquals(StackStatus.DELETE_COMPLETE, ended(stacks, stack), () -> failures(stacks, stack));
            InvokeResponse answer = running.get();
            assertNull(answer.functionError());
            assertEquals("\"answered\"", answer.payload().asUtf8String());
        }
    }

    private static InvokeResponse invoke(LambdaClient lambda, String name, int millis) {
        return lambda.invoke(request -> request.functionName(name)
                .payload(SdkBytes.fromUtf8String("{\"millis\": %d}".formatted(millis))));
    }

    private static StackStatus ended(CloudFormationClient stacks, String stack) {
        return await().atMost(Duration.ofMinutes(2)).until(
                () -> stacks.describeStacks(request -> request.stackName(stack)).stacks().getFirst().stackStatus(),
                status -> !status.toString().endsWith("IN_PROGRESS"));
    }

    private static String failures(CloudFormationClient stacks, String stack) {
        return stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> event.resourceStatusAsString().endsWith("FAILED"))
                .map(StackEvent::toString).collect(Collectors.joining("\n"));
    }
}
