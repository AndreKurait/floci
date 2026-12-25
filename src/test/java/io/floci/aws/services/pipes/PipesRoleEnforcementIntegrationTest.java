package io.floci.aws.services.pipes;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** With IAM enforcement on, a pipe does only what its execution role trusts Pipes with and allows. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class PipesRoleEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String PIPES = "pipes.amazonaws.com";
    private static final String FAILED = "failed";

    @Inject
    PipesTargetInvoker invoker;

    @Inject
    PipesPoller poller;

    @Inject
    IamService iam;

    @InjectSpy
    LambdaService lambda;

    @InjectSpy
    SqsService sqs;

    @InjectSpy
    SnsService sns;

    @InjectSpy
    KinesisService kinesis;

    @InjectSpy
    EventBridgeService events;

    @InjectSpy
    StepFunctionsService stepFunctions;

    /** Each source of a pipe, with the actions the pipe needs to read it. */
    enum Source {
        QUEUE(arn("sqs", "pipe-role"), "sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:GetQueueAttributes"),
        STREAM(arn("kinesis", "stream/pipe-role"), "kinesis:DescribeStream", "kinesis:DescribeStreamSummary",
                "kinesis:GetRecords", "kinesis:GetShardIterator", "kinesis:ListShards"),
        STREAM_CONSUMER(arn("kinesis", "stream/pipe-role/consumer/reader:1700000000"), "kinesis:SubscribeToShard",
                "kinesis:DescribeStream", "kinesis:DescribeStreamSummary", "kinesis:GetRecords",
                "kinesis:GetShardIterator", "kinesis:ListShards"),
        TABLE_STREAM(arn("dynamodb", "table/pipe-role/stream/2026-01-01T00:00:00.000"), "dynamodb:DescribeStream",
                "dynamodb:GetRecords", "dynamodb:GetShardIterator"),
        KAFKA_CLUSTER(arn("kafka", "cluster/pipe-role/11111111-2222-3333-4444-555555555555-1"),
                "kafka:DescribeClusterV2"),
        SELF_MANAGED_KAFKA("smk://broker.example.com:9092");

        private final String source;
        private final List<String> actions;

        Source(String source, String... actions) {
            this.source = source;
            this.actions = List.of(actions);
        }

        /** What the pipe needs {@code action} on: a consumer is read from its stream. */
        private String readBy(String action) {
            return action.equals("kinesis:SubscribeToShard") ? source : source.replaceFirst("/consumer/.*", "");
        }
    }

    /** Each call a pipe makes, with the action it needs and the resource it makes it on. */
    enum Call {
        FUNCTION("lambda:InvokeFunction", "lambda", "function:pipe-role"),
        ENRICHMENT("lambda:InvokeFunction", "lambda", "function:pipe-role-enrichment:live"),
        QUEUE("sqs:SendMessage", "sqs", "pipe-role"),
        TOPIC("sns:Publish", "sns", "pipe-role"),
        STREAM("kinesis:PutRecords", "kinesis", "stream/pipe-role"),
        BUS("events:PutEvents", "events", "event-bus/pipe-role"),
        STANDARD_WORKFLOW("states:StartExecution", "states", "stateMachine:pipe-role"),
        EXPRESS_WORKFLOW("states:StartSyncExecution", "states", "stateMachine:pipe-role"),
        EXPRESS_WORKFLOW_FIRED("states:StartExecution", "states", "stateMachine:pipe-role");

        private final String action;
        private final String resource;

        Call(String action, String service, String resource) {
            this.action = action;
            this.resource = arn(service, resource);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aSourceIsReadOnlyAsARoleThatTrustsPipesAndAllowsEveryReadOfIt(Source source) {
        Pipe pipe = pipe(source.source, Call.QUEUE.resource);
        String reads = Stream.concat(Stream.of(statement("Allow", "sts:GetCallerIdentity", "*")),
                        source.actions.stream().map(action -> statement("Allow", action, source.readBy(action))))
                .collect(Collectors.joining(","));

        pipe.setRoleArn(role(PIPES, policyOf(reads)));
        assertEquals(Optional.empty(), invoker.sourceRefusal(pipe));

        for (String action : source.actions) {
            pipe.setRoleArn(role(PIPES, allBut(action)));
            String refusal = invoker.sourceRefusal(pipe).orElseThrow();
            assertTrue(refusal.contains("is not authorized to perform: " + action), refusal);
        }
        pipe.setRoleArn(role("events.amazonaws.com", policyOf(statement("Allow", "*", "*"))));
        String untrusted = invoker.sourceRefusal(pipe).orElseThrow();
        assertTrue(untrusted.contains("does not trust " + PIPES), untrusted);
    }

    @Test
    void aSourceTheRoleMayNotReadIsNotPolled() {
        stub(Call.QUEUE);
        String source = EnforcementFixtures.uniqueName("pipe-role-source-");
        String sourceUrl = sqs.createQueue(source, Map.of(), REGION).getQueueUrl();
        sqs.sendMessage(sourceUrl, "read", null, REGION);
        Pipe pipe = pipe(arn("sqs", source), Call.QUEUE.resource);

        pipe.setRoleArn(role(PIPES, allBut("sqs:DeleteMessage")));
        poller.pollSource(pipe);
        verifySent(Call.QUEUE, "read", 0);

        pipe.setRoleArn(role(PIPES, policyOf(statement("Allow", "sqs:*", "*"))));
        poller.pollSource(pipe);
        verifySent(Call.QUEUE, "read", 1);
    }

    @Test
    void aQueueOfAnotherAccountIsNotReadThroughAnArnOfThePipesAccount() {
        stub(Call.QUEUE);
        String name = EnforcementFixtures.uniqueName("pipe-role-slash-");
        RequestScopes.runAs(OTHER_ACCOUNT, REGION, () -> sqs.sendMessage(
                sqs.createQueue(name, Map.of(), REGION).getQueueUrl(), "theirs", null, REGION));
        Pipe pipe = pipe(arn("sqs", OTHER_ACCOUNT + "/" + name), Call.QUEUE.resource);
        pipe.setRoleArn(role(PIPES, policyOf(statement("Allow", "*", "*"))));

        assertThrows(AwsException.class, () -> poller.pollSource(pipe));

        verifySent(Call.QUEUE, "theirs", 0);
    }

    /** The role may read the stream of the account the source names, not the pipe's own stream of the same name. */
    @Test
    void aStreamOfAnotherAccountIsReadThereAndNotInThePipesAccount() {
        String name = EnforcementFixtures.uniqueName("pipe-role-stream-");
        String theirs = arn("kinesis", "stream/" + name).replace(ACCOUNT, OTHER_ACCOUNT);
        for (String account : List.of(ACCOUNT, OTHER_ACCOUNT)) {
            RequestScopes.runAs(account, REGION, () -> {
                kinesis.createStream(name, 1, REGION);
                kinesis.putRecord(name, account.getBytes(StandardCharsets.UTF_8), "key", REGION);
            });
        }
        String target = sqs.createQueue(EnforcementFixtures.uniqueName("pipe-role-target-"), Map.of(), REGION)
                .getQueueUrl();
        Pipe pipe = pipe(theirs, arn("sqs", target.substring(target.lastIndexOf('/') + 1)));
        pipe.setRoleArn(role(PIPES, policyOf(statement("Allow", "kinesis:*", theirs) + ","
                + statement("Allow", "sqs:SendMessage", "*"))));

        poller.pollSource(pipe);
        assertEquals(List.of(), bodies(target, REGION), "the stream's own account does not allow the role");

        String readers = "{\"Effect\": \"Allow\", \"Principal\": {\"AWS\": \"" + pipe.getRoleArn()
                + "\"}, \"Action\": [\"" + String.join("\", \"", Source.STREAM.actions) + "\"], \"Resource\": \""
                + theirs + "\"}";
        RequestScopes.runAs(OTHER_ACCOUNT, REGION, () -> kinesis.putResourcePolicy(theirs, policyOf(readers), REGION));
        poller.pollSource(pipe);

        List<String> delivered = bodies(target, REGION);
        assertEquals(1, delivered.size(), delivered.toString());
        assertEquals(Base64.getEncoder().encodeToString(OTHER_ACCOUNT.getBytes(StandardCharsets.UTF_8)),
                json(delivered.getFirst()).path("data").asString());
    }

    @ParameterizedTest
    @EnumSource
    void aCallIsMadeOnlyAsARoleThatTrustsPipesAndAllowsIt(Call call) {
        stub(call);
        String allowed = policyOf(statement("Allow", call.action, call.resource));

        assertDoesNotThrow(() -> make(call, role(PIPES, allowed)));
        verifyMade(call);

        AwsException missing = assertThrows(AwsException.class, () -> make(call, role(PIPES, allBut(call.action))));
        assertEquals("AccessDeniedException", missing.getErrorCode());
        assertTrue(missing.getMessage().contains("is not authorized to perform: " + call.action), missing.getMessage());
        AwsException untrusted = assertThrows(AwsException.class,
                () -> make(call, role("events.amazonaws.com", allowed)));
        assertEquals("AccessDeniedException", untrusted.getErrorCode());
        assertTrue(untrusted.getMessage().contains("does not trust " + PIPES), untrusted.getMessage());
        verifyMade(call);
    }

    @ParameterizedTest
    @EnumSource(value = Call.class, names = {"QUEUE", "TOPIC"})
    void aFailedEventGoesOnlyToADeadLetterQueueTheRoleMaySendTo(Call deadLetter) {
        stub(deadLetter);
        failWithDeadLetter(deadLetter.resource, role(PIPES, allBut(deadLetter.action)));
        verifySent(deadLetter, FAILED, 0);

        failWithDeadLetter(deadLetter.resource, role(PIPES, policyOf(statement("Allow", "*", "*"))));
        verifySent(deadLetter, FAILED, 1);
    }

    @Test
    void aMessageGoesToTheQueueOfTheRegionItsArnNames() {
        String otherRegion = "us-west-2";
        String name = EnforcementFixtures.uniqueName("pipe-role-regions-");
        String near = sqs.createQueue(name, Map.of(), REGION).getQueueUrl();
        String far = sqs.createQueue(name, Map.of(), otherRegion).getQueueUrl();
        String farArn = arn("sqs", name).replace(REGION, otherRegion);
        String role = role(PIPES, policyOf(statement("Allow", "sqs:SendMessage", farArn)));
        Pipe pipe = pipe(arn("sqs", "source"), farArn);
        pipe.setRoleArn(role);

        invoker.invoke(pipe, "{}", REGION);
        assertEquals(1, bodies(far, otherRegion).size());

        failWithDeadLetter(farArn, role);
        assertEquals(1, bodies(far, otherRegion).size());
        assertEquals(List.of(), bodies(near, REGION));
    }

    /** The role may do anything but send to the queue the name in the dead-letter ARN would lead to. */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:events:us-east-1:000000000000:", "arn:aws:sqs::000000000000:"})
    void aDeadLetterArnThatNamesNoQueueReachesNone(String prefix) {
        String name = EnforcementFixtures.uniqueName("pipe-role-dead-");
        String queue = sqs.createQueue(name, Map.of(), REGION).getQueueUrl();

        failWithDeadLetter(prefix + name, role(PIPES, policyOf(statement("Allow", "*", "*") + ","
                + statement("Deny", "sqs:SendMessage", arn("sqs", name)))));

        assertEquals(List.of(), bodies(queue, REGION));
    }

    @Test
    void aTargetOfAnotherPartitionIsRefusedThoughTheRoleAllowsEverything() {
        Pipe pipe = pipe(arn("sqs", "source"), Call.QUEUE.resource.replace("arn:aws:", "arn:aws-cn:"));
        pipe.setRoleArn(role(PIPES, policyOf(statement("Allow", "*", "*"))));

        AwsException refused = assertThrows(AwsException.class, () -> invoker.invoke(pipe, "{}", REGION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
    }

    private void make(Call call, String roleArn) {
        Pipe pipe = pipe(arn("sqs", "source"), call.resource);
        pipe.setRoleArn(roleArn);
        if (call == Call.ENRICHMENT) {
            pipe.setEnrichment(call.resource);
            invoker.applyEnrichment(pipe, "[]", REGION);
            return;
        }
        pipe.setTargetParameters(switch (call) {
            case STREAM -> json("{\"KinesisStreamParameters\": {\"PartitionKey\": \"key\"}}");
            case EXPRESS_WORKFLOW_FIRED ->
                json("{\"StepFunctionStateMachineParameters\": {\"InvocationType\": \"FIRE_AND_FORGET\"}}");
            default -> null;
        });
        invoker.invoke(pipe, "{}", REGION);
    }

    /** Polls a queue holding one message for a pipe whose target is missing, so that the message is a failed event. */
    private void failWithDeadLetter(String deadLetterArn, String roleArn) {
        String source = EnforcementFixtures.uniqueName("pipe-role-source-");
        sqs.sendMessage(sqs.createQueue(source, Map.of(), REGION).getQueueUrl(), FAILED, null, REGION);
        Pipe pipe = pipe(arn("sqs", source), arn("lambda", "function:pipe-role-missing"));
        pipe.setSourceParameters(json("""
                {"SqsQueueParameters": {"DeadLetterConfig": {"Arn": "%s"}}}""".formatted(deadLetterArn)));
        pipe.setRoleArn(roleArn);
        poller.pollSqs(pipe, REGION);
    }

    private List<String> bodies(String queueUrl, String region) {
        return sqs.receiveMessage(queueUrl, 10, 30, 0, region).stream().map(Message::getBody).toList();
    }

    private void stub(Call call) {
        switch (call) {
            case FUNCTION, ENRICHMENT -> lambda = StubbedMocks.installSpy(LambdaService.class, lambda, spy ->
                    doReturn(new InvokeResult(200, null, "{}".getBytes(StandardCharsets.UTF_8), null, "request"))
                            .when(spy).invokeArn(eq(call.resource), any(), any()));
            case QUEUE -> {
                sqs.createQueue("pipe-role", Map.of(), REGION);
                sqs = StubbedMocks.installSpy(SqsService.class, sqs, spy -> doReturn(null).when(spy)
                        .sendMessage(endsWith(ACCOUNT + "/pipe-role"), anyString(), any(), any(), any(), anyString()));
            }
            case TOPIC -> sns = StubbedMocks.installSpy(SnsService.class, sns, spy -> doReturn(null).when(spy)
                    .publish(eq(call.resource), isNull(), anyString(), any(), anyString()));
            case STREAM -> kinesis = StubbedMocks.installSpy(KinesisService.class, kinesis, spy ->
                    doReturn(null).when(spy)
                            .putRecordForAccount(eq(ACCOUNT), eq("pipe-role"), any(), anyString(), eq(REGION)));
            case BUS -> events = StubbedMocks.installSpy(EventBridgeService.class, events, spy ->
                    doReturn(new EventBridgeService.PutEventsResult(0, List.of())).when(spy)
                            .putEvents(any(), eq(REGION)));
            case STANDARD_WORKFLOW, EXPRESS_WORKFLOW, EXPRESS_WORKFLOW_FIRED -> {
                StateMachine machine = new StateMachine();
                machine.setType(call == Call.STANDARD_WORKFLOW ? "STANDARD" : "EXPRESS");
                stepFunctions = StubbedMocks.installSpy(StepFunctionsService.class, stepFunctions, spy -> {
                    doReturn(machine).when(spy).describeStateMachine(call.resource);
                    doReturn(null).when(spy)
                            .startExecution(eq(call.resource), anyString(), anyString(), anyString());
                });
            }
        }
    }

    /** That the call was made once. */
    private void verifyMade(Call call) {
        switch (call) {
            case FUNCTION, ENRICHMENT -> verify(lambda)
                    .invokeArn(eq(call.resource), any(), eq(InvocationType.RequestResponse));
            case QUEUE, TOPIC -> verifySent(call, "{}", 1);
            case STREAM -> verify(kinesis)
                    .putRecordForAccount(eq(ACCOUNT), eq("pipe-role"), any(), anyString(), eq(REGION));
            case BUS -> verify(events).putEvents(any(), eq(REGION));
            case STANDARD_WORKFLOW, EXPRESS_WORKFLOW, EXPRESS_WORKFLOW_FIRED -> verify(stepFunctions)
                    .startExecution(eq(call.resource), anyString(), anyString(), anyString());
        }
    }

    private void verifySent(Call call, String message, int times) {
        if (call == Call.TOPIC) {
            verify(sns, times(times)).publish(eq(call.resource), isNull(), contains(message), any(), anyString());
        } else {
            verify(sqs, times(times))
                    .sendMessage(endsWith(ACCOUNT + "/pipe-role"), contains(message), any(), any(), any(), anyString());
        }
    }

    private static String allBut(String action) {
        return policyOf("{\"Effect\": \"Allow\", \"NotAction\": \"" + action + "\", \"Resource\": \"*\"}");
    }

    private String role(String service, String policy) {
        String name = EnforcementFixtures.uniqueName("pipe-role-");
        String arn = iam.createRole(name, "/", policyOf("{\"Effect\": \"Allow\", \"Principal\": {\"Service\": \""
                + service + "\"}, \"Action\": \"sts:AssumeRole\"}"), null, 3600, Map.of()).getArn();
        iam.putRolePolicy(name, "pipe", policy);
        return arn;
    }

    private static Pipe pipe(String source, String target) {
        Pipe pipe = new Pipe();
        pipe.setName("pipe-role");
        pipe.setArn(arn("pipes", "pipe/pipe-role"));
        pipe.setAccountId(ACCOUNT);
        pipe.setSource(source);
        pipe.setTarget(target);
        pipe.setDesiredState(DesiredState.RUNNING);
        return pipe;
    }

    private static String arn(String service, String resource) {
        return "arn:aws:" + service + ":" + REGION + ":" + ACCOUNT + ":" + resource;
    }

    private static JsonNode json(String body) {
        return JacksonConfig.jsonMapper().readTree(body);
    }
}
