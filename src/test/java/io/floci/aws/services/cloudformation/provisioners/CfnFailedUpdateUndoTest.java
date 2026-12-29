package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnRequestRefusedException;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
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
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

/**
 * An update that fails half way is put back by its provisioner, which takes what the rollback of the stack does: over
 * every type of {@code aws/cfn-handler-requests.json} whose update asks for something. The types it does not reach are
 * in {@code cloudformation/failed-update-undo-not-reached.tsv}, each with the reason.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CfnFailedUpdateUndoTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Path NOT_REACHED =
            Path.of("src/test/resources/cloudformation/failed-update-undo-not-reached.tsv");
    private static final Path SURFACE = Path.of("src/test/resources/cloudformation/schema-surface.tsv");
    private static final Pattern REFUSED = Pattern.compile("not authorized to perform: ([\\w-]+:\\w+)");
    private static final String REPLACED = "replaces the resource";
    private static final String UNASKED = "asks for nothing";
    private static final String UNWRITTEN = "is not made";
    private static final String SNAPSHOT = "__FlociTestUpdateSnapshot";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final List<String> done = new ArrayList<>();
    private String policy;
    private String afterTheWrite;
    /** Whether the provisioner leaves the undo to the rollback of the stack. */
    private boolean leaves;
    private int failingUndos;
    private boolean writesSystemTags;
    /** Whether the provisioner notes what its update changes. */
    private boolean records;
    /** Whether the update makes another entity instead of changing the one there is. */
    private boolean replaces;
    /** Whether the provisioner undoes an update by a record of its own alone. */
    private boolean looksForItsRecord;
    /** Whether the provisioner keeps its record for the rollback, and makes no update while it has one. */
    private boolean waitsForTheUndo;
    private boolean dropsTheRecord;
    /** Whether a failed update is left as it is, with {@code DisableRollback}. */
    private boolean keepsFailures;
    private int changeSets;
    private AwsException failure;
    /** What the updates of a type came to that do not reach the undo. */
    private final Set<String> others = new TreeSet<>();
    private final CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(mapper,
            new CloudFormationResourceRegistry(List.of(new Failing())), mock(CfnDynamicReferences.class), null,
            CfnResourceAccesses.enforcing(() -> policy));
    private final CloudFormationService service = CloudFormationServiceFixture.create(dispatcher);

    @BeforeEach
    void allowEverything() {
        policy = allow("*");
        afterTheWrite = null;
        leaves = false;
        failingUndos = 0;
        writesSystemTags = false;
        records = true;
        replaces = false;
        looksForItsRecord = false;
        waitsForTheUndo = false;
        dropsTheRecord = false;
        keepsFailures = false;
        failure = new AwsException("InternalFailure", "Half way", 500);
        done.clear();
    }

    @ParameterizedTest
    @MethodSource("reached")
    void aFailedUpdateIsUndoneOnlyByWhoMay(String type, Update update) throws Exception {
        String stack = type.replace("::", "-");
        run(stack, "CREATE", type, update.before());

        done.clear();
        afterTheWrite = allow();
        run(stack, "UPDATE", type, update.after());
        assertEquals(List.of("write"), done);
        Set<String> actions = new TreeSet<>();
        Stack failed = stack(stack);
        while (!"UPDATE_ROLLBACK_COMPLETE".equals(failed.getStatus())) {
            assertEquals("UPDATE_ROLLBACK_FAILED", failed.getStatus());
            StackResource resource = failed.getResources().get("One");
            assertEquals("UPDATE_FAILED", resource.getStatus());
            Matcher refused = REFUSED.matcher(resource.getStatusReason());
            assertTrue(refused.find() && actions.add(refused.group(1)), resource.getStatusReason());
            assertEquals(List.of("write"), done);
            policy = allow(actions.toArray(String[]::new));
            service.continueUpdateRollback(stack, List.of(), false, REGION).get(30, TimeUnit.SECONDS);
            failed = stack(stack);
        }
        assertEquals(List.of("write", "undo"), done);

        policy = allow("*");
        done.clear();
        afterTheWrite = allow(actions.toArray(String[]::new));
        run(stack, "UPDATE", type, update.after());
        // The rollback of the stack writes the previous properties of some types once more.
        assertEquals(CfnRollbackPolicy.replays(type) ? List.of("write", "undo", "undo") : List.of("write", "undo"),
                done);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
    }

    /**
     * The rollback skipped a resource that it was refused the undo of, and the next update fails before it writes that.
     * The rollback of this one asks for what the undo takes too, and leaves the resource as it is where that is
     * refused.
     */
    @ParameterizedTest
    @MethodSource("undoneByTheirRecord")
    void theRollbackOfAnUpdateThatWroteNothingUndoesTheOneBeforeOnlyForWhoMay(String type, Update update)
            throws Exception {
        String stack = "wrote-nothing-" + leaves + dropsTheRecord + type.replace("::", "-");
        run(stack, "CREATE", type, update.before());
        afterTheWrite = allow();
        run(stack, "UPDATE", type, update.after());
        service.continueUpdateRollback(stack, List.of("One"), false, REGION).get(30, TimeUnit.SECONDS);
        waitsForTheUndo = true;

        Set<String> actions = new TreeSet<>();
        for (String left = updateInVain(stack, type, update, actions); left != null;
                left = updateInVain(stack, type, update, actions)) {
            assertTrue(left.startsWith("The following resource(s) are still as an earlier update left them: [One]. "),
                    left);
            Matcher refused = REFUSED.matcher(left);
            assertTrue(refused.find() && actions.add(refused.group(1)), left);
            assertEquals(List.of("write"), done);
        }

        assertFalse(actions.isEmpty());
        assertEquals(List.of("write", "undo"), done);
        assertFalse(dispatcher.requiresUpdateRecovery(stack(stack).getResources().get("One")));
    }

    /** As above, for a provisioner that leaves the undo of a failed update to the rollback of the stack. */
    @ParameterizedTest
    @MethodSource("undoneByTheirRecord")
    void soDoesThatOfOneThatLeavesTheUndoToTheStack(String type, Update update) throws Exception {
        leaves = true;
        theRollbackOfAnUpdateThatWroteNothingUndoesTheOneBeforeOnlyForWhoMay(type, update);
    }

    /** As above, where that provisioner drops the record of the update before first. */
    @ParameterizedTest
    @MethodSource("undoneByTheirRecord")
    void soDoesThatOfOneThatDropsTheRecordFirst(String type, Update update) throws Exception {
        dropsTheRecord = true;
        soDoesThatOfOneThatLeavesTheUndoToTheStack(type, update);
    }

    /** @return the reason of the stack once an update is rolled back by who may only do {@code actions} */
    private String updateInVain(String stack, String type, Update update, Set<String> actions) throws Exception {
        policy = allow("*");
        afterTheWrite = allow(actions.toArray(String[]::new));
        run(stack, "UPDATE", type, update.after());
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        return stack(stack).getStatusReason();
    }

    /** Others get their previous properties again, which undoes nothing that only a skipped update gave. */
    Stream<Object[]> undoneByTheirRecord() {
        return reached().filter(row -> !CfnRollbackPolicy.replays((String) row[0]));
    }

    @ParameterizedTest
    @CsvSource({"AWS::WAFv2::RuleGroup, Description, wafv2:UpdateRuleGroup",
            "AWS::SQS::Queue, VisibilityTimeout, sqs:SetQueueAttributes"})
    void theStackUndoesWhatAProvisionerLeavesToIt(String type, String property, String action) throws Exception {
        String stack = "left-" + type.replace("::", "-");
        String before = "{\"%s\": \"1\"}".formatted(property);
        String after = "{\"%s\": \"2\"}".formatted(property);
        leaves = true;
        run(stack, "CREATE", type, before);

        afterTheWrite = allow("*");
        run(stack, "UPDATE", type, after);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        assertEquals(List.of("write", "undo"), done);
        // CloudFormation gives a queue no tags of its own.
        assertEquals(!"AWS::SQS::Queue".equals(type), writesSystemTags, "Whether it may put back CloudFormation's tags");

        done.clear();
        policy = allow("*");
        afterTheWrite = allow();
        run(stack, "UPDATE", type, after);
        assertEquals("UPDATE_ROLLBACK_FAILED", stack(stack).getStatus());
        assertEquals(List.of("write"), done);

        policy = allow(action);
        service.continueUpdateRollback(stack, List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        assertEquals(List.of("write", "undo"), done);
    }

    /** The first undo is the provisioner's own, or that of the stack. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUndoThatFailedIsTriedAgainWithWhatItTakes(boolean leftToTheStack) throws Exception {
        String type = "AWS::SQS::Queue";
        String stack = "tried-again-" + leftToTheStack;
        leaves = leftToTheStack;
        run(stack, "CREATE", type, "{\"VisibilityTimeout\": \"1\"}");

        afterTheWrite = allow("*");
        failingUndos = 1;
        run(stack, "UPDATE", type, "{\"VisibilityTimeout\": \"2\"}");
        StackResource resource = stack(stack).getResources().get("One");
        assertEquals("UPDATE_ROLLBACK_FAILED", stack(stack).getStatus());
        assertTrue(resource.getStatusReason().contains("Not now"), resource.getStatusReason());
        assertTrue(dispatcher.requiresUpdateRecovery(resource), "the next update writes every property");
        assertEquals(List.of("write"), done);

        service.continueUpdateRollback(stack, List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
        assertEquals(List.of("write", "undo"), done);
        assertFalse(dispatcher.requiresUpdateRecovery(stack(stack).getResources().get("One")));
    }

    /** Its provisioner finds nothing to put back and says that it is done. */
    @Test
    void anUndoWithoutARecordOfTheUpdateIsNotDone() throws Exception {
        String type = "AWS::SQS::Queue";
        records = false;
        run("unrecorded", "CREATE", type, "{\"VisibilityTimeout\": \"1\"}");

        afterTheWrite = allow();
        run("unrecorded", "UPDATE", type, "{\"VisibilityTimeout\": \"2\"}");
        assertEquals("UPDATE_ROLLBACK_FAILED", stack("unrecorded").getStatus());

        policy = allow("*");
        service.continueUpdateRollback("unrecorded", List.of(), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_FAILED", stack("unrecorded").getStatus());
        assertEquals(List.of("write"), done);
        assertTrue(dispatcher.requiresUpdateRecovery(stack("unrecorded").getResources().get("One")));

        service.continueUpdateRollback("unrecorded", List.of("One"), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("unrecorded").getStatus());
    }

    /** A former version of Floci failed the rollback over that delete, which is all that is left to do then. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aContinuedRollbackDeletesTheReplacementThatIsOwed(boolean ownRecord) {
        StackResource resource = owesTheDeleteOfTwo();
        looksForItsRecord = ownRecord;

        assertTrue(dispatcher.rollbackUpdate(resource, REGION, event -> fail(event.getResourceStatusReason())));

        assertEquals(List.of("delete two"), done);
        assertEquals("one", resource.getPhysicalId());
        assertEquals(Set.of(), ReplacementCleanup.owedPhysicalIds(resource));
    }

    @ParameterizedTest
    @CsvSource({"false, true, Not now", "true, true, Not now", "false, false, sqs:DeleteQueue"})
    void aContinuedRollbackIsDoneThoughTheReplacementStays(boolean ownRecord, boolean allowed, String reason) {
        StackResource resource = owesTheDeleteOfTwo();
        looksForItsRecord = ownRecord;
        failingUndos = 1;
        policy = allowed ? policy : allow();
        List<StackEvent> events = new ArrayList<>();

        assertTrue(dispatcher.rollbackUpdate(resource, REGION, events::add));

        assertEquals(1, events.size());
        assertEquals("two", events.getFirst().getPhysicalResourceId());
        assertEquals("DELETE_FAILED", events.getFirst().getResourceStatus());
        assertTrue(events.getFirst().getResourceStatusReason().contains(reason),
                events.getFirst().getResourceStatusReason());
        assertEquals(List.of(), done);
        assertEquals("one", resource.getPhysicalId());
        assertEquals(Set.of("two"), ReplacementCleanup.owedPhysicalIds(resource));
    }

    private static StackResource owesTheDeleteOfTwo() {
        StackResource resource = ProvisionContexts.resource("AWS::SQS::Queue", "One");
        resource.setPhysicalId("one");
        resource.getAttributes().put("Arn", "one");
        ReplacementCleanup.recordOrphan(resource, "two", "AWS::SQS::Queue", REGION);
        ReplacementCleanup.retryDelete(resource, "two");
        return resource;
    }

    /** The resource is as it was, so the next update has nothing to put right and deletes the other one. */
    @Test
    void aReplacementThatStayedWithRollbackDisabledIsLeftToTheCleanup() throws Exception {
        keepsFailures = true;
        replaceAndFail("kept");
        assertEquals("UPDATE_FAILED", stack("kept").getStatus());
        assertFalse(dispatcher.requiresUpdateRecovery(stack("kept").getResources().get("One")));

        allowEverything();
        keepsFailures = true;
        run("kept", "UPDATE", "AWS::SQS::Queue", "{\"VisibilityTimeout\": \"1\"}");
        assertEquals("UPDATE_COMPLETE", stack("kept").getStatus());
        assertEquals("one", stack("kept").getResources().get("One").getPhysicalId());
        assertEquals("delete two", done.getLast());
    }

    /** The next cleanup deletes it, and the rollback of the next update undoes that one. */
    @Test
    void aReplacementThatStayedIsNotTakenForTheNextUpdate() throws Exception {
        replaceAndFail("left-over");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("left-over").getStatus());

        allowEverything();
        leaves = true;
        afterTheWrite = allow("*");
        run("left-over", "UPDATE", "AWS::SQS::Queue", "{\"VisibilityTimeout\": \"3\"}");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("left-over").getStatus());
        assertEquals(List.of("write", "undo"), done);
        assertEquals(Set.of("two"),
                ReplacementCleanup.owedPhysicalIds(stack("left-over").getResources().get("One")));
    }

    private void replaceAndFail(String stack) throws Exception {
        String type = "AWS::SQS::Queue";
        run(stack, "CREATE", type, "{\"VisibilityTimeout\": \"1\"}");
        replaces = true;
        afterTheWrite = allow("*");
        failingUndos = 1;
        run(stack, "UPDATE", type, "{\"VisibilityTimeout\": \"2\"}");
        StackEvent left = service.describeStackEvents(stack, REGION).stream()
                .filter(event -> "DELETE_FAILED".equals(event.getResourceStatus())).findFirst().orElseThrow();
        assertEquals("two", left.getPhysicalResourceId());
        assertEquals("Not now", left.getResourceStatusReason());
        assertEquals("one", stack(stack).getResources().get("One").getPhysicalId());
        assertEquals(List.of("write"), done);
    }

    /** Such a type asks before it writes, so there is nothing to undo, and nobody is asked for the right to. */
    @Test
    void anUpdateOfAResourceThatIsRefusedARequestIsNotUndone() throws Exception {
        String type = "AWS::WAFv2::RuleGroup";
        leaves = true;
        run("refused", "CREATE", type, "{\"Description\": \"1\"}");

        failure = new CfnRequestRefusedException("AWS::SQS::Queue", null, "It may not.");
        afterTheWrite = allow();
        run("refused", "UPDATE", type, "{\"Description\": \"2\"}");

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("refused").getStatus());
        assertEquals(List.of("write"), done);
    }

    /** Nothing says that it changed anything, and its previous properties may have another value now. */
    @Test
    void aResourceThatCannotBeWrittenAgainStaysAsItsProvisionerLeftIt() throws Exception {
        String type = "AWS::WAFv2::RuleGroup";
        leaves = true;
        String before = "{\"Description\": {\"Fn::GetStackOutput\": {\"StackName\": \"other\", \"OutputName\": \"One\"}}}";
        run("other", "CREATE", type, "{\"Description\": \"1\"}", "{\"One\": {\"Value\": \"1\"}}");
        run("looked-up", "CREATE", type, before);

        afterTheWrite = allow("*");
        run("looked-up", "UPDATE", type, "{\"Description\": \"2\"}");

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("looked-up").getStatus());
        assertEquals(List.of("write"), done);
    }

    @Test
    void theUpdateAfterASkippedUndoWritesEveryProperty() throws Exception {
        String type = "AWS::Logs::LogGroup";
        String kept = "{\"RetentionInDays\": 1, \"KmsKeyId\": \"one\"}";
        run("skipped", "CREATE", type, kept);
        afterTheWrite = allow();
        run("skipped", "UPDATE", type, "{\"RetentionInDays\": 3, \"KmsKeyId\": \"one\"}");
        service.continueUpdateRollback("skipped", List.of("One"), false, REGION).get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack("skipped").getStatus());

        allowEverything();
        run("skipped", "UPDATE", type, "{\"RetentionInDays\": 1, \"KmsKeyId\": \"two\"}");
        run("skipped", "UPDATE", type, kept);

        assertEquals(List.of("write RetentionInDays", "write"), done);
    }

    @Test
    void theTypesThatAreNotReachedAreListedWithTheReason() throws IOException {
        Map<String, String> missing = new TreeMap<>();
        for (String type : types()) {
            others.clear();
            if (update(type) == null) {
                missing.put(type, others.isEmpty() ? "has no property to update" : String.join(", ", others));
            }
        }
        String actual = missing.entrySet().stream().map(entry -> entry.getKey() + "\t" + entry.getValue() + "\n")
                .collect(Collectors.joining());

        assertEquals(Files.readString(NOT_REACHED), actual);
    }

    record Update(String before, String after) {
    }

    Stream<Object[]> reached() {
        // The list is made before the first of its cases is set up, so with what the test before it left.
        allowEverything();
        List<Object[]> reached = new ArrayList<>();
        for (String type : types()) {
            Update update = update(type);
            if (update != null) {
                reached.add(new Object[]{type, update});
            }
        }
        return reached.stream();
    }

    /** An update of {@code type} in place whose undo asks for something, or null where there is none. */
    private Update update(String type) {
        for (String property : properties(type)) {
            for (Update update : List.of(new Update("{}", "{\"%s\": \"one\"}".formatted(property)),
                    new Update("{\"%s\": \"one\"}".formatted(property), "{\"%s\": \"two\"}".formatted(property)),
                    new Update("{}", "{\"%s\": [{\"Key\": \"one\", \"Value\": \"two\"}]}".formatted(property)))) {
                policy = allow("*");
                afterTheWrite = allow();
                done.clear();
                dispatcher.provision("One", type, mapper.readTree(update.after()), engine(), REGION, ACCOUNT, "stack",
                        "one", Map.of("Arn", "one"), event -> { }, mapper.readTree(update.before()));
                if (List.of("write").equals(done)) {
                    return update;
                }
                others.add(done.isEmpty() ? UNWRITTEN : done.contains("undo") ? UNASKED : REPLACED);
            }
        }
        return null;
    }

    private static List<String> properties(String type) {
        try (Stream<String> lines = Files.lines(SURFACE)) {
            return lines.map(line -> line.split("\t", -1)).filter(row -> row[0].equals(type))
                    .flatMap(row -> Arrays.stream(row[2].split(","))).filter(name -> !name.isBlank()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Set<String> types() {
        try (InputStream table = CfnFailedUpdateUndoTest.class.getResourceAsStream(
                "/aws/cfn-handler-requests.json")) {
            return new LinkedHashSet<>(JacksonConfig.jsonMapper().readTree(new String(table.readAllBytes(),
                    StandardCharsets.UTF_8)).path("types").propertyNames());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String allow(String... actions) {
        return """
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(actions.length == 0
                ? "\"none:None\"" : Arrays.stream(actions).map(action -> "\"" + action + "\"")
                .collect(Collectors.joining(",")));
    }

    private void run(String stack, String kind, String type, String properties) throws Exception {
        run(stack, kind, type, properties, "{}");
    }

    private void run(String stack, String kind, String type, String properties, String outputs) throws Exception {
        ObjectNode template = mapper.createObjectNode();
        template.set("Outputs", mapper.readTree(outputs));
        template.putObject("Resources").putObject("One").put("Type", type)
                .set("Properties", mapper.readTree(properties));
        String name = kind.toLowerCase() + ++changeSets;
        service.createChangeSet(stack, name, kind, template.toString(), null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSetWithToken(stack, name, REGION, keepsFailures, null).get(30, TimeUnit.SECONDS);
    }

    private Stack stack(String name) {
        return service.describeStacks(name, REGION, ACCOUNT).getFirst();
    }

    private CloudFormationTemplateEngine engine() {
        return CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper, value -> value);
    }

    /** Writes, and fails an update after that, which it undoes as {@link CfnRollback#guarded} lets it. */
    private final class Failing implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return types();
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if (!ctx.isUpdate()) {
                resource.setPhysicalId("one");
                resource.getAttributes().put("Arn", "one");
                SettledValues.record(resource, "digest");
                return;
            }
            if (ctx.restoresPrevious()) {
                done.add("undo");
                writesSystemTags = SystemTags.given("aws:cloudformation:stack-name");
                return;
            }
            if (waitsForTheUndo && resource.getAttributes().containsKey(SNAPSHOT)) {
                if (dropsTheRecord) {
                    resource.getAttributes().remove(SNAPSHOT);
                }
                policy = afterTheWrite;
                throw new AwsException("ResourceConflictException", "The last update is still to be undone", 400);
            }
            if (ctx.changes(resource.getResourceType(), properties).requiresReplacement()) {
                done.add("replacement");
                return;
            }
            if (afterTheWrite == null) {
                done.add(ctx.leaves(resource.getResourceType(), properties, "RetentionInDays") ? "write"
                        : "write RetentionInDays");
                return;
            }
            if (replaces) {
                resource.setPhysicalId("two");
                CfnRollback.guarded(resource, ctx, true, () -> delete(resource.getResourceType(), "two", REGION),
                        () -> { }, this::writeAndFail);
            }
            if (records) {
                resource.getAttributes().put(SNAPSHOT, "before");
            }
            if (leaves) {
                writeAndFail();
            }
            CfnRollback.guarded(resource, ctx, false, () -> { }, () -> undo(resource), this::writeAndFail);
        }

        /** As the provisioners do, which have nothing to undo without the snapshot. */
        private void undo(StackResource resource) {
            SettledValues.forget(resource);
            if (resource.getAttributes().remove(SNAPSHOT) == null) {
                return;
            }
            if (failingUndos-- > 0) {
                throw new AwsException("InternalFailure", "Not now", 500);
            }
            done.add("undo");
            writesSystemTags = SystemTags.given("aws:cloudformation:stack-name");
        }

        private void writeAndFail() {
            done.add("write");
            policy = afterTheWrite;
            throw failure;
        }

        @Override
        public boolean retainsFailedUpdateState(StackResource resource) {
            return !leaves && waitsForTheUndo && resource.getAttributes().containsKey(SNAPSHOT);
        }

        @Override
        public boolean leavesUndoToTheStack(StackResource resource) {
            return leaves && resource.getAttributes().containsKey(SNAPSHOT)
                    && !CfnRollbackPolicy.replays(resource.getResourceType());
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            if (!looksForItsRecord && ReplacementCleanup.rollback(resource, this::delete)) {
                return true;
            }
            if (CfnRollbackPolicy.replays(resource.getResourceType())) {
                return false;
            }
            undo(resource);
            return true;
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            if (failingUndos-- > 0) {
                throw new AwsException("InternalFailure", "Not now", 500);
            }
            done.add("delete " + physicalId);
        }
    }
}
