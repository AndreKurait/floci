package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.SfnException;
import software.amazon.awssdk.services.sfn.model.StartSyncExecutionResponse;
import software.amazon.awssdk.services.sfn.model.StateMachineType;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StepFunctionsSyncCallbackIntegrationTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final StaticCredentialsProvider CREDENTIALS = StaticCredentialsProvider.create(
            AwsBasicCredentials.create("test", "test"));

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"us-east-1,true", "us-east-1,false", "us-west-2,true", "us-west-2,false"})
    void synchronousExpressCallbackReturnsATerminalResultWithoutPersistingExecution(String region, boolean success)
            throws Exception {
        String name = "sync-callback-" + UUID.randomUUID();
        SfnClient states = SfnClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .overrideConfiguration(config -> config.putAdvancedOption(
                        SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true))
                .credentialsProvider(CREDENTIALS).httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        SqsClient queues = SqsClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .credentialsProvider(CREDENTIALS).httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .credentialsProvider(CREDENTIALS).httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        cleanup.register(states::close);
        cleanup.register(queues::close);
        cleanup.register(iam::close);
        String queue = queues.createQueue(request -> request.queueName(name)).queueUrl();
        cleanup.register(() -> queues.deleteQueue(request -> request.queueUrl(queue)));
        String role = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                 "Principal":{"Service":"states.amazonaws.com"}}]}
                """)).role().arn();
        cleanup.register(() -> iam.deleteRole(request -> request.roleName(name)));
        iam.putRolePolicy(request -> request.roleName(name).policyName("queue").policyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sqs:SendMessage","Resource":"*"}]}
                """));
        cleanup.register(() -> iam.deleteRolePolicy(request -> request.roleName(name).policyName("queue")));
        String definition = MAPPER.writeValueAsString(Map.of("StartAt", "Callback", "States", Map.of("Callback",
                Map.of("Type", "Task", "Resource", "arn:aws:states:::sqs:sendMessage.waitForTaskToken",
                        "Parameters", Map.of("QueueUrl", queue, "MessageBody", Map.of("token.$", "$$.Task.Token")),
                        "TimeoutSeconds", 20, "End", true))));
        String machine = states.createStateMachine(request -> request.name(name).definition(definition)
                .roleArn(role).type(StateMachineType.EXPRESS)).stateMachineArn();
        cleanup.register(() -> states.deleteStateMachine(request -> request.stateMachineArn(machine)));
        String expected = success ? "SUCCEEDED" : "FAILED";
        AtomicReference<List<Message>> messages = new AtomicReference<>(List.of());
        try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
            Future<StartSyncExecutionResponse> execution = thread.submit(() -> states.startSyncExecution(
                    request -> request.stateMachineArn(machine).name(name).input("{}")));
            await("callback token or synchronous response").atMost(Duration.ofSeconds(10)).until(() -> {
                messages.set(queues.receiveMessage(request -> request.queueUrl(queue).maxNumberOfMessages(1)
                        .visibilityTimeout(300)).messages());
                return !messages.get().isEmpty() || execution.isDone();
            });
            if (messages.get().isEmpty()) {
                assertEquals(expected, execution.get(10, TimeUnit.SECONDS).statusAsString(),
                        "Accepted callback execution returned before publishing a token");
            }
            assertFalse(messages.get().isEmpty(), "No callback message was published");
            String token = MAPPER.readTree(messages.get().getFirst().body()).path("token").asText();
            assertFalse(token.isBlank());
            try {
                states.sendTaskHeartbeat(request -> request.taskToken(token));
            } catch (SfnException error) {
                assertEquals(expected, execution.get(10, TimeUnit.SECONDS).statusAsString(),
                        "Callback heartbeat failed: " + error.awsErrorDetails().errorCode());
                throw error;
            }
            if (success) {
                states.sendTaskSuccess(request -> request.taskToken(token).output("{\"accepted\":true}"));
            } else {
                states.sendTaskFailure(request -> request.taskToken(token).error("Rejected").cause("callback refused"));
            }
            StartSyncExecutionResponse result = execution.get(10, TimeUnit.SECONDS);
            assertEquals(expected, result.statusAsString());
            assertNotNull(result.stopDate());
            if (success) {
                assertTrue(MAPPER.readTree(result.output()).path("accepted").asBoolean());
            } else {
                assertEquals("Rejected", result.error());
                assertEquals("callback refused", result.cause());
            }
            SfnException absent = assertThrows(SfnException.class,
                    () -> states.describeExecution(request -> request.executionArn(result.executionArn())));
            assertEquals("ExecutionDoesNotExist", absent.awsErrorDetails().errorCode());
            SfnException closed = assertThrows(SfnException.class,
                    () -> states.sendTaskHeartbeat(request -> request.taskToken(token)));
            assertEquals("TaskTimedOut", closed.awsErrorDetails().errorCode());
        }
    }
}
