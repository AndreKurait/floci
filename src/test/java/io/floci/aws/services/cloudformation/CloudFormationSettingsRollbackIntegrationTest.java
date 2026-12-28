package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionUrlConfigResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stack update that fails on a later resource gives the ones it changed in place what they had before. */
@QuarkusTest
class CloudFormationSettingsRollbackIntegrationTest {

    private static final String ROLLED_BACK = "UPDATE_ROLLBACK_COMPLETE";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-undo");

    @Test
    void aSecretHasItsFormerValueAgain() {
        String template = """
                {"Resources": {"Secret": {"Type": "AWS::SecretsManager::Secret", "Properties": {%s}}%s},
                 "Outputs": {"Arn": {"Value": {"Ref": "Secret"}}}}
                """;
        Stack created = stack.create(template.formatted("""
                "SecretString": "one", "Description": "first", "Tags": [{"Key": "stage", "Value": "one"}]""", ""));
        String arn = CfnStackWaits.output(created, "Arn");
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        String version = secrets.getSecretValue(r -> r.secretId(arn)).versionId();

        stack.update(template.formatted("""
                "SecretString": "two", "Tags": [{"Key": "stage", "Value": "two"}, {"Key": "added", "Value": "y"}]""",
                CfnStackWaits.failingResourceAfter("Secret")), ROLLED_BACK);

        GetSecretValueResponse value = secrets.getSecretValue(r -> r.secretId(arn));
        DescribeSecretResponse secret = secrets.describeSecret(r -> r.secretId(arn));
        assertAll(
                () -> assertEquals("one", value.secretString()),
                () -> assertEquals(version, value.versionId()),
                () -> assertEquals("first", secret.description()),
                () -> assertEquals(Map.of("stage", "one"), secret.tags().stream()
                        .filter(tag -> !tag.key().startsWith("aws:"))
                        .collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value()))));
    }

    @Test
    void aFunctionUrlMovedToAnotherFunctionIsBackOnTheFormer() {
        String first = stack.name() + "-1";
        String second = stack.name() + "-2";
        stack.create(functions(first, second, first, "NONE", ""));
        LambdaClient lambda = stack.client(LambdaClient.builder());
        String url = lambda.getFunctionUrlConfig(r -> r.functionName(first)).functionUrl();

        stack.update(functions(first, second, second, "AWS_IAM", CfnStackWaits.failingResourceAfter("Url")),
                ROLLED_BACK);

        GetFunctionUrlConfigResponse held = lambda.getFunctionUrlConfig(r -> r.functionName(first));
        assertEquals(url, held.functionUrl());
        assertEquals("NONE", held.authTypeAsString());
        assertThrows(ResourceNotFoundException.class,
                () -> lambda.getFunctionUrlConfig(r -> r.functionName(second)));

        stack.update(functions(first, second, second, "AWS_IAM", ""), "UPDATE_COMPLETE");

        assertEquals("AWS_IAM", lambda.getFunctionUrlConfig(r -> r.functionName(second)).authTypeAsString());
        assertThrows(ResourceNotFoundException.class,
                () -> lambda.getFunctionUrlConfig(r -> r.functionName(first)));
    }

    private static String functions(String first, String second, String target, String authType, String later) {
        String function = """
                {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%s", "Handler": "index.handler",
                  "Runtime": "nodejs22.x", "Role": "arn:aws:iam::000000000000:role/lambda-role",
                  "Code": {"ZipFile": "exports.handler = async () => 1;"}}}""";
        return """
                {"Resources": {"First": %s, "Second": %s,
                  "Url": {"Type": "AWS::Lambda::Url", "DependsOn": ["First", "Second"],
                    "Properties": {"TargetFunctionArn": "%s", "AuthType": "%s"}}%s}}
                """.formatted(function.formatted(first), function.formatted(second), target, authType, later);
    }

    @Test
    void anInstanceHasItsFormerSettingsAgain() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.61.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.61.1.0/24"}},
                  "One": {"Type": "AWS::EC2::SecurityGroup",
                    "Properties": {"GroupDescription": "one", "VpcId": {"Ref": "Vpc"}}},
                  "Two": {"Type": "AWS::EC2::SecurityGroup",
                    "Properties": {"GroupDescription": "two", "VpcId": {"Ref": "Vpc"}}},
                  "Server": {"Type": "AWS::EC2::Instance", "Properties": {
                    "ImageId": "ami-12345678", "SubnetId": {"Ref": "Subnet"}, %s}}%s},
                 "Outputs": {"Id": {"Value": {"Ref": "Server"}}, "One": {"Value": {"Fn::GetAtt": ["One", "GroupId"]}}}}
                """;
        Stack created = stack.create(template.formatted("""
                "InstanceType": "t3.micro", "UserData": "b25l", "SecurityGroupIds": [{"Ref": "One"}],
                "Tags": [{"Key": "stage", "Value": "one"}]""", ""));
        String id = CfnStackWaits.output(created, "Id");

        stack.update(template.formatted("""
                "InstanceType": "t3.small", "UserData": "dHdv", "SecurityGroupIds": [{"Ref": "Two"}],
                "Monitoring": true, "SourceDestCheck": false, "InstanceInitiatedShutdownBehavior": "terminate",
                "Tags": [{"Key": "stage", "Value": "two"}, {"Key": "added", "Value": "y"}]""",
                CfnStackWaits.failingResourceAfter("Server")), ROLLED_BACK);

        Ec2Client ec2 = stack.client(Ec2Client.builder());
        Instance instance = ec2.describeInstances(r -> r.instanceIds(id)).reservations().getFirst()
                .instances().getFirst();
        assertAll(
                () -> assertEquals("t3.micro", instance.instanceTypeAsString()),
                () -> assertEquals("b25l", ec2.describeInstanceAttribute(r -> r.instanceId(id)
                        .attribute(InstanceAttributeName.USER_DATA)).userData().value()),
                () -> assertEquals(List.of(CfnStackWaits.output(created, "One")),
                        instance.securityGroups().stream().map(GroupIdentifier::groupId).toList()),
                () -> assertEquals("disabled", instance.monitoring().stateAsString()),
                () -> assertEquals(true, instance.sourceDestCheck()),
                () -> assertEquals("stop", ec2.describeInstanceAttribute(r -> r.instanceId(id)
                        .attribute(InstanceAttributeName.INSTANCE_INITIATED_SHUTDOWN_BEHAVIOR))
                        .instanceInitiatedShutdownBehavior().value()),
                () -> assertEquals("one", tag(instance, "stage")),
                () -> assertNull(tag(instance, "added")),
                () -> assertEquals(InstanceStateName.RUNNING, instance.state().name()));
    }

    private static String tag(Instance instance, String key) {
        return instance.tags().stream().filter(tag -> key.equals(tag.key())).map(Tag::value).findFirst()
                .orElse(null);
    }
}
