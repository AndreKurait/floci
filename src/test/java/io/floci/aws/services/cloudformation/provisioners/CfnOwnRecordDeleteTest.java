package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.pipes.PipesService;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.model.EventDestination;
import io.floci.aws.services.ses.model.ReceiptRule;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Some types keep a record of their own of what an update replaced or made, as its name is only a part of what names
 * it. What that names and cannot be deleted, at the end of the update and in its rollback alike, stays with the stack
 * for the next update or the delete of the stack.
 */
class CfnOwnRecordDeleteTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "own";
    private static final String ARN = "arn:aws:%s:us-east-1:" + ACCOUNT + ":";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/role";
    private static final String QUEUE = ARN.formatted("sqs");

    /**
     * A type with two sets of properties, the second of which replaces what the first makes.
     *
     * @param before what the first makes, and {@code after} what the second does, as {@link #live} has them
     */
    private record Kind(String type, String first, String second, String before, String after) {

        @Override
        public String toString() {
            return type;
        }
    }

    private static final List<Kind> KINDS = List.of(
            new Kind("AWS::Logs::LogStream",
                    "{'LogGroupName': 'one', 'LogStreamName': 'events'}",
                    "{'LogGroupName': 'two', 'LogStreamName': 'events'}", "one/events", "two/events"),
            new Kind("AWS::Pipes::Pipe",
                    "{'Name': 'one', 'Source': '%1$sa', 'Target': '%1$sb', 'RoleArn': '%2$s'}".formatted(QUEUE, ROLE),
                    "{'Name': 'two', 'Source': '%1$sa', 'Target': '%1$sb', 'RoleArn': '%2$s'}".formatted(QUEUE, ROLE),
                    "one", "two"),
            new Kind("AWS::SES::ReceiptRule",
                    "{'RuleSetName': 'one', 'Rule': {'Name': 'store'}}",
                    "{'RuleSetName': 'two', 'Rule': {'Name': 'store'}}", "one/store", "two/store"),
            new Kind("AWS::SES::ConfigurationSetEventDestination",
                    "{'ConfigurationSetName': 'one', 'EventDestination': %s}".formatted(destination()),
                    "{'ConfigurationSetName': 'two', 'EventDestination': %s}".formatted(destination()),
                    "one/events", "two/events"),
            new Kind("AWS::ApiGateway::Stage",
                    "{'RestApiId': 'one', 'StageName': 'live', 'DeploymentId': 'd'}",
                    "{'RestApiId': 'two', 'StageName': 'live', 'DeploymentId': 'd'}", "one/live", "two/live"),
            new Kind("AWS::StepFunctions::StateMachine",
                    "{'StateMachineName': 'one', 'RoleArn': '%s', 'DefinitionString': '{}'}".formatted(ROLE),
                    "{'StateMachineName': 'two', 'RoleArn': '%s', 'DefinitionString': '{}'}".formatted(ROLE),
                    machine("one"), machine("two")));

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    /** What there is, with when it was made. */
    private final Map<String, Instant> live = new TreeMap<>();
    private final Map<String, StateMachine> machines = new TreeMap<>();
    private String updateReplacePolicy = "Delete";
    private int failingDeletes;
    private int changes;
    private final CloudFormationService service = CloudFormationServiceFixture.create(new CfnResourceDispatcher(mapper,
            new CloudFormationResourceRegistry(List.of(new LogsLogStreamCfnProvisioner(logs()),
                    new PipesCfnProvisioner(pipes(), mapper),
                    new SesReceiptRuleCfnProvisioner(rules(), mock(SesIdentityService.class)),
                    new SesEventDestinationCfnProvisioner(destinations()),
                    new ApiGatewayRestApiCfnProvisioner(stages(), null, mapper, CfnResourceAccesses.unchecked()),
                    new StepFunctionsCfnProvisioner(machines(), null, mapper), new Failing())),
            mock(CfnDynamicReferences.class), null, CfnResourceAccesses.unchecked()));

    private static Stream<Arguments> cases() {
        return KINDS.stream().flatMap(kind -> Stream.of(true, false).flatMap(rolledBack -> Stream.of(true, false)
                .map(withTheStack -> Arguments.of(kind, rolledBack, withTheStack))));
    }

    /**
     * @param rolledBack   whether a later resource fails the update, so that what it made is to be deleted, not what it
     *                     replaced
     * @param withTheStack whether the stack is deleted next; else it is updated again
     */
    @ParameterizedTest
    @MethodSource("cases")
    void whatIsNotDeletedStaysWithTheStack(Kind kind, boolean rolledBack, boolean withTheStack) throws Exception {
        run("CREATE", kind, kind.first(), false);
        assertEquals("CREATE_COMPLETE", stack().getStatus());
        assertEquals(Set.of(kind.before()), live.keySet());

        failingDeletes = rolledBack ? 1 : UpdateCleanupResult.MAX_ATTEMPTS;
        run("UPDATE", kind, kind.second(), rolledBack);
        assertEquals(rolledBack ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_COMPLETE", stack().getStatus());
        assertEquals(Set.of(kind.before(), kind.after()), live.keySet());
        List<String> reasons = reasons();
        assertEquals(1, reasons.size(), reasons.toString());
        assertTrue(reasons.getFirst().contains("Not now"), reasons.getFirst());

        failingDeletes = 0;
        String stackId = stack().getStackId();
        if (withTheStack) {
            service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
            assertEquals(Set.of(), live.keySet());
        } else {
            run("UPDATE", kind, rolledBack ? kind.first() : kind.second(), false);
            assertEquals("UPDATE_COMPLETE", stack().getStatus());
            assertEquals(Set.of(rolledBack ? kind.before() : kind.after()), live.keySet());
        }
        assertEquals(reasons, reasons(stackId));
    }

    private static List<Kind> types() {
        return KINDS;
    }

    /** What {@code UpdateReplacePolicy} keeps is no debt of the stack. */
    @ParameterizedTest
    @MethodSource("types")
    void whatIsRetainedStaysWithoutTheStack(Kind kind) throws Exception {
        updateReplacePolicy = "Retain";
        run("CREATE", kind, kind.first(), false);
        run("UPDATE", kind, kind.second(), false);

        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(List.of(), reasons());
        service.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals(Set.of(kind.before()), live.keySet());
    }

    /** The name of a pipe is free once it is gone, so what has it later need not be what the stack left. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPipeThatWasMadeSinceUnderTheNameOfOneThatIsLeftStays(boolean rolledBack) throws Exception {
        Kind pipe = KINDS.stream().filter(kind -> "AWS::Pipes::Pipe".equals(kind.type())).findFirst().orElseThrow();
        run("CREATE", pipe, pipe.first(), false);
        failingDeletes = rolledBack ? 1 : UpdateCleanupResult.MAX_ATTEMPTS;
        run("UPDATE", pipe, pipe.second(), rolledBack);
        assertEquals(1, reasons().size());

        failingDeletes = 0;
        live.put(rolledBack ? pipe.after() : pipe.before(), Instant.ofEpochSecond(1_800_000_000L));
        run("UPDATE", pipe, rolledBack ? pipe.first() : pipe.second(), false);
        assertEquals("UPDATE_COMPLETE", stack().getStatus());
        assertEquals(Set.of(pipe.before(), pipe.after()), live.keySet());
    }

    private void run(String kindOfChange, Kind kind, String properties, boolean fails) throws Exception {
        ObjectNode template = mapper.createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        resources.putObject("One").put("Type", kind.type()).put("UpdateReplacePolicy", updateReplacePolicy)
                .set("Properties", mapper.readTree(properties.replace('\'', '"')));
        resources.putObject("Later").put("Type", Failing.TYPE).put("DependsOn", "One")
                .putObject("Properties").put("Value", fails ? "fail" : "" + changes);
        String name = "change-" + ++changes;
        service.createChangeSet(STACK, name, kindOfChange, template.toString(), null, Map.of(), List.of(), Map.of(),
                REGION);
        service.executeChangeSet(STACK, name, REGION).get(30, TimeUnit.SECONDS);
    }

    private Stack stack() {
        return service.describeStacks(STACK, REGION, ACCOUNT).getFirst();
    }

    private List<String> reasons() {
        return reasons(stack().getStackId());
    }

    private List<String> reasons(String stackId) {
        return service.describeStackEvents(stackId, REGION).stream()
                .filter(event -> "One".equals(event.getLogicalResourceId())
                        && "DELETE_FAILED".equals(event.getResourceStatus()))
                .map(StackEvent::getResourceStatusReason).toList();
    }

    private static String destination() {
        return "{'Name': 'events', 'Enabled': true, 'MatchingEventTypes': ['send'], 'SnsDestination': {'TopicARN': '"
                + ARN.formatted("sns") + "events'}}";
    }

    private static String machine(String name) {
        return ARN.formatted("states") + "stateMachine:" + name;
    }

    private Instant make(String name) {
        if (live.containsKey(name)) {
            throw new AwsException("ConflictException", name + " is there already", 400);
        }
        Instant now = Instant.ofEpochSecond(1_700_000_000L + changes);
        live.put(name, now);
        return now;
    }

    private Object delete(String name) {
        if (failingDeletes-- > 0) {
            throw new AwsException("InternalFailure", "Not now", 500);
        }
        live.remove(name);
        return null;
    }

    private Object deleteIn(InvocationOnMock call) {
        return delete(call.getArgument(0) + "/" + call.getArgument(1));
    }

    private CloudWatchLogsService logs() {
        CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
        doAnswer(call -> make(call.getArgument(0) + "/" + call.getArgument(1)))
                .when(logs).createLogStream(anyString(), anyString(), anyString());
        doAnswer(this::deleteIn).when(logs).deleteLogStream(anyString(), anyString(), anyString());
        return logs;
    }

    private PipesService pipes() {
        PipesService pipes = mock(PipesService.class);
        when(pipes.createPipe(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any())).thenAnswer(call -> pipe(call.getArgument(0), make(call.getArgument(0))));
        when(pipes.describePipe(anyString(), any())).thenAnswer(call -> {
            Instant made = live.get(call.<String>getArgument(0));
            if (made == null) {
                throw new AwsException("NotFoundException", "No pipe", 404);
            }
            return pipe(call.getArgument(0), made);
        });
        when(pipes.updatePipe(anyString(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> pipe(call.getArgument(0), live.get(call.<String>getArgument(0))));
        doAnswer(call -> delete(call.getArgument(0))).when(pipes).deletePipe(anyString(), anyString());
        return pipes;
    }

    private static Pipe pipe(String name, Instant made) {
        Pipe pipe = new Pipe();
        pipe.setName(name);
        pipe.setArn(ARN.formatted("pipes") + "pipe/" + name);
        pipe.setSource(QUEUE + "a");
        pipe.setCreationTime(made);
        return pipe;
    }

    private SesReceiptRuleService rules() {
        SesReceiptRuleService rules = mock(SesReceiptRuleService.class);
        doAnswer(call -> make(call.getArgument(0) + "/" + call.<ReceiptRule>getArgument(1).getName()))
                .when(rules).createReceiptRule(anyString(), any(), any(), anyString(), any());
        doAnswer(this::deleteIn).when(rules).deleteReceiptRule(anyString(), anyString(), anyString());
        return rules;
    }

    private SesConfigurationSetService destinations() {
        SesConfigurationSetService sets = mock(SesConfigurationSetService.class);
        doAnswer(call -> make(call.getArgument(0) + "/" + call.getArgument(1))).when(sets)
                .createEventDestination(anyString(), anyString(), any(EventDestination.class), any(), anyString(),
                        anyBoolean());
        doAnswer(this::deleteIn).when(sets).deleteEventDestination(anyString(), anyString(), anyString());
        return sets;
    }

    private ApiGatewayService stages() {
        ApiGatewayService stages = mock(ApiGatewayService.class);
        when(stages.getStage(anyString(), anyString(), anyString())).thenAnswer(call -> {
            if (!live.containsKey(call.getArgument(1) + "/" + call.getArgument(2))) {
                throw new AwsException("NotFoundException", "Invalid stage identifier specified", 404);
            }
            return stage(call.getArgument(2));
        });
        when(stages.createStage(anyString(), anyString(), any())).thenAnswer(call -> {
            String name = (String) call.<Map<String, Object>>getArgument(2).get("stageName");
            make(call.getArgument(1) + "/" + name);
            return stage(name);
        });
        doAnswer(call -> delete(call.getArgument(1) + "/" + call.getArgument(2)))
                .when(stages).deleteStage(anyString(), anyString(), anyString());
        return stages;
    }

    private static Stage stage(String name) {
        Stage stage = new Stage();
        stage.setStageName(name);
        stage.setDeploymentId("d");
        return stage;
    }

    private StepFunctionsService machines() {
        StepFunctionsService service = mock(StepFunctionsService.class);
        when(service.createStateMachine(anyString(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> made(call.getArgument(0), "first"));
        when(service.createStateMachineWithRevisionId(anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyString())).thenAnswer(call -> made(call.getArgument(0), call.getArgument(9)));
        when(service.describeStateMachine(anyString())).thenAnswer(call -> {
            if (!live.containsKey(call.<String>getArgument(0))) {
                throw new AwsException("StateMachineDoesNotExist", "No state machine", 400);
            }
            return machines.get(call.<String>getArgument(0));
        });
        doAnswer(call -> delete(call.getArgument(0))).when(service).deleteStateMachine(anyString());
        when(service.deleteStateMachineIfRevisionMatches(anyString(), anyString())).thenAnswer(call -> {
            delete(call.getArgument(0));
            return true;
        });
        return service;
    }

    private StateMachine made(String name, String revision) {
        StateMachine machine = new StateMachine();
        machine.setName(name);
        machine.setStateMachineArn(machine(name));
        machine.setType("STANDARD");
        machine.setRoleArn(ROLE);
        machine.setDefinition("{}");
        machine.setRevisionId(revision);
        machine.setCreationDate(make(machine(name)).getEpochSecond());
        machines.put(machine(name), machine);
        return machine;
    }

    /** Fails where its {@code Value} says so. */
    private static final class Failing implements CfnResourceProvisioner {

        static final String TYPE = "AWS::SQS::Queue";

        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if ("fail".equals(ctx.resolveOptional(properties, "Value"))) {
                throw new AwsException("InternalFailure", "Later", 500);
            }
            resource.setPhysicalId("later");
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            // There is nothing.
        }
    }
}
