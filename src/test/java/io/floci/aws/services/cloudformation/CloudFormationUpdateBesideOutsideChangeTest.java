package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
 * {@code update-audit/written-beside-a-change.tsv} what an update does change besides, each with the reason. What is
 * not found any more has to leave that file.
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

    private static final Map<String, String> BLUE = Map.of("team", "blue", "gone", "after");

    /** The cases with the outputs of the common stack filled in, and their steps. */
    private static JsonNode cases;
    private static List<Step> steps;

    @Inject
    CloudFormationService stacks;

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    private final CloudFormationUpdateAuditTest services = new CloudFormationUpdateAuditTest();

    /** A Floci of its own, as the common stack has the same name in each class that deploys it. */
    public static class Profile extends CloudFormationUpdateAuditTest.Profile { }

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

    /** A line of {@code written-beside-a-change.tsv}: a type, how what was found begins, and the reason. */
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
        List<Known> known = known().stream().filter(row -> types.indexOf(row.type) % PARTS == part).toList();
        assertEquals(List.of(), found.stream().filter(gap -> known.stream().noneMatch(row -> row.covers(gap)))
                .map(gap -> String.join("\t", gap.type, gap.found, gap.reason)).toList(),
                "An update wrote a property that its template does not change");
        assertEquals(List.of(), known.stream().filter(row -> found.stream().noneMatch(row::covers)).toList(),
                "This is not so any more, so its rows go from written-beside-a-change.tsv");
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
                return List.of("not deployed: " + reason(client, stack, failure));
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
                return List.of("not deployed: " + reason(client, stack, failure));
            } finally {
                delete(client, id);
            }
        }
    }

    private static void rollBack(CloudFormationClient client, String stack, String template) throws IOException {
        ObjectNode failing = (ObjectNode) MAPPER.readTree(template);
        ((ObjectNode) failing.get("Resources")).setAll((ObjectNode) MAPPER.readTree(
                "{" + CfnStackWaits.failingResourceAfter("R").strip().substring(1) + "}"));
        CfnStackWaits.updateStack(client, stack, failing.toString(), "UPDATE_ROLLBACK_COMPLETE");
    }

    /** The first failure of the stack's last operation that names its reason, or else {@code failure} itself. */
    private static String reason(CloudFormationClient client, String stack, Throwable failure) {
        String reason = null;
        try {
            reason = client.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .filter(event -> String.valueOf(event.resourceStatusAsString()).endsWith("_FAILED"))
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
            steps = steps(cases);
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
                return List.of("not deployed: " + reason(client, stack, failure));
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

    /** The steps of all types, each of which leaves a property that no earlier one of its type left. */
    private static List<Step> steps(JsonNode cases) throws IOException {
        Set<String> together = new TreeSet<>(rows("not-changed-alone.tsv").stream()
                .map(row -> row.substring(0, row.lastIndexOf('\t'))).toList());
        Map<String, Set<String>> left = new HashMap<>();
        List<Step> steps = new ArrayList<>();
        for (JsonNode one : cases) {
            String type = one.get("type").asString();
            ObjectNode first = first(one);
            Map<String, JsonNode> changed = changed(one, first, Map.of());
            for (String property : changed.keySet()) {
                Set<String> requests = requests(type, property);
                List<String> others = changed.keySet().stream().filter(other -> !other.equals(property)
                        && isOther(requests(type, other), requests)).toList();
                if (!together.contains(type + "\t" + property)
                        && left.computeIfAbsent(type, ignored -> new TreeSet<>()).addAll(others)) {
                    steps.add(new Step(one, first, changed, property, others));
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

    private static List<Known> known() throws IOException {
        return rows("written-beside-a-change.tsv").stream().map(Known::of).toList();
    }

    private static List<String> rows(String file) throws IOException {
        return Files.readAllLines(RESOURCES.resolve(file)).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
    }
}
