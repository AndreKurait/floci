package io.floci.aws.services.cloudformation;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.UUID;

import static io.floci.aws.testing.CfnRequests.cfn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A real handler whose process dies in its first attempt: Lambda repeats the invocation, and the stack completes. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class CloudFormationCustomResourceRetryDockerNightlyIntegrationTest {

    /** The parameter is there from the second attempt on, and for the Delete. */
    private static final String TEMPLATE = """
            {"Resources": {
              "Role": {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": {
                "Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}}},
              "Handler": {"Type": "AWS::Lambda::Function", "Properties": {
                "Runtime": "python3.13", "Handler": "index.handler", "Timeout": 30,
                "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                "Code": {"ZipFile": {"Fn::Join": ["\\n", [
                  "import os, boto3, cfnresponse",
                  "def handler(event, context):",
                  "    ssm = boto3.client('ssm')",
                  "    try:",
                  "        ssm.put_parameter(Name='/%1$s', Value='tried', Type='String')",
                  "    except ssm.exceptions.ParameterAlreadyExists:",
                  "        return cfnresponse.send(event, context, cfnresponse.SUCCESS, {}, 'answered-later')",
                  "    os._exit(1)"]]}}}},
              "Custom": {"Type": "Custom::Flaky", "Properties": {"ServiceToken": {"Fn::GetAtt": ["Handler", "Arn"]}}}
            }}
            """;

    @Inject
    DockerClient docker;

    @Inject
    CloudFormationService cloudFormation;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(docker), "Docker must be available for the custom resource's function");
    }

    @Test
    void aHandlerThatDiesInItsFirstAttemptIsInvokedAgain() {
        String name = "flaky-handler-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> CfnStackWaits.deleteStack(name, null, Duration.ofSeconds(60)));
        cfn("CreateStack", name)
            .formParam("TemplateBody", TEMPLATE.formatted(name))
            .formParam("Capabilities.member.1", "CAPABILITY_IAM")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatusWithin(name, "CREATE_COMPLETE", Duration.ofSeconds(120));
        StackResource custom = cloudFormation.describeStackResources(name, "us-east-1").stream()
                .filter(resource -> "Custom".equals(resource.getLogicalId())).findFirst().orElseThrow();
        assertEquals("answered-later", custom.getPhysicalId());
    }
}
