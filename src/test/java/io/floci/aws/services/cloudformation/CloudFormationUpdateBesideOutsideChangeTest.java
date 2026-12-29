package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update asks a service only for what its template changes. What the service was told outside the stack about
 * another property stays, and nobody needs the right to change that one.
 *
 * <p>A case of {@code update-audit/cases.json} makes its resource and updates several properties of it. The stack is
 * then told that its template still is the one before, as if somebody had changed those properties with the service's
 * own API. An update of one of them has to leave all the others that other requests change. A type has as many steps as
 * it takes for each of its properties to be one of the others once.
 *
 * <p>{@code update-audit/not-changed-alone.tsv} has the properties that need another one to change with them, and
 * {@code update-audit/written-beside-a-change.tsv} what an update does change besides, each with the reason. For the
 * rollback of an update that is {@code update-audit/written-by-an-undo.tsv}, and
 * {@code update-audit/made-by-an-undo.tsv} has what a rollback makes again. What is not found any more has to leave
 * these files.
 */
@QuarkusTest
@TestProfile(CloudFormationUpdateBesideOutsideChangeTest.Profile.class)
class CloudFormationUpdateBesideOutsideChangeTest {

    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation/update-audit");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int PARTS = 6;
    private static final String TAGS = "the tags";
    /** An update of it is not refused for a tag that only AWS gives. */
    private static final String TAKES_ANY_TAG = "AWS::Glue::CustomEntityType";
    private static final String NOT_DEPLOYED = "not deployed: ";
    private static final Pattern TIME = Pattern.compile("\\d{4}-\\d\\d-\\d\\dT[\\d:.]+(Z|[+-]\\d\\d:?\\d\\d)?");

    private static final Map<String, String> BLUE = Map.of("team", "blue", "gone", "after");

    /** The cases with the outputs of the common stack filled in, and their steps. */
    private static JsonNode cases;
    private static List<Step> steps;

    @Inject
    CloudFormationService stacks;

    @Inject
    WaitConditionSignals signals;

    @Inject
    CfnResourceDispatcher dispatcher;

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    private final CloudFormationUpdateAuditTest services = new CloudFormationUpdateAuditTest();

    /** A Floci of its own, as the common stack has the same name in each class that deploys it. */
    public static class Profile extends CloudFormationUpdateAuditTest.Profile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.cloudformation.wait-condition-handle-transport", "http");
            return overrides;
        }
    }

    /**
     * An update of {@code property} alone after one of all that {@code changed} has.
     *
     * @param others the properties that no request for {@code property} changes
     */
    private record Step(JsonNode one, ObjectNode first, Map<String, JsonNode> changed, String property,
                        List<String> others) {

        String type() {
            return one.get("type").asString();
        }
    }

    /** A line of a file of what is written besides: a type, how what was found begins, and the reason. */
    private record Known(String type, String found, String reason) {

        static Known of(String line) {
            String[] parts = line.split("\t");
            assertEquals(3, parts.length, "Expected type, what was found and reason: " + line);
            return new Known(parts[0], parts[1], parts[2]);
        }

        boolean covers(Known gap) {
            return type.equals(gap.type) && gap.found.startsWith(found);
        }
    }

    @AfterAll
    static void forgetTheSteps() {
        cases = null;
        steps = null;
        CloudFormationUpdateAuditTest.forgetTheFiles();
    }

    static IntStream parts() {
        return IntStream.range(0, PARTS);
    }

    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUpdateLeavesWhatItsTemplateDoesNotChange(int part) throws IOException {
        services.storage = storage;
        deployTheCommonStackOnce();
        List<String> types = steps.stream().map(Step::type).distinct().toList();
        List<Known> found = new ArrayList<>();
        for (int number = 0; number < steps.size(); number++) {
            Step step = steps.get(number);
            if (types.indexOf(step.type()) % PARTS == part) {
                for (String difference : differencesAfter(step, "beside" + number)) {
                    found.add(new Known(step.type(), difference, "Update of " + step.property));
                }
            }
        }
        compare(found, "written-beside-a-change.tsv", types, part,
                "An update wrote a property that its template does not change");
    }

    /**
     * The rollback of an update puts back what the update changed and no more, as nobody was asked for more. An undo
     * works from what the update recorded. Here it gets the record of an earlier update of the same property, made
     * before the other properties were changed, as if they had been changed between the update and its rollback.
     *
     * <p>What the rollback of that earlier update left is not looked at, such as the number of a version that counts
     * on: {@code CloudFormationUpdateAuditTest} has a row for each of them.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUndoLeavesWhatItsUpdateDidNotChange(int part) throws IOException {
        services.storage = storage;
        deployTheCommonStackOnce();
        List<Step> undone = new ArrayList<>(steps(cases, Set.of(TAGS)::equals, true));
        undone.addAll(steps(cases, requests -> !requests.equals(Set.of(TAGS)), true));
        List<String> types = undone.stream().map(Step::type).distinct().toList();
        List<Known> found = new ArrayList<>();
        for (int number = 0; number < undone.size(); number++) {
            Step step = undone.get(number);
            if (types.indexOf(step.type()) % PARTS == part) {
                for (String difference : differencesAfterAnUndo(step, "undo" + number)) {
                    found.add(new Known(step.type(), difference, "Undo of " + step.property));
                }
            }
        }
        compare(found, "written-by-an-undo.tsv", types, part,
                "The rollback of an update wrote a property that the update did not change");
    }

    /**
     * The rollback of an update makes nothing again that was deleted since, as nobody was asked for the right to make
     * it. On AWS it fails then, see "Continue rolling back an update" in the CloudFormation user guide:
     * https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-cfn-updating-stacks-continueupdaterollback.html
     *
     * <p>An update that needs all the actions that a create needs is left out, and a type whose previous properties are
     * provisioned again, as that asks for the right to make what is gone.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUndoMakesNothingThatWasDeletedSince(int part) throws IOException {
        services.storage = storage;
        deployTheCommonStackOnce();
        List<Step> undone = undoneByThemselves();
        List<String> types = undone.stream().map(Step::type).distinct().toList();
        List<Known> found = new ArrayList<>();
        for (int number = 0; number < undone.size(); number++) {
            Step step = undone.get(number);
            if (types.indexOf(step.type()) % PARTS == part) {
                Collection<String> made = madeByAnUndo(step, List.of(step.property), "gone" + number);
                if (made.stream().anyMatch(difference -> difference.startsWith(NOT_DEPLOYED))) {
                    // The property does not change alone.
                    made = madeByAnUndo(step, List.copyOf(step.changed.keySet()), "goneall" + number);
                }
                made.forEach(difference -> found.add(new Known(step.type(), difference, "Undo of " + step.property)));
            }
        }
        compare(found, "made-by-an-undo.tsv", types, part, "The rollback of an update made what was deleted since");
    }

    /** A step for each set of requests that changes a type with an undo of its own, but not for one that creates it. */
    private static List<Step> undoneByThemselves() throws IOException {
        Map<String, String> policies = CloudFormationTagUpdateTest.rollbackPolicies();
        Map<String, Set<Set<String>>> seen = new HashMap<>();
        List<Step> undone = new ArrayList<>();
        for (JsonNode one : cases) {
            String type = one.get("type").asString();
            Set<String> creates = actions(type, CfnHandlerRequests.Work.CREATE);
            Set<String> updates = actions(type, CfnHandlerRequests.Work.UPDATE);
            ObjectNode first = first(one);
            Map<String, JsonNode> changed = changed(one, first, Map.of());
            for (String property : changed.keySet()) {
                Set<String> requests = requests(type, property);
                Set<String> needed = requests.isEmpty() ? updates : requests;
                if ("own".equals(policies.get(type)) && (creates.isEmpty() || !needed.containsAll(creates))
                        && seen.computeIfAbsent(type, ignored -> new HashSet<>()).add(requests)) {
                    undone.add(new Step(one, first, changed, property, List.of()));
                }
            }
        }
        return undone;
    }

    private static Set<String> actions(String type, CfnHandlerRequests.Work work) {
        Set<String> actions = new TreeSet<>();
        CfnHandlerRequests.needs(type, work).forEach(need -> actions.add(need.action()));
        return actions;
    }

    /**
     * What the rollback of an update makes once its resource was deleted: records, and entries of a list that another
     * resource has. One that cannot be deleted has none, and one that leaves a record of itself has that changed back.
     * A rollback that fails, as most do then, says why.
     */
    private Collection<String> madeByAnUndo(Step step, List<String> changes, String stack) throws IOException {
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(step.one)) {
            services.cloudFormation = client;
            String id = null;
            try {
                id = CfnStackWaits.createStack(client, stack, template(step, stack, List.of()), "CREATE_COMPLETE")
                        .stackId();
                Map<String, StackResource> resources = updateAndWait(client, step, stack,
                        waiting(template(step, stack, changes)));
                StackResource deleted = MAPPER.treeToValue(MAPPER.valueToTree(resources.get("R")), StackResource.class);
                try {
                    dispatcher.delete(deleted, step.one.path("region").asString("us-east-1"));
                } catch (RuntimeException kept) {
                    return List.of();
                }
                Pattern others = otherFiles(step.type());
                Map<String, String> without = services.stored(others);
                fail(resources.get("Handle"));
                CfnStackWaits.awaitTerminal(client, id);
                StackResource gone = deployed(step, stack).getResources().get("R");
                if ("UPDATE_FAILED".equals(gone.getStatus()) && gone.getStatusReason() == null) {
                    return List.of("fails without a reason");
                }
                return differences(without, services.stored(others), stack).stream()
                        .filter(difference -> difference.contains(CloudFormationUpdateAuditTest.ADDED)
                                || difference.contains("[] >")).toList();
            } catch (RuntimeException | AssertionError failure) {
                return List.of(NOT_DEPLOYED + reason(client, stack, failure));
            } finally {
                delete(client, id);
            }
        }
    }

    /** What is {@code found} is what {@code file} has of the types that {@code part} looks at. */
    private static void compare(List<Known> found, String file, List<String> types, int part, String message)
            throws IOException {
        List<Known> known = rows(file).stream().map(Known::of).filter(row -> types.indexOf(row.type) % PARTS == part)
                .toList();
        assertEquals(List.of(), found.stream().filter(gap -> known.stream().noneMatch(row -> row.covers(gap)))
                .map(gap -> String.join("\t", gap.type, gap.found, gap.reason)).toList(), message);
        assertEquals(List.of(), known.stream().filter(row -> found.stream().noneMatch(row::covers)).toList(),
                "This is not so any more, so its rows go from " + file);
    }

    private Collection<String> differencesAfterAnUndo(Step step, String stack) throws IOException {
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(step.one)) {
            services.cloudFormation = client;
            String id = null;
            try {
                String base = template(step, stack, List.of());
                String waiting = waiting(template(step, stack, List.of(step.property)));
                id = CfnStackWaits.createStack(client, stack, base, "CREATE_COMPLETE").stackId();
                String resource = resource(client, stack);
                Pattern others = otherFiles(step.type());
                Map<String, String> first = services.stored(others);
                Map<String, String> record = new HashMap<>();
                StackResource created = deployed(step, stack).getResources().get("R");
                Set<String> settled = Set.copyOf(created.getAttributes().keySet());
                rollBackAfter(client, step, stack, waiting, record::putAll);
                record.keySet().removeAll(settled);
                Set<String> left = differences(first, services.stored(others)).stream()
                        .map(CloudFormationUpdateBesideOutsideChangeTest::field).collect(Collectors.toSet());
                CfnStackWaits.updateStack(client, stack, template(step, stack, step.others), "UPDATE_COMPLETE");
                if (!resource.equals(resource(client, stack))) {
                    return List.of("replaced");
                }
                CloudFormationTagUpdateTest.deployedFrom(stacks, base, stack, step.one);
                Map<String, String> before = services.stored(others);
                if (differences(first, before).isEmpty()) {
                    return List.of("not seen");
                }
                rollBackAfter(client, step, stack, waiting, attributes ->
                        attributes.replaceAll((name, value) -> record.getOrDefault(name, value)));
                return differences(before, services.stored(others)).stream()
                        .filter(difference -> !left.contains(field(difference))).toList();
            } catch (RuntimeException | AssertionError failure) {
                return List.of(NOT_DEPLOYED + reason(client, stack, failure));
            } finally {
                delete(client, id);
            }
        }
    }

    /**
     * The files that say nothing about a resource of {@code type}. An alarm has a state besides, that changes. Some
     * services keep their tags in the file of the tagging API.
     */
    private static Pattern otherFiles(String type) {
        String others = CloudFormationUpdateAuditTest.OTHER_FILES.pattern().replace("tagging|", "");
        for (Map.Entry<String, String> own : Map.of("AWS::CloudWatch::", "cwalarms|", "AWS::Config::",
                "(?<![a-z-])config-|", "AWS::ResourceExplorer2::", "resourceexplorer2|").entrySet()) {
            if (type.startsWith(own.getKey())) {
                others = others.replace(own.getValue(), "");
            }
        }
        return Pattern.compile(others);
    }

    /**
     * Updates the resource and has the stack roll that back. In between, {@code meanwhile} gets the attributes that the
     * stack keeps of the resource, as they are and not a copy.
     */
    private void rollBackAfter(CloudFormationClient client, Step step, String stack, String waiting,
                               Consumer<Map<String, String>> meanwhile) throws IOException {
        Map<String, StackResource> resources = updateAndWait(client, step, stack, waiting);
        meanwhile.accept(resources.get("R").getAttributes());
        fail(resources.get("Handle"));
        CfnStackWaits.awaitStatus(client, stack, "UPDATE_ROLLBACK_COMPLETE");
    }

    /** The resources of the stack once the update of the case's own is done and another one waits. */
    private Map<String, StackResource> updateAndWait(CloudFormationClient client, Step step, String stack,
                                                     String waiting) {
        client.updateStack(request -> request.stackName(stack).templateBody(waiting));
        await().atMost(Duration.ofMinutes(1)).until(() -> isWaiting(step, stack)
                || !"UPDATE_IN_PROGRESS".equals(deployed(step, stack).getStatus()));
        assertTrue(isWaiting(step, stack), "The update of " + step.property + " failed");
        return deployed(step, stack).getResources();
    }

    private void fail(StackResource handle) throws IOException {
        signals.signal(WaitConditionSignals.tokenOf(handle.getPhysicalId()).orElseThrow(),
                MAPPER.readTree("{\"Status\": \"FAILURE\", \"UniqueId\": \"later\", \"Reason\": \"Roll back\"}"));
    }

    private boolean isWaiting(Step step, String stack) {
        StackResource later = deployed(step, stack).getResources().get("Later");
        return later != null && "CREATE_IN_PROGRESS".equals(later.getStatus());
    }

    private Stack deployed(Step step, String stack) {
        return stacks.describeStacks(stack, step.one.path("region").asString("us-east-1"),
                step.one.path("account").asString("000000000000")).getFirst();
    }

    /** {@code template} with a resource that waits for a signal once the update of the other one is done. */
    private static String waiting(String template) throws IOException {
        ObjectNode waiting = (ObjectNode) MAPPER.readTree(template);
        ((ObjectNode) waiting.get("Resources")).setAll((ObjectNode) MAPPER.readTree("""
                {"Handle": {"Type": "AWS::CloudFormation::WaitConditionHandle"},
                 "Later": {"Type": "AWS::CloudFormation::WaitCondition", "DependsOn": "R",
                           "Properties": {"Handle": {"Ref": "Handle"}, "Timeout": "120"}}}"""));
        return waiting.toString();
    }

    /**
     * The rollback of an update that changes the tags of a resource and another property puts both back. The case is
     * the first of a type that changes another property in place. An update of that property alone was rolled back
     * before, as {@code CloudFormationUpdateAuditTest} has what such a rollback leaves. A version that counts on, or
     * another trace of the second one, has a row in {@code update-audit/left-by-a-rollback.tsv}.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void aRollbackPutsBackTheTagsAndTheRest(int part) throws IOException {
        services.storage = storage;
        deployTheCommonStackOnce();
        List<String> found = new ArrayList<>();
        Set<String> types = new TreeSet<>();
        for (Map.Entry<String, JsonNode> named : cases.properties()) {
            JsonNode one = named.getValue();
            String type = one.get("type").asString();
            ObjectNode first = first(one);
            Map<String, JsonNode> changed = changed(one, first, BLUE);
            if (changed.keySet().stream().map(name -> requests(type, name)).distinct().count() > 1
                    && changed.keySet().stream().anyMatch(name -> requests(type, name).equals(Set.of(TAGS)))
                    && types.add(type) && types.size() % PARTS == part) {
                List<String> known = leftByARollback(named.getKey());
                differencesAfterARollback(new Step(one, first, changed, null, List.copyOf(changed.keySet())),
                        ("back" + named.getKey()).toLowerCase()).stream()
                        .filter(difference -> known.stream().noneMatch(row -> leaves(row, difference)))
                        .forEach(difference -> found.add(named.getKey() + " " + difference));
            }
        }
        assertEquals(List.of(), found, "A rollback left what the update changed");
    }

    /**
     * An update that is refused before it reaches the resource leaves what the one before it did. One comes after an
     * update that is done, another after one that was rolled back. Each is refused for a tag that only AWS gives, so
     * this looks at the first case with tags of each type.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void theRollbackOfARefusedUpdateLeavesWhatTheOneBeforeItDid(int part) throws IOException {
        services.storage = storage;
        deployTheCommonStackOnce();
        List<String> found = new ArrayList<>();
        Set<String> types = new TreeSet<>();
        for (Map.Entry<String, JsonNode> named : cases.properties()) {
            JsonNode one = named.getValue();
            String type = one.get("type").asString();
            ObjectNode first = first(one);
            Map<String, JsonNode> changed = changed(one, first, BLUE);
            if (changed.keySet().stream().anyMatch(name -> requests(type, name).equals(Set.of(TAGS)))
                    && !TAKES_ANY_TAG.equals(type) && types.add(type) && types.size() % PARTS == part) {
                differencesAfterARefusal(new Step(one, first, changed, null, List.copyOf(changed.keySet())),
                        ("kept" + named.getKey()).toLowerCase())
                        .forEach(difference -> found.add(named.getKey() + " " + difference));
            }
        }
        assertEquals(List.of(), found, "The rollback of a refused update changed a resource");
    }

    private Collection<String> differencesAfterARefusal(Step step, String stack) throws IOException {
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(step.one)) {
            services.cloudFormation = client;
            String id = null;
            try {
                String base = template(step, stack, List.of());
                id = CfnStackWaits.createStack(client, stack, base, "CREATE_COMPLETE").stackId();
                CfnStackWaits.updateStack(client, stack, template(step, stack, step.others), "UPDATE_COMPLETE");
                String refused = refused(step, stack);
                Collection<String> found = new TreeSet<>(differencesAfterUpdate(client, stack, refused));
                if (!step.one.path("oneWay").asBoolean(false)) {
                    rollBack(client, stack, base);
                    found.addAll(differencesAfterUpdate(client, stack, refused));
                }
                return found;
            } catch (RuntimeException | AssertionError failure) {
                return List.of(NOT_DEPLOYED + reason(client, stack, failure));
            } finally {
                delete(client, id);
            }
        }
    }

    private Collection<String> differencesAfterUpdate(CloudFormationClient client, String stack, String refused)
            throws IOException {
        Map<String, String> before = services.stored(CloudFormationUpdateAuditTest.OTHER_FILES);
        CfnStackWaits.updateStack(client, stack, refused, "UPDATE_ROLLBACK_COMPLETE");
        return differences(before, services.stored(CloudFormationUpdateAuditTest.OTHER_FILES), stack);
    }

    /** The template after the update of the case, with a tag instead that a template may not give. */
    private static String refused(Step step, String stack) {
        ObjectNode wanted = step.first.deepCopy();
        step.changed.forEach((name, value) -> {
            if (value.isNull()) {
                wanted.remove(name);
            } else {
                wanted.set(name, value);
            }
        });
        String pointer = CfnHandlerRequests.tagPointer(step.type());
        String holder = pointer.split("/")[1];
        ObjectNode shaped = (ObjectNode) step.one.deepCopy();
        ((ObjectNode) shaped.get("a")).set(holder, wanted.get(holder));
        CloudFormationTagUpdateTest.tag(pointer, shaped, wanted, Map.of("aws:team", "red"));
        return CloudFormationUpdateAuditTest.template(step.one, wanted, stack);
    }

    /** Whether {@code difference} is what {@code row} says that a rollback leaves. */
    private static boolean leaves(String row, String difference) {
        int added = row.indexOf(CloudFormationUpdateAuditTest.ADDED);
        return added < 0 ? difference.startsWith(row)
                : difference.startsWith(row.substring(0, added) + CloudFormationUpdateAuditTest.ADDED)
                        && CloudFormationUpdateAuditTest.adds(difference, row);
    }

    /** How what the rollback of the case {@code name} leaves begins, by the two files that say so. */
    private static List<String> leftByARollback(String name) throws IOException {
        List<String> left = new ArrayList<>();
        rows("known-rollback-differences.tsv").stream().map(row -> row.split("\t"))
                .filter(row -> row[0].equals(name)).forEach(row -> left.add(row[2]));
        rows("left-by-a-rollback.tsv").stream().map(row -> row.split("\t"))
                .filter(row -> row[0].equals(name)).forEach(row -> left.add(row[1]));
        return left;
    }

    private Collection<String> differencesAfterARollback(Step step, String stack) throws IOException {
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(step.one)) {
            services.cloudFormation = client;
            String id = null;
            try {
                id = CfnStackWaits.createStack(client, stack, template(step, stack, List.of()), "CREATE_COMPLETE")
                        .stackId();
                rollBack(client, stack, template(step, stack, step.others.stream()
                        .filter(name -> !requests(step.type(), name).equals(Set.of(TAGS))).toList()));
                Map<String, String> before = services.stored(CloudFormationUpdateAuditTest.OTHER_FILES);
                rollBack(client, stack, template(step, stack, step.others));
                return differences(before, services.stored(CloudFormationUpdateAuditTest.OTHER_FILES), stack);
            } catch (RuntimeException | AssertionError failure) {
                return List.of(NOT_DEPLOYED + reason(client, stack, failure));
            } finally {
                delete(client, id);
            }
        }
    }

    private static void rollBack(CloudFormationClient client, String stack, String template) throws IOException {
        CfnStackWaits.updateStack(client, stack, failing(template), "UPDATE_ROLLBACK_COMPLETE");
    }

    /** {@code template} with a resource that fails once the case's own is done. */
    private static String failing(String template) throws IOException {
        ObjectNode failing = (ObjectNode) MAPPER.readTree(template);
        ((ObjectNode) failing.get("Resources")).setAll((ObjectNode) MAPPER.readTree(
                "{" + CfnStackWaits.failingResourceAfter("R").strip().substring(1) + "}"));
        return failing.toString();
    }

    /**
     * The first failure of the stack that names its reason, or else {@code failure} itself, but for the one that was
     * wanted, of the resource {@code Later}.
     */
    private static String reason(CloudFormationClient client, String stack, Throwable failure) {
        String reason = null;
        try {
            reason = client.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .filter(event -> String.valueOf(event.resourceStatusAsString()).endsWith("_FAILED")
                            && !"Later".equals(event.logicalResourceId()))
                    .map(StackEvent::resourceStatusReason).filter(Objects::nonNull).reduce((later, first) -> first)
                    .orElse(null);
        } catch (CloudFormationException noSuchStack) {
            failure.addSuppressed(noSuchStack);
        }
        return String.valueOf(reason == null ? failure.getMessage() : reason).replaceAll("\\s+", " ");
    }

    private Collection<String> differences(Map<String, String> before, Map<String, String> after, String stack) {
        return new TreeSet<>(CloudFormationUpdateAuditTest.differences(services.held(after, before, stack),
                services.held(before, after, stack)).stream().map(text -> text.replace('\t', ' ')).toList());
    }

    /** What one stack changed, with each value as it is but for the times. */
    private static Collection<String> differences(Map<String, String> before, Map<String, String> after) {
        UnaryOperator<String> plain = value -> TIME.matcher(value).replaceAll("<time>");
        return new TreeSet<>(CloudFormationUpdateAuditTest.differences(
                CloudFormationUpdateAuditTest.held(after, before, plain),
                CloudFormationUpdateAuditTest.held(before, after, plain)).stream()
                .map(text -> text.replace('\t', ' ')).toList());
    }

    /** The field that {@code difference} is in, of whichever version, or the file that has one more record. */
    private static String field(String difference) {
        return difference.replaceFirst("(?s)(?<=\\S)( >>)? .*", "$1").replaceAll("\\.\\d+(?=\\W|$)", ".#");
    }

    /** An account has only so many of some resources. One that is protected from its deletion may stay. */
    private static void delete(CloudFormationClient client, String id) {
        if (id != null) {
            client.deleteStack(request -> request.stackName(id));
            CfnStackWaits.awaitTerminal(client, id);
        }
    }

    private void deployTheCommonStackOnce() throws IOException {
        if (cases == null) {
            cases = MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-audit/cases.json",
                    CloudFormationUpdateAuditTest.deployTheCommonStack()));
            steps = steps(cases, requests -> true, false);
        }
    }

    private Collection<String> differencesAfter(Step step, String stack) throws IOException {
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(step.one)) {
            services.cloudFormation = client;
            String id = null;
            try {
                String base = template(step, stack, List.of());
                id = CfnStackWaits.createStack(client, stack, base, "CREATE_COMPLETE").stackId();
                String resource = resource(client, stack);
                List<String> all = new ArrayList<>(step.others);
                all.add(step.property);
                CfnStackWaits.updateStack(client, stack, template(step, stack, all), "UPDATE_COMPLETE");
                if (!resource.equals(resource(client, stack))) {
                    return List.of("replaced");
                }
                CloudFormationTagUpdateTest.deployedFrom(stacks, base, stack, step.one);
                Map<String, String> before = services.stored(CloudFormationUpdateAuditTest.OTHER_FILES);
                CfnStackWaits.updateStack(client, stack, template(step, stack, List.of(step.property)),
                        "UPDATE_COMPLETE");
                return differences(before, services.stored(CloudFormationUpdateAuditTest.OTHER_FILES), stack);
            } catch (RuntimeException | AssertionError failure) {
                return List.of(NOT_DEPLOYED + reason(client, stack, failure));
            } finally {
                delete(client, id);
            }
        }
    }

    private static String template(Step step, String stack, List<String> properties) {
        ObjectNode wanted = step.first.deepCopy();
        for (String name : properties) {
            if (step.changed.get(name).isNull()) {
                wanted.remove(name);
            } else {
                wanted.set(name, step.changed.get(name));
            }
        }
        return CloudFormationUpdateAuditTest.template(step.one, wanted, stack);
    }

    private static String resource(CloudFormationClient client, String stack) {
        return client.describeStackResource(request -> request.stackName(stack).logicalResourceId("R"))
                .stackResourceDetail().physicalResourceId();
    }

    /**
     * The steps of all types, each of which leaves a property that no earlier one of its type left, for the properties
     * that {@code wanted} takes by their requests. With {@code each}, there is one for each set of requests besides.
     */
    private static List<Step> steps(JsonNode cases, Predicate<Set<String>> wanted, boolean each) throws IOException {
        Set<String> together = new TreeSet<>(rows("not-changed-alone.tsv").stream()
                .map(row -> row.substring(0, row.lastIndexOf('\t'))).toList());
        Map<String, Set<String>> left = new HashMap<>();
        Map<String, Set<Set<String>>> made = new HashMap<>();
        List<Step> steps = new ArrayList<>();
        for (JsonNode one : cases) {
            String type = one.get("type").asString();
            ObjectNode first = first(one);
            Map<String, JsonNode> changed = changed(one, first, Map.of());
            for (String property : changed.keySet()) {
                Set<String> requests = requests(type, property);
                List<String> others = changed.keySet().stream().filter(other -> !other.equals(property)
                        && isOther(requests(type, other), requests)).toList();
                if (wanted.test(requests) && !together.contains(type + "\t" + property) && !others.isEmpty()) {
                    boolean leaves = left.computeIfAbsent(type, ignored -> new TreeSet<>()).addAll(others);
                    boolean makes = made.computeIfAbsent(type, ignored -> new HashSet<>()).add(requests);
                    if (leaves || each && makes) {
                        steps.add(new Step(one, first, changed, property, others));
                    }
                }
            }
        }
        return steps;
    }

    /** Whether a property has {@code requests} that one of {@code changing} does not make. None are none known. */
    private static boolean isOther(Set<String> requests, Set<String> changing) {
        return requests.isEmpty() ? !changing.isEmpty() : !changing.containsAll(requests);
    }

    /** The properties of the first template. A load balancer that gets its first health check is replaced. */
    private static ObjectNode first(JsonNode one) {
        ObjectNode first = (ObjectNode) one.get("a").deepCopy();
        if (one.get("type").asString().equals("AWS::ElasticLoadBalancing::LoadBalancer")) {
            first.set("HealthCheck", one.get("b").get("HealthCheck"));
        }
        return first;
    }

    /** What the case changes in place, and the tags, which {@code first} has from here. Null is a property that goes. */
    private static Map<String, JsonNode> changed(JsonNode one, ObjectNode first, Map<String, String> tags)
            throws IOException {
        String type = one.get("type").asString();
        ObjectNode last = (ObjectNode) one.get("b").deepCopy();
        String pointer = CfnHandlerRequests.tagPointer(type);
        String holder = pointer == null ? null : pointer.split("/")[1];
        if (holder != null && !one.path("fixed").has(holder)
                && rows("../update-tags/not-made.tsv").stream().noneMatch(row -> row.startsWith(type + "\t"))) {
            JsonNode given = first.has(holder) ? first.get(holder) : last.get(holder);
            if (given != null || pointer.lastIndexOf('/') == 0) {
                ObjectNode shaped = (ObjectNode) one.deepCopy();
                if (given != null) {
                    ((ObjectNode) shaped.get("a")).set(holder, given);
                }
                CloudFormationTagUpdateTest.tag(pointer, shaped, first, tags);
                CloudFormationTagUpdateTest.tag(pointer, shaped, last, Map.of("team", "red"));
            }
        }
        Set<String> names = new TreeSet<>(first.propertyNames());
        names.addAll(last.propertyNames());
        Map<String, JsonNode> changed = new TreeMap<>();
        for (String name : names) {
            ObjectNode next = first.deepCopy();
            if (last.has(name)) {
                next.set(name, last.get(name));
            } else {
                next.remove(name);
            }
            if (!Objects.equals(first, next) && !CfnCreateOnlyProperties.createOnlyValueChanged(type, first, next)) {
                changed.put(name, last.has(name) ? last.get(name) : MAPPER.nullNode());
            }
        }
        return changed;
    }

    /** The actions of the requests that write {@code property}. */
    private static Set<String> requests(String type, String property) {
        String tags = CfnHandlerRequests.tagPointer(type);
        if (tags != null && tags.split("/")[1].equals(property)) {
            return Set.of(TAGS);
        }
        Set<String> actions = new TreeSet<>();
        for (CfnHandlerRequests.Grant grant : CfnHandlerRequests.Grant.values()) {
            CfnHandlerRequests.writing(type, property, grant).forEach(need -> actions.add(need.action()));
            CfnHandlerRequests.needs(type, property, grant).forEach(need -> actions.add(need.action()));
        }
        return actions;
    }

    private static List<String> rows(String file) throws IOException {
        return Files.readAllLines(RESOURCES.resolve(file)).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
    }
}
