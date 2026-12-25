package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * A resource that its previous properties put back loses what only the failed update gave it, also where the first
 * rollback fails and ContinueUpdateRollback does it. The three provisioners each find that in another way: as a
 * property the update declared, in a list it declared, and as a value of the resource that is the declared one.
 */
@QuarkusTest
class CloudFormationContinuedReplayIntegrationTest {

    @InjectSpy
    CfnResourceDispatcher dispatcher;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("continued-replay");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aSubscriptionLosesTheRawDeliveryThatTheUpdateGaveIt() {
        String resources = """
                "Topic": {"Type": "AWS::SNS::Topic"},
                "Queue": {"Type": "AWS::SQS::Queue"},
                "Subject": {"Type": "AWS::SNS::Subscription", "Properties": {"TopicArn": {"Ref": "Topic"},
                  "Protocol": "sqs", "Endpoint": {"Fn::GetAtt": ["Queue", "Arn"]}%s}}""";

        failAndContinue(resources.formatted(""), resources.formatted(", \"RawMessageDelivery\": {\"Ref\": \"Given\"}"),
                "true");

        String subscription = CfnRequests.physicalIdUnauthenticated(stack.name(), "Subject");
        Map<String, String> attributes = stack.client(SnsClient.builder())
                .getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes();
        assertEquals("false", attributes.getOrDefault("RawMessageDelivery", "false"));
    }

    @Test
    void aFunctionLosesTheTagThatTheUpdateGaveIt() {
        String resources = """
                "Subject": {"Type": "AWS::Lambda::Function", "Properties": {"Runtime": "python3.13",
                  "Handler": "index.handler", "Role": "arn:aws:iam::000000000000:role/continued-replay",
                  "Code": {"ZipFile": "def handler(event, context): return 1"},
                  "Tags": [{"Key": "kept", "Value": "1"}%s]}}""";

        failAndContinue(resources.formatted(""),
                resources.formatted(", {\"Key\": {\"Ref\": \"Given\"}, \"Value\": \"2\"}"), "added");

        String function = CfnRequests.physicalIdUnauthenticated(stack.name(), "Subject");
        LambdaClient lambda = stack.client(LambdaClient.builder());
        Map<String, String> tags = lambda.getFunction(request -> request.functionName(function)).tags();
        assertEquals("1", tags.get("kept"));
        assertNull(tags.get("added"));
    }

    @Test
    void aPipelineOpensTheStageThatTheUpdateClosed() {
        String stage = """
                {"Name": "%1$s", "Actions": [{"Name": "%1$s", "RunOrder": 1, "ActionTypeId": {"Category": "Approval",
                  "Owner": "AWS", "Provider": "Manual", "Version": "1"}}]}""";
        String resources = """
                "Subject": {"Type": "AWS::CodePipeline::Pipeline", "Properties": {"Name": "%s",
                  "RoleArn": "arn:aws:iam::000000000000:role/continued-replay",
                  "ArtifactStore": {"Type": "S3", "Location": "continued-replay"}, "Stages": [%s, %s]%s}}""";
        String gate = stage.formatted("Gate");
        String release = stage.formatted("Release");

        failAndContinue(resources.formatted(stack.name(), gate, release, ""),
                resources.formatted(stack.name(), gate, release, ", \"DisableInboundStageTransitions\": "
                        + "[{\"StageName\": \"Release\", \"Reason\": {\"Ref\": \"Given\"}}]"), "held by the update");

        boolean open = given().header("X-Amz-Target", "CodePipeline_20150709.GetPipelineState")
                .contentType("application/x-amz-json-1.1").body("{\"name\": \"" + stack.name() + "\"}")
                .when().post("/").then().statusCode(200).extract()
                .path("stageStates.find { it.stageName == 'Release' }.inboundTransitionState.enabled");
        assertTrue(open);
    }

    /**
     * Fails an update after its resource {@code Subject}, refuses to put that one back, and has the rollback go on.
     *
     * @param given a value that the update has as a parameter, which the stack has no more once it rolls back
     */
    private void failAndContinue(String before, String after, String given) {
        stack.create("{\"Resources\": {" + before + "}}");
        AtomicBoolean refused = new AtomicBoolean();
        doAnswer(call -> {
            if (refused.compareAndSet(false, true)) {
                throw new IllegalStateException("the first rollback is refused");
            }
            return call.callRealMethod();
        }).when(dispatcher).provisionPreviousProperties(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());

        stack.update("{\"Parameters\": {\"Given\": {\"Type\": \"String\", \"Default\": \"" + given + "\"}}, "
                        + "\"Resources\": {" + after + CfnStackWaits.failingResourceAfter("Subject") + "}}",
                "UPDATE_ROLLBACK_FAILED");
        assertTrue(refused.get());

        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.continueUpdateRollback(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(client, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }
}
