package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;

/** A value of another kind than expected in a template never leaves a stack in an operation that does not end. */
class CloudFormationFailedUpdateShapesTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TEMPLATE = """
            {"Parameters": {"Text": {"Type": "String", "Default": "1"}},
             "Mappings": {"Map": {"one": {"two": "1"}}},
             "Conditions": {"Is": {"Fn::Equals": ["1", "1"]}},
             "Resources": {
               "First": {"Type": "AWS::SQS::Queue", "Properties": {"DelaySeconds": %1$d}},
               "Second": {"Type": "AWS::SQS::Queue", "DependsOn": ["First"], "Condition": "Is",
                 "Properties": {"DelaySeconds": %1$d, "QueueName": {"Fn::GetAtt": ["First", "QueueName"]},
                   "KmsMasterKeyId": {"Fn::Sub": ["${Text} ${First} ${A}", {"A": "a"}]},
                   "VisibilityTimeout": {"Fn::FindInMap": ["Map", "one", "two"]}}},
               "Third": {"Type": "AWS::SQS::Queue", "DependsOn": "Second",
                 "Properties": {"Tags": [{"Key": "a", "Value": {"Ref": "Text"}}]}}},
             "Outputs": {"Out": {"Value": {"Ref": "First"}}}}""";
    private static final List<String> PLACES = List.of("/Parameters/Text/Default", "/Mappings/Map/one/two",
            "/Mappings/Map/one", "/Conditions/Is", "/Resources/Second", "/Resources/Second/DependsOn",
            "/Resources/Second/Condition", "/Resources/Second/DeletionPolicy", "/Resources/Second/UpdateReplacePolicy",
            "/Resources/Second/CreationPolicy", "/Resources/Second/UpdatePolicy", "/Resources/Second/Metadata",
            "/Resources/Second/Properties", "/Resources/Second/Properties/DelaySeconds",
            "/Resources/Second/Properties/QueueName/Fn::GetAtt",
            "/Resources/Second/Properties/KmsMasterKeyId/Fn::Sub",
            "/Resources/Second/Properties/VisibilityTimeout/Fn::FindInMap", "/Resources/Third/DependsOn",
            "/Resources/Third/Properties", "/Resources/Third/Properties/Tags",
            "/Resources/Third/Properties/Tags/0/Value/Ref", "/Outputs/Out", "/Outputs/Out/Value");
    private static final List<String> SHAPES = List.of("[\"x\"]", "[[\"x\"]]", "[]", "[1, 2]", "{}", "{\"a\": [\"x\"]}",
            "{\"Ref\": [\"x\"]}", "{\"Ref\": \"First\"}", "{\"Fn::If\": []}", "{\"Fn::Sub\": 1}", "7", "true", "null",
            "\"\"");

    private volatile boolean failing;
    private boolean disablesRollback;
    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class, call ->
            switch (call.getMethod().getName()) {
                case "provision" -> resource(call.getArgument(0), call.getArgument(1));
                case "rollsBackByPreviousProperties" -> true;
                case "provisionPreviousProperties" -> restored(call.getArgument(0));
                case "attributeValue" -> StringNode.valueOf(call.getArgument(2));
                case "referenceValue" -> call.getArgument(1);
                case "deleteRefusal" -> Optional.empty();
                case "completeDeleteCleanup", "completeUpdate" -> UpdateCleanupResult.notApplicable();
                default -> RETURNS_DEFAULTS.answer(call);
            });
    private final CloudFormationService service = CloudFormationServiceFixture.create(dispatcher, mock(S3Service.class),
            Clock.systemUTC(), new InMemoryStorageFactory("000000000000"));

    @AfterEach
    void stop() {
        service.stop();
    }

    /**
     * @param inTheUpdate whether the update that fails has the value, or the template before it
     * @param rollsBack   whether it is rolled back, which fails too and is continued
     */
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void anUpdateThatFailsEndsWhateverItsTemplateHas(boolean inTheUpdate, boolean rollsBack) throws Exception {
        disablesRollback = !rollsBack;
        List<String> endless = new ArrayList<>();
        Set<String> taken = new TreeSet<>();
        Set<String> reached = new TreeSet<>();
        int number = 0;
        for (String place : PLACES) {
            for (String shape : SHAPES) {
                String shaped = with(place, MAPPER.readTree(shape), inTheUpdate ? 2 : 1);
                String plain = TEMPLATE.formatted(inTheUpdate ? 1 : 2);
                String stack = "shaped-" + number++;
                failing = false;
                String created = run(stack, "CREATE", inTheUpdate ? plain : shaped);
                if ("REFUSED".equals(created)) {
                    continue;
                }
                if (!"CREATE_COMPLETE".equals(created)) {
                    taken.add(place);
                    continue;
                }
                failing = true;
                String failed = run(stack, "UPDATE", inTheUpdate ? shaped : plain);
                failing = false;
                if (!"REFUSED".equals(failed)) {
                    taken.add(place);
                }
                String next = rollsBack ? continueRollback(stack)
                        : number % 2 == 0 ? run(stack, "UPDATE", TEMPLATE.formatted(3)) : rollBack(stack);
                if ((rollsBack ? "UPDATE_ROLLBACK_FAILED" : "UPDATE_FAILED").equals(failed)) {
                    reached.add(place);
                }
                if (failed.endsWith("IN_PROGRESS") || next.endsWith("IN_PROGRESS")
                        || status(stack).endsWith("IN_PROGRESS")) {
                    endless.add(place + " " + shape + ": " + failed + ", " + next);
                }
            }
        }
        assertEquals(List.of(), endless);
        assertEquals(taken, reached, "Each place that a request takes a value in lets an update fail with one");
    }

    private static String with(String place, JsonNode value, int delay) {
        ObjectNode template = (ObjectNode) MAPPER.readTree(TEMPLATE.formatted(delay));
        int name = place.lastIndexOf('/');
        ((ObjectNode) template.at(place.substring(0, name))).set(place.substring(name + 1), value);
        return template.toString();
    }

    /** @return the status the stack has when the operation is over, or REFUSED where the request was */
    private String run(String stack, String kind, String template) throws Exception {
        try {
            ChangeSet changeSet = service.createChangeSet(stack, kind.toLowerCase(), kind, template, null, Map.of(),
                    List.of(), Map.of(), REGION);
            end(service.executeChangeSetForRequest(stack, changeSet.getChangeSetName(), REGION,
                    disablesRollback && "UPDATE".equals(kind), null));
        } catch (AwsException refused) {
            return "REFUSED";
        }
        return status(stack);
    }

    private String rollBack(String stack) throws Exception {
        if (!"UPDATE_FAILED".equals(status(stack))) {
            return status(stack);
        }
        service.rollbackStack(stack, false, REGION, null, null, null);
        for (int wait = 0; wait < 1000 && status(stack).endsWith("IN_PROGRESS"); wait++) {
            Thread.sleep(1);
        }
        return status(stack);
    }

    private String continueRollback(String stack) throws Exception {
        if ("UPDATE_ROLLBACK_FAILED".equals(status(stack))) {
            end(service.continueUpdateRollback(stack, List.of(), false, REGION));
        }
        return status(stack);
    }

    private static void end(Future<?> operation) throws Exception {
        try {
            operation.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException brokenOff) {
            // The status tells.
        }
    }

    private String status(String stack) {
        Stack described = service.describeStacks(stack, REGION).getFirst();
        return described.getStatus();
    }

    private StackResource restored(StackResource previous) {
        return resource(previous.getLogicalId(), previous.getResourceType(), failing);
    }

    private StackResource resource(String logicalId, String type) {
        return resource(logicalId, type, failing && "Second".equals(logicalId));
    }

    private static StackResource resource(String logicalId, String type, boolean fails) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(type);
        resource.setPhysicalId(logicalId + "-id");
        resource.getAttributes().put("QueueName", logicalId);
        resource.setStatus(fails ? "CREATE_FAILED" : "CREATE_COMPLETE");
        resource.setStatusReason(fails ? "refused" : null);
        return resource;
    }
}
