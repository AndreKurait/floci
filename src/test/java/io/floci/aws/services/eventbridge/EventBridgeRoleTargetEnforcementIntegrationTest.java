package io.floci.aws.services.eventbridge;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.CEType;
import software.amazon.awssdk.services.batch.model.JobDefinitionType;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Resource;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ApiDestinationHttpMethod;
import software.amazon.awssdk.services.eventbridge.model.ConnectionAuthorizationType;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * With IAM enforcement on, EventBridge delivers to an AWS Batch job queue, an Amazon ECS cluster, a Firehose stream or
 * an API destination only as the target's role: one of the rule's account that trusts events.amazonaws.com for the rule
 * and may make the request EventBridge sends, to a target of the rule's account. A refused delivery goes to the
 * dead-letter queue.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeRoleTargetEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String REGION = "us-east-1";
    private static final String RULE_ARN = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":rule/role-targets";
    private static final String EVENT = "{\"id\":\"event-1\",\"detail\":{}}";

    private static BatchClient batch;
    private static EcsClient ecs;

    @Inject
    EventBridgeInvoker invoker;

    @Inject
    TargetDispatcher dispatcher;

    @Inject
    IamService iamService;

    @Inject
    SqsService sqsService;

    @InjectSpy
    BatchService batchService;

    @InjectSpy
    EcsService ecsService;

    @InjectSpy
    FirehoseService firehoseService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void openClients() {
        doNothing().when(batchService).submitFromEventBridge(any(), any(), any(), any(), any(), any());
        doCallRealMethod().when(ecsService).runTask(any(), any());
        clearInvocations(batchService, ecsService, firehoseService);
        if (batch != null) {
            return;
        }
        batch = AwsTestClients.create(BatchClient.builder(), ACCOUNT, Region.US_EAST_1);
        ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    static void closeClients() {
        batch.close();
        ecs.close();
    }

    @Test
    void aPutRefusesATargetWithoutTheRoleItNeedsAndKeepsWhatIsStored() {
        String rule = "role-needed-" + suffix();
        String machine = "arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:orders";
        String queue = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":orders";
        String othersBus = "arn:aws:events:" + REGION + ":" + OTHER_ACCOUNT + ":event-bus/orders";
        String role = role(events(null), allow("states:StartExecution", "*"));
        try (EventBridgeClient client = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            client.putRule(request -> request.name(rule).eventPattern("{\"source\":[\"app\"]}"));
            client.putTargets(request -> request.rule(rule).targets(
                    target -> target.id("machine").arn(machine).roleArn(role),
                    target -> target.id("bus").arn(othersBus).roleArn(role),
                    target -> target.id("queue").arn(queue)));
            String stored = client.listTargetsByRule(request -> request.rule(rule)).targets().toString();

            for (String arn : List.of(machine, machine + "-changed")) {
                EventBridgeException refused = assertThrows(EventBridgeException.class,
                        () -> client.putTargets(request -> request.rule(rule).targets(
                                target -> target.id("queue").arn(queue + "-2"),
                                target -> target.id("machine").arn(arn))));
                assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
                assertEquals("RoleArn is required for target " + arn + ".", refused.awsErrorDetails().errorMessage());
                assertEquals(stored, client.listTargetsByRule(request -> request.rule(rule)).targets().toString());
            }
            // An event bus of another account keeps the role its target has.
            client.putTargets(request -> request.rule(rule).targets(target -> target.id("bus").arn(othersBus)));
            assertEquals(role, client.listTargetsByRule(request -> request.rule(rule)).targets().stream()
                    .filter(target -> "bus".equals(target.id())).findFirst().orElseThrow().roleArn());

            client.removeTargets(request -> request.rule(rule).ids("machine", "bus", "queue"));
            client.deleteRule(request -> request.name(rule));
        }
    }

    @Test
    void batchRoleAllowedToSubmitTheJob_submitsIt() {
        Target target = batchTarget(role(events(null), allow("batch:SubmitJob", "*")));

        invoker.invokeTarget(target, EVENT, REGION, RULE_ARN);

        verify(batchService).submitFromEventBridge(eq(target.getArn()), any(), any(), any(), any(), eq(REGION));
    }

    @Test
    void batchRoleAllowedTheQueueOnly_isRefused() {
        Target target = batchTarget(null);
        target.setRoleArn(role(events(null), allow("batch:SubmitJob", target.getArn())));

        String message = assertRefused(target, "no identity-based policy allows the batch:SubmitJob action");
        assertFalse(message.contains(target.getArn()), message);
        verifyNoJob();
    }

    @Test
    void batchTargetWithoutRole_isRefused() {
        assertNotAssumed(batchTarget(null), "has no RoleArn");
        verifyNoJob();
    }

    @Test
    void batchRoleNotTrustingEventBridge_isRefused() {
        Target target = batchTarget(role(trust("ecs-tasks.amazonaws.com", null), allow("batch:SubmitJob", "*")));

        assertNotAssumed(target, "does not trust events.amazonaws.com");
        verifyNoJob();
    }

    @Test
    void batchRoleOfAnotherAccount_isRefused() {
        String otherRole = RequestScopes.callAs(OTHER_ACCOUNT,
                () -> role(events(null), allow("batch:SubmitJob", "*")));
        assertTrue(otherRole.contains(OTHER_ACCOUNT), otherRole);

        assertNotAssumed(batchTarget(otherRole), "belongs to another account");
        verifyNoJob();
    }

    @Test
    void batchJobQueueOfAnotherAccount_isRefused() {
        Target target = batchTarget(role(events(null), allow("batch:SubmitJob", "*")));
        target.setArn("arn:aws:batch:" + REGION + ":" + OTHER_ACCOUNT + ":job-queue/elsewhere");

        assertRefused(target, "is another account's");
        verifyNoJob();
    }

    @Test
    void batchRoleTrustingEventBridgeForTheRule_isUsedForThatRuleOnly() {
        Target target = batchTarget(role(events("{\"ArnEquals\":{\"aws:SourceArn\":\"" + RULE_ARN + "\"}}"),
                allow("batch:SubmitJob", "*")));

        invoker.invokeTarget(target, EVENT, REGION, RULE_ARN);
        verify(batchService).submitFromEventBridge(eq(target.getArn()), any(), any(), any(), any(), eq(REGION));

        clearInvocations(batchService);
        AwsException failure = assertThrows(AwsException.class, () -> invoker.invokeTarget(target, EVENT, REGION,
                "arn:aws:events:" + REGION + ":" + ACCOUNT + ":rule/other"));
        assertTrue(failure.getMessage().contains("does not trust events.amazonaws.com"), failure.getMessage());
        verifyNoJob();
    }

    @Test
    void batchSubmitsTheRevisionItChecked_thoughAnotherIsRegisteredInBetween() {
        Target target = batchTarget(null);
        String first = target.getBatchParameters().getJobDefinition();
        String family = familyOf(first);
        target.getBatchParameters().setJobDefinition(family);
        target.setRoleArn(role(events(null), allow("batch:SubmitJob", target.getArn()) + ","
                + allow("batch:SubmitJob", first) + ","
                + allow("batch:SubmitJob", "arn:aws:batch:" + REGION + ":" + ACCOUNT + ":job/*")));
        AtomicReference<String> next = new AtomicReference<>();
        doAnswer(invocation -> {
            next.set(registerJobDefinition(family));
            return null;
        }).when(batchService).submitFromEventBridge(any(), any(), any(), any(), any(), any());

        invoker.invokeTarget(target, EVENT, REGION, RULE_ARN);

        assertNotNull(next.get());
        assertNotEquals(first, next.get());
        verify(batchService).submitFromEventBridge(eq(target.getArn()), eq(first), any(), any(), any(), eq(REGION));
    }

    @Test
    void ecsRoleAllowedRunTaskAndPassRole_runsTheTask() {
        EcsResources resources = ecsResources();
        Target target = ecsTarget(resources, role(events(null),
                allow("ecs:RunTask", "*") + "," + allow("iam:PassRole", resources.taskRoleArn())));

        invoker.invokeTarget(target, EVENT, REGION, RULE_ARN);

        assertEquals(1, startedTasks(resources));
    }

    @Test
    void ecsRoleWithoutPassRoleOnTheDefinitionsRole_isRefusedNamingPassRole() {
        EcsResources resources = ecsResources();
        Target target = ecsTarget(resources, role(events(null), allow("ecs:RunTask", "*")));

        String message = assertRefused(target, "no identity-based policy allows the iam:PassRole action");
        assertTrue(message.contains(resources.taskRoleArn()), message);
        assertEquals(0, startedTasks(resources));
    }

    @Test
    void ecsRoleWithoutRunTask_isRefusedNamingRunTask() {
        EcsResources resources = ecsResources();
        Target target = ecsTarget(resources, role(events(null), allow("iam:PassRole", resources.taskRoleArn())));

        assertRefused(target, "no identity-based policy allows the ecs:RunTask action");
        assertEquals(0, startedTasks(resources));
    }

    @Test
    void ecsRoleDeniedExecuteCommand_isRefusedOnlyByATargetThatEnablesIt() {
        EcsResources resources = ecsResources();
        String role = role(events(null), allow("ecs:RunTask", "*") + ","
                + allow("iam:PassRole", resources.taskRoleArn())
                + ",{\"Effect\":\"Deny\",\"Action\":\"ecs:RunTask\",\"Resource\":\"*\",\"Condition\":{"
                + "\"Bool\":{\"ecs:enable-execute-command\":\"true\"}}}");
        Target enabled = ecsTarget(resources, role);
        enabled.getEcsParameters().setEnableExecuteCommand(true);

        assertRefused(enabled, "explicit deny");
        assertEquals(0, startedTasks(resources));

        invoker.invokeTarget(ecsTarget(resources, role), EVENT, REGION, RULE_ARN);

        assertEquals(1, startedTasks(resources));
    }

    @Test
    void ecsRoleNotTrustingEventBridge_isRefused() {
        EcsResources resources = ecsResources();
        Target target = ecsTarget(resources, role(trust("ecs-tasks.amazonaws.com", null),
                allow("ecs:RunTask", "*") + "," + allow("iam:PassRole", resources.taskRoleArn())));

        assertNotAssumed(target, "does not trust events.amazonaws.com");
        assertEquals(0, startedTasks(resources));
    }

    @Test
    void ecsTargetWithoutRole_isRefused() {
        EcsResources resources = ecsResources();

        assertNotAssumed(ecsTarget(resources, null), "has no RoleArn");
        assertEquals(0, startedTasks(resources));
    }

    @Test
    void ecsClusterOfAnotherAccount_isRefused() {
        EcsResources resources = ecsResources();
        Target target = ecsTarget(resources, role(events(null),
                allow("ecs:RunTask", "*") + "," + allow("iam:PassRole", resources.taskRoleArn())));
        target.setArn("arn:aws:ecs:" + REGION + ":" + OTHER_ACCOUNT + ":cluster/" + resources.cluster());

        assertRefused(target, "is another account's");
        verify(ecsService, never()).runTask(any(), any());
    }

    @Test
    void ecsRunsTheRevisionItChecked_thoughAnotherIsRegisteredInBetween() {
        EcsResources resources = ecsResources();
        String first = resources.taskDefinitionArn();
        Target target = ecsTarget(resources, role(events(null),
                allow("ecs:RunTask", first) + "," + allow("iam:PassRole", resources.taskRoleArn())));
        target.getEcsParameters().setTaskDefinitionArn(resources.family());
        AtomicReference<String> next = new AtomicReference<>();
        doAnswer(invocation -> {
            next.set(registerTaskDefinition(resources.family(), resources.taskRoleArn()));
            return invocation.callRealMethod();
        }).when(ecsService).runTask(any(), any());

        invoker.invokeTarget(target, EVENT, REGION, RULE_ARN);

        assertNotNull(next.get());
        assertNotEquals(first, next.get());
        String cluster = resources.cluster();
        List<String> tasks = ecs.listTasks(r -> r.cluster(cluster)).taskArns();
        assertEquals(1, tasks.size());
        assertEquals(first, ecs.describeTasks(r -> r.cluster(cluster).tasks(tasks)).tasks().getFirst()
                .taskDefinitionArn());
    }

    @Test
    void firehoseRoleAllowedPutRecord_putsTheRecord() {
        String stream = stream(ACCOUNT);
        Target target = firehoseTarget(ACCOUNT, stream, role(events(null), allow("firehose:PutRecord", "*")));

        RequestScopes.runAs(ACCOUNT, REGION, () -> invoker.invokeTarget(target, EVENT, REGION, RULE_ARN));

        verify(firehoseService).putRecord(eq(ACCOUNT), eq(REGION), eq(stream), any(Record.class));
    }

    @Test
    void firehoseRoleWithoutPutRecord_isRefusedNamingPutRecord() {
        String stream = stream(ACCOUNT);
        Target target = firehoseTarget(ACCOUNT, stream,
                role(events(null), allow("firehose:DescribeDeliveryStream", "*")));

        assertRefused(target, "no identity-based policy allows the firehose:PutRecord action");
        verifyNoRecord();
    }

    @Test
    void firehoseStreamOfAnotherAccount_isRefused() {
        String stream = stream(OTHER_ACCOUNT);
        Target target = firehoseTarget(OTHER_ACCOUNT, stream, role(events(null), allow("firehose:PutRecord", "*")));

        assertRefused(target, "is another account's");
        verifyNoRecord();
    }

    @Test
    void firehoseTargetWithoutRole_isRefused() {
        assertNotAssumed(firehoseTarget(ACCOUNT, stream(ACCOUNT), null), "has no RoleArn");
        verifyNoRecord();
    }

    /** The user guide asks events:InvokeApiDestination on the destination of the target's role. */
    @Test
    void apiDestinationIsCalledOnlyByARoleAllowedToInvokeIt() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        HttpServer endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint.createContext("/hook", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        endpoint.start();
        try {
            String arn = apiDestination("http://127.0.0.1:" + endpoint.getAddress().getPort() + "/hook");

            assertNotAssumed(target("api", arn, null), "has no RoleArn");
            assertRefused(target("api", arn, role(events(null), allow("events:PutEvents", "*"))),
                    "no identity-based policy allows the events:InvokeApiDestination action");
            assertRefused(target("api", arn, role(events(null), allow("events:InvokeApiDestination", arn + "-other"))),
                    "no identity-based policy allows the events:InvokeApiDestination action");
            assertRefused(target("api", arn, role(events(null), allow("events:*", "*")
                    + ",{\"Effect\":\"Deny\",\"Action\":\"events:InvokeApiDestination\",\"Resource\":\"" + arn + "\"}")),
                    "explicit deny");
            assertEquals(0, calls.get());

            invoker.invokeTarget(target("api", arn, role(events(null), allow("events:InvokeApiDestination",
                    "arn:aws:events:*:*:api-destination/*"))), EVENT, REGION, RULE_ARN);
            assertEquals(1, calls.get());
        } finally {
            endpoint.stop(0);
        }
    }

    /** Step Functions decides on the state machine's ARN, and the alias is states:StateMachineQualifier. */
    @Test
    void stateMachineAlias_isStartedByARoleAllowedTheStateMachineUnlessItsQualifierIsDenied() {
        String machine = "arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:eb-role-" + suffix();
        String role = role(events(null), allow("states:StartExecution", machine)
                + ",{\"Effect\":\"Deny\",\"Action\":\"states:StartExecution\",\"Resource\":\"*\",\"Condition\":{"
                + "\"ForAnyValue:StringEquals\":{\"states:StateMachineQualifier\":\"PROD\"}}}");

        assertRefused(target("sfn", machine + ":PROD", role), "explicit deny");
        assertRefused(target("sfn", machine + ":beta", role(events(null), allow("states:StartExecution",
                machine + "-other"))), "no identity-based policy allows the states:StartExecution action");
        AwsException started = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target("sfn", machine + ":beta", role), EVENT, REGION, RULE_ARN));
        assertEquals("StateMachineDoesNotExist", started.getErrorCode());
    }

    @Test
    void aRoleNamedInAnotherPartition_isRefusedForEveryTarget() {
        EcsResources resources = ecsResources();
        String held = role(events(null), allow("*", "*"));
        String elsewhere = "arn:aws-cn:" + held.substring("arn:aws:".length());
        List<Target> targets = List.of(batchTarget(elsewhere), ecsTarget(resources, elsewhere),
                firehoseTarget(ACCOUNT, stream(ACCOUNT), elsewhere));
        for (Target target : targets) {
            assertNotAssumed(target, "is not of the rule's partition");
        }
        verifyNoJob();
        assertEquals(0, startedTasks(resources));
        verifyNoRecord();
    }

    @Test
    void aTargetOfAnotherPartition_isRefusedForEveryTargetAndNotActedOn() {
        EcsResources resources = ecsResources();
        String role = role(events(null), allow("*", "*"));
        Target queue = batchTarget(role);
        Target cluster = ecsTarget(resources, role);
        Target stream = firehoseTarget(ACCOUNT, stream(ACCOUNT), role);
        // The same account's job queue, cluster and stream, named in the aws-cn partition from a rule of aws.
        for (Target target : List.of(queue, cluster, stream)) {
            target.setArn("arn:aws-cn:" + target.getArn().substring("arn:aws:".length()));
            assertRefused(target, "is not of the rule's partition");
        }
        verifyNoJob();
        assertEquals(0, startedTasks(resources));
        verifyNoRecord();
    }

    @Test
    void deliveriesWithARoleNotAssumed_goToTheDeadLetterQueueAsFailedToAssumeRole() {
        EcsResources resources = ecsResources();
        String untrusted = role(trust("ecs-tasks.amazonaws.com", null), allow("*", "*"));
        List<Target> targets = List.of(batchTarget(untrusted), ecsTarget(resources, untrusted),
                firehoseTarget(ACCOUNT, stream(ACCOUNT), untrusted));
        for (Target target : targets) {
            String queueName = "eb-role-dlq-" + suffix();
            // The dead-letter queue's policy lets EventBridge send the rule's undelivered events.
            String queueUrl = sqsService.createQueue(queueName,
                    Map.of("Policy", EnforcementFixtures.eventBridgeDeliveryPolicy(RULE_ARN)), REGION).getQueueUrl();
            cleanup.register(() -> sqsService.deleteQueue(queueUrl, REGION));
            target.setDeadLetterConfig(new Target.DeadLetterConfig(
                    "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queueName));

            dispatcher.dispatch(RULE_ARN, target, EVENT, REGION, () -> List.of(target));

            List<Message> deadLetters = sqsService.receiveMessage(queueUrl, 10, 30, 0, REGION);
            assertEquals(1, deadLetters.size(), target.getArn());
            Message deadLetter = deadLetters.getFirst();
            assertEquals("FAILED_TO_ASSUME_ROLE", attribute(deadLetter, "ERROR_CODE"), target.getArn());
            assertTrue(attribute(deadLetter, "ERROR_MESSAGE").contains("does not trust events.amazonaws.com"),
                    attribute(deadLetter, "ERROR_MESSAGE"));
            assertEquals(target.getArn(), attribute(deadLetter, "TARGET_ARN"));
        }
        verifyNoJob();
        assertEquals(0, startedTasks(resources));
        verifyNoRecord();
    }

    private String assertRefused(Target target, String expected) {
        return assertRefused(target, "AccessDeniedException", expected);
    }

    /** Refused for a role EventBridge cannot assume, which goes by a code of its own. */
    private void assertNotAssumed(Target target, String expected) {
        assertRefused(target, "FAILED_TO_ASSUME_ROLE", expected);
    }

    private String assertRefused(Target target, String code, String expected) {
        AwsException failure = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target, EVENT, REGION, RULE_ARN));
        assertEquals(code, failure.getErrorCode());
        assertEquals(403, failure.getHttpStatus());
        assertTrue(failure.getMessage().contains(expected), failure.getMessage());
        return failure.getMessage();
    }

    private void verifyNoJob() {
        verify(batchService, never()).submitFromEventBridge(any(), any(), any(), any(), any(), any());
    }

    private void verifyNoRecord() {
        verify(firehoseService, never()).putRecord(any(), any(), any(), any(Record.class));
        verify(firehoseService, never()).putRecord(any(), any(Record.class));
    }

    private Target batchTarget(String roleArn) {
        String suffix = suffix();
        String environmentArn = batch.createComputeEnvironment(r -> r.computeEnvironmentName("eb-role-ce-" + suffix)
                .type(CEType.UNMANAGED)).computeEnvironmentArn();
        String queueArn = batch.createJobQueue(r -> r.jobQueueName("eb-role-queue-" + suffix).priority(1)
                .computeEnvironmentOrder(o -> o.order(1).computeEnvironment(environmentArn))).jobQueueArn();
        BatchParameters parameters = new BatchParameters();
        parameters.setJobDefinition(registerJobDefinition("eb-role-job-" + suffix));
        parameters.setJobName("eb-role-submitted-" + suffix);
        Target target = target("batch", queueArn, roleArn);
        target.setBatchParameters(parameters);
        return target;
    }

    private static String registerJobDefinition(String name) {
        return batch.registerJobDefinition(r -> r.jobDefinitionName(name).type(JobDefinitionType.CONTAINER)
                .containerProperties(c -> c.image("busybox").vcpus(1).memory(128))).jobDefinitionArn();
    }

    private static String familyOf(String definitionArn) {
        String resource = definitionArn.substring(definitionArn.indexOf(":job-definition/")
                + ":job-definition/".length());
        return resource.substring(0, resource.lastIndexOf(':'));
    }

    private record EcsResources(String cluster, String clusterArn, String family, String taskDefinitionArn,
                                String taskRoleArn) {
    }

    private EcsResources ecsResources() {
        String suffix = suffix();
        String cluster = "eb-role-" + suffix;
        String clusterArn = ecs.createCluster(r -> r.clusterName(cluster)).cluster().clusterArn();
        cleanup.register(() -> ecs.deleteCluster(r -> r.cluster(cluster)));
        cleanup.register(() -> {
            for (String taskArn : ecs.listTasks(r -> r.cluster(cluster)).taskArns()) {
                ecs.stopTask(r -> r.cluster(cluster).task(taskArn));
            }
        });
        // An EC2 task needs registered capacity, as on AWS.
        String containerInstanceArn = ecs.registerContainerInstance(r -> r.cluster(clusterArn).totalResources(
                        Resource.builder().name("CPU").type("INTEGER").integerValue(2048).build(),
                        Resource.builder().name("MEMORY").type("INTEGER").integerValue(4096).build()))
                .containerInstance().containerInstanceArn();
        cleanup.register(() -> ecs.deregisterContainerInstance(r -> r.cluster(cluster)
                .containerInstance(containerInstanceArn).force(true)));
        String taskRoleArn = role(trust("ecs-tasks.amazonaws.com", null), allow("s3:ListAllMyBuckets", "*"));
        String family = "eb-role-" + suffix;
        return new EcsResources(cluster, clusterArn, family, registerTaskDefinition(family, taskRoleArn), taskRoleArn);
    }

    private String registerTaskDefinition(String family, String taskRoleArn) {
        String taskDefinitionArn = ecs.registerTaskDefinition(r -> r.family(family).taskRoleArn(taskRoleArn)
                .containerDefinitions(c -> c.name("app").image("busybox").memory(128).essential(true)))
                .taskDefinition().taskDefinitionArn();
        cleanup.register(() -> ecs.deleteTaskDefinitions(r -> r.taskDefinitions(taskDefinitionArn)));
        cleanup.register(() -> ecs.deregisterTaskDefinition(r -> r.taskDefinition(taskDefinitionArn)));
        return taskDefinitionArn;
    }

    private static Target ecsTarget(EcsResources resources, String roleArn) {
        EcsParameters parameters = new EcsParameters();
        parameters.setTaskDefinitionArn(resources.taskDefinitionArn());
        parameters.setLaunchType("EC2");
        Target target = target("ecs", resources.clusterArn(), roleArn);
        target.setEcsParameters(parameters);
        return target;
    }

    private int startedTasks(EcsResources resources) {
        return ecs.listTasks(r -> r.cluster(resources.cluster())).taskArns().size();
    }

    private String stream(String account) {
        String name = "eb-role-stream-" + suffix();
        RequestScopes.callAs(account, REGION,
                () -> firehoseService.createDeliveryStream(REGION, account, name, null, List.of(), null, null));
        cleanup.register(() -> RequestScopes.runAs(account, REGION,
                () -> firehoseService.deleteDeliveryStream(account, REGION, name)));
        return name;
    }

    private static Target firehoseTarget(String account, String stream, String roleArn) {
        return target("firehose", "arn:aws:firehose:" + REGION + ":" + account + ":deliverystream/" + stream,
                roleArn);
    }

    private String apiDestination(String endpoint) {
        String name = "eb-role-api-" + suffix();
        EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(events::close);
        String connection = events.createConnection(r -> r.name(name)
                .authorizationType(ConnectionAuthorizationType.API_KEY)
                .authParameters(a -> a.apiKeyAuthParameters(k -> k.apiKeyName("k").apiKeyValue("v")))).connectionArn();
        cleanup.register(() -> events.deleteConnection(r -> r.name(name)));
        String arn = events.createApiDestination(r -> r.name(name).connectionArn(connection)
                .httpMethod(ApiDestinationHttpMethod.POST).invocationEndpoint(endpoint)).apiDestinationArn();
        cleanup.register(() -> events.deleteApiDestination(r -> r.name(name)));
        return arn;
    }

    private static Target target(String id, String arn, String roleArn) {
        Target target = new Target();
        target.setId(id);
        target.setArn(arn);
        target.setRoleArn(roleArn);
        return target;
    }

    private String role(String trust, String statements) {
        String name = "eb-role-" + suffix();
        String arn = iamService.createRole(name, "/", trust, null, 3600, Map.of()).getArn();
        iamService.putRolePolicy(name, "target", "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return arn;
    }

    private static String events(String condition) {
        return trust("events.amazonaws.com", condition);
    }

    private static String trust(String service, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\""
                + service + "\"},\"Action\":\"sts:AssumeRole\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}]}";
    }

    private static String allow(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String attribute(Message message, String name) {
        return message.getMessageAttributes().get(name).getStringValue();
    }
}
