package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * An update that made another resource in place of the one it was to change, and failed then, deletes that one again
 * where it may: over every type of {@code aws/cfn-handler-requests.json} whose delete asks for something.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CfnFailedReplacementTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TOPIC = "AWS::SNS::Topic";
    private static final String SNAPSHOT = "__FlociTestSnapshot";
    /** A resource that an update adds, and that fails once the other one is done. */
    private static final String LATER = ", \"Later\": {\"Type\": \"%s\", \"DependsOn\": \"One\"}".formatted(TOPIC);
    private static final String ALL = allow("*", "*");
    private static final String NONE = allow("none:None", "*");
    /** The types whose handler has no permissions of its own for a delete. */
    private static final Set<String> UNASKED = Set.of("AWS::ACMPCA::Certificate", "AWS::ApiGateway::Account",
            "AWS::AppSync::GraphQLSchema", "AWS::ECS::PrimaryTaskSet", "AWS::EMR::Step");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final List<String> deleted = new ArrayList<>();
    private String policy;
    private String afterTheWrite;
    private String made;
    /** Whether an update finds the resource gone. */
    private boolean gone;
    /** Whether a resource can not be deleted at the moment. */
    private boolean busy;
    private boolean withoutRollback;
    private final CloudFormationService service = CloudFormationServiceFixture.create(new CfnResourceDispatcher(mapper,
            new CloudFormationResourceRegistry(List.of(new Replacing())), mock(CfnDynamicReferences.class), null,
            CfnResourceAccesses.enforcing(() -> policy)));

    @BeforeEach
    void allowEverything() {
        policy = ALL;
        afterTheWrite = null;
        gone = false;
        busy = false;
        withoutRollback = false;
        deleted.clear();
    }

    @ParameterizedTest
    @MethodSource("asked")
    void theReplacementIsDeletedOnlyByWhoMay(String type) throws Exception {
        String stack = type.replace("::", "-");
        run(stack, "CREATE", type, "one");

        afterTheWrite = NONE;
        run(stack, "UPDATE", type, "two");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        assertEquals(List.of(), deleted);
        assertEquals("one", stack(stack).getResources().get("One").getPhysicalId());
        assertEquals(1, reasonsOfKept(stack, "two").size());
        assertThat(reasonsOfKept(stack, "two").getFirst(), containsString("is not authorized to perform: "));

        policy = ALL;
        afterTheWrite = ALL;
        run(stack, "UPDATE", type, "three");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        assertEquals(List.of("three"), deleted);
        assertEquals(List.of(), reasonsOfKept(stack, "three"));

        afterTheWrite = null;
        run(stack, "UPDATE", type, "four");
        assertEquals("UPDATE_COMPLETE", stack(stack).getStatus());
        assertEquals(Set.of("one", "two", "three"), Set.copyOf(deleted));
    }

    /** CloudFormation deletes a new resource once the stack is rolled back, so one that stays does not undo that. */
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void oneThatCannotBeDeletedGoesWithTheNextUpdateOrTheStack(boolean laterFails, boolean withTheStack)
            throws Exception {
        String stack = "busy-" + laterFails + "-" + withTheStack;
        run(stack, "CREATE", TOPIC, "one");

        busy = true;
        afterTheWrite = laterFails ? null : ALL;
        run(stack, "UPDATE", TOPIC, "two", laterFails ? LATER : "");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        assertEquals("one", stack(stack).getResources().get("One").getPhysicalId());
        assertEquals(List.of("It is in use."), reasonsOfKept(stack, "two"));
        assertEquals(List.of(), deleted);

        busy = false;
        afterTheWrite = null;
        if (withTheStack) {
            service.deleteStack(stack, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        } else {
            run(stack, "UPDATE", TOPIC, "three");
            assertEquals("UPDATE_COMPLETE", stack(stack).getStatus());
        }
        assertEquals(Set.of("one", "two"), Set.copyOf(deleted));
        assertEquals(2, deleted.size());
    }

    /** The replaced one is the only one with the stack's data, until an update gets through. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUpdateThatIsLeftFailedDeletesNothingItReplaced(boolean withTheStack) throws Exception {
        String stack = "left-" + withTheStack;
        run(stack, "CREATE", TOPIC, "one");
        withoutRollback = true;
        run(stack, "UPDATE", TOPIC, "two", LATER);
        assertEquals("UPDATE_FAILED", stack(stack).getStatus());
        run(stack, "UPDATE", TOPIC, "three", LATER);
        assertEquals("UPDATE_FAILED", stack(stack).getStatus());
        assertEquals("three", stack(stack).getResources().get("One").getPhysicalId());
        assertEquals(List.of(), deleted);

        if (withTheStack) {
            service.deleteStack(stack, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
            assertEquals(Set.of("one", "two", "three"), Set.copyOf(deleted));
        } else {
            run(stack, "UPDATE", TOPIC, "four");
            assertEquals("UPDATE_COMPLETE", stack(stack).getStatus());
            assertEquals(Set.of("one", "two", "three"), Set.copyOf(deleted));
        }
    }

    @Test
    void everyOtherTypeHasNoRequestToAskFor() {
        assertEquals(new TreeSet<>(UNASKED), types().stream().filter(type -> !asked().contains(type))
                .collect(Collectors.toCollection(TreeSet::new)));
    }

    @Test
    void theRightToDeleteTheResourceBeforeItIsNone() throws Exception {
        String before = "arn:aws:sns:us-east-1:000000000000:before";
        String after = "arn:aws:sns:us-east-1:000000000000:after";
        run("names", "CREATE", TOPIC, before);

        afterTheWrite = allow("sns:DeleteTopic", before);
        run("names", "UPDATE", TOPIC, after);
        assertEquals(List.of(), deleted);
        assertThat(reasonsOfKept("names", after).getFirst(), containsString(after));

        policy = ALL;
        afterTheWrite = allow("sns:DeleteTopic", after);
        run("names", "UPDATE", TOPIC, after);
        assertEquals(List.of(after), deleted);
    }

    /** One of the name the resource had, as that was gone, is what the resource has then. */
    @Test
    void oneThatKeepsTheNameFailsTheRollbackWhereItStays() throws Exception {
        run("same", "CREATE", TOPIC, "one");

        afterTheWrite = NONE;
        run("same", "UPDATE", TOPIC, "one");

        assertEquals("UPDATE_ROLLBACK_FAILED", stack("same").getStatus());
        assertThat(stack("same").getResources().get("One").getStatusReason(), startsWith("Could not remove one"));
        assertEquals(List.of(), deleted);
    }

    @Test
    void whatAFailedCreateMadeIsLeftToTheRollbackThatAsks() throws Exception {
        afterTheWrite = NONE;
        run("refused", "CREATE", TOPIC, "one");
        assertEquals("ROLLBACK_FAILED", stack("refused").getStatus());
        StackResource kept = stack("refused").getResources().get("One");
        assertEquals("one", kept.getPhysicalId());
        assertEquals("DELETE_FAILED", kept.getStatus());
        assertThat(kept.getStatusReason(), containsString(refusalOf("sns:DeleteTopic")));
        assertEquals(List.of(), deleted);

        policy = ALL;
        afterTheWrite = ALL;
        run("allowed", "CREATE", TOPIC, "two");
        assertEquals("ROLLBACK_COMPLETE", stack("allowed").getStatus());
        assertEquals("two", deleted.getFirst());
    }

    /** The update found the resource gone and made it again, and a later one failed. */
    @Test
    void oneThatWasMadeAgainIsDeletedInTheRollbackOnlyByWhoMay() throws Exception {
        run("again", "CREATE", TOPIC, "one");
        gone = true;
        afterTheWrite = allow("sns:SetTopicAttributes", "*");
        run("again", "UPDATE", TOPIC, "two", LATER);
        assertEquals("UPDATE_ROLLBACK_FAILED", stack("again").getStatus());
        assertThat(stack("again").getResources().get("One").getStatusReason(),
                containsString(refusalOf("sns:DeleteTopic")));
        assertEquals(List.of(), deleted);

        policy = allow("sns:DeleteTopic", "*");
        service.continueUpdateRollback("again", List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("again").getStatus());
        assertEquals(List.of("two"), deleted);
        assertEquals("one", stack("again").getResources().get("One").getPhysicalId());
    }

    private static List<String> asked() {
        return types().stream().filter(type -> !CfnHandlerRequests.needs(type, Work.DELETE).isEmpty()).toList();
    }

    private static Set<String> types() {
        return CfnFailedUpdateUndoTest.types();
    }

    private static String allow(String action, String resource) {
        return """
                {"Statement": {"Effect": "Allow", "Resource": "%s", "Action": "%s"}}""".formatted(resource, action);
    }

    private void run(String stack, String kind, String type, String id) throws Exception {
        run(stack, kind, type, id, "");
    }

    private void run(String stack, String kind, String type, String id, String later) throws Exception {
        made = id;
        String name = kind.toLowerCase()
                + ("CREATE".equals(kind) ? "" : service.describeStackEvents(stack, REGION).size());
        String template = """
                {"Resources": {"One": {"Type": "%s", "Properties": {"Any": "%s"}}%s}}"""
                .formatted(type, name, later);
        service.createChangeSet(stack, name, kind, template, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSetForRequest(stack, name, REGION, withoutRollback, null).get(30, TimeUnit.SECONDS);
    }

    private Stack stack(String name) {
        return service.describeStacks(name, REGION, ACCOUNT).getFirst();
    }

    private List<String> reasonsOfKept(String stack, String physicalId) {
        return service.describeStackEvents(stack, REGION).stream()
                .filter(event -> physicalId.equals(event.getPhysicalResourceId())
                        && "DELETE_FAILED".equals(event.getResourceStatus()))
                .map(StackEvent::getResourceStatusReason).toList();
    }

    /** Makes another resource with every provision, and fails an update after that. */
    private final class Replacing implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return types();
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if ("Later".equals(resource.getLogicalId())) {
                policy = afterTheWrite == null ? policy : afterTheWrite;
                throw new AwsException("InternalFailure", "Later", 500);
            }
            if (gone) {
                resource.setPhysicalId(made);
                CfnRollback.recordCreatedByUpdate(resource, ctx, SNAPSHOT);
                return;
            }
            Map<String, String> before = new HashMap<>(resource.getAttributes());
            resource.setPhysicalId(made);
            CfnRollback.guarded(resource, ctx, true, () -> delete(TOPIC, made, REGION), () -> { }, () -> {
                if (afterTheWrite != null) {
                    policy = afterTheWrite;
                    throw new AwsException("InternalFailure", "Half way", 500);
                }
            });
            resource.getAttributes().put("Arn", made);
            ReplacementCleanup.record(resource, ctx, before);
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
            return snapshot == null ? ReplacementCleanup.rollback(resource, this::delete)
                    : CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT, null,
                            (id, region) -> delete(TOPIC, id, region));
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            if (busy) {
                throw new AwsException("ResourceInUse", "It is in use.", 400);
            }
            deleted.add(physicalId);
        }
    }
}
