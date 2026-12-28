package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Tags;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that changes only the tags of a resource leaves it the tags of the template: it gives the ones that are
 * new or changed and takes away the ones that are gone, all of them where the template has no tags left. The rollback
 * of such an update gives them back. The tag of the stack stays throughout, and an update that changes it alone, or the
 * rollback of one, does the same to it. The tags CloudFormation gives of its own stay too, on the types that get them.
 *
 * <p>Every resource type whose schema has tags goes through it. The first case with tags that
 * {@code update-audit/cases.json} has for a type makes the resource, and {@code update-tags/cases.json} has a case for
 * the types that have none there. The test reads what the services hold from their persistent storage, and so knows
 * nothing about any type. {@code {S}} in a case is the name of the stack, and {@code {N}} one that every template of it
 * has of its own, for a type that must be named and whose tags only a new resource can have.
 *
 * <p>An update that changes something else, and gives the resource the tags of the template before, leaves what tags
 * the resource has, as a skipped rollback can have left it others. A tag given outside the stack stays throughout.
 *
 * <p>{@code update-tags/not-made.tsv} has the types this test cannot make, each with the reason, and
 * {@code update-tags/known-gaps.tsv} has what is not so: a type, the step, what was found, and the reason. A reason
 * that begins with "gap:" is still to be repaired. The file only shrinks.
 */
@QuarkusTest
@TestProfile(CloudFormationTagUpdateTest.Profile.class)
class CloudFormationTagUpdateTest {

    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int PARTS = 6;
    /** Stores of templates and of requests, which have the tags of the template too. */
    private static final Pattern OTHER_STORES = Pattern.compile("cloudformation-stacks$|cloudformation-stackset-|"
            + "cloudtrail-event|eks-updates|-operations$|-idempotency$");
    /**
     * Where a record keeps the tags its resource was made with, beside the store of the tags it has. Nobody reads them
     * once that store has the resource.
     */
    private static final Pattern MADE_WITH = Pattern.compile("(cloudfront-distributions|ec2-vpc-peering-connections|"
            + "ssoadmin-(instances|applications|application-update-overrides|permission-sets)) .* tags .*");
    /**
     * What ssoadmin keeps of a resource once it is changed, beside the record it was made with. The resource is counted
     * by that record, and one less where the change lost the tags.
     */
    private static final Pattern CHANGED = Pattern.compile("ssoadmin-(resource-tag|application-update)-overrides");
    /** What a resource remembers of the request that made it, to tell a retry from another request. */
    private static final Pattern OF_REQUEST = Pattern.compile("request(Tags|Parameters)|creation(Tags|Parameters)|"
            + "createRequest");
    private static final String SYSTEM_TAG = "aws:cloudformation:stack-name";
    private static final String OTHER_CHANGE = "other change";
    /** The steps of a resource that somebody gave a tag, begin with this. */
    private static final String OUTSIDE = "outside: ";
    private static final String ONE_DROPPED = "one dropped";

    /** The outputs of the common stack, and the cases with them filled in. */
    private static Map<String, String> commonOutputs;
    private static Map<String, JsonNode> deployableCases;

    @Inject
    CloudFormationService stacks;

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.storage.mode", "persistent", "floci.services.rds.mock", "true",
                    "floci.services.docdb.mock", "true", "floci.services.neptune.mock", "true",
                    "floci.storage.services.resourceexplorer2.mode", "persistent",
                    "floci.storage.persistent-path", "target/update-tags-" + UUID.randomUUID());
        }
    }

    /** A line of known-gaps.tsv, or what the test found, which has no reason. */
    private record Gap(String type, String step, String found, String reason) {

        static Gap of(String line) {
            String[] parts = line.split("\t");
            assertEquals(4, parts.length, "Expected type, step, what was found and reason in known-gaps.tsv: " + line);
            return new Gap(parts[0], parts[1], parts[2], parts[3]);
        }

        boolean covers(Gap gap) {
            return type.equals(gap.type) && step.equals(gap.step) && gap.found.startsWith(found);
        }
    }

    /**
     * What the storage holds of one case: which of its tag values and where, how often a stack's own tag, and whether
     * the resource of the case has those of its stack.
     */
    private record Held(Map<String, Set<String>> values, int systemTags, boolean own) { }

    static IntStream parts() {
        return IntStream.range(0, PARTS);
    }

    @AfterAll
    static void forgetTheCases() {
        deployableCases = null;
    }

    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUpdateLeavesTheTagsOfTheTemplate(int part) throws IOException {
        deployTheCommonStackOnce();
        List<String> types = List.copyOf(deployableCases.keySet());
        List<Gap> found = new ArrayList<>();
        Set<String> own = new TreeSet<>();
        for (int number = part; number < types.size(); number += PARTS) {
            own.add(types.get(number));
            update(types.get(number), number, deployableCases.get(types.get(number)), found);
        }
        compareWithKnown(found, knownGaps().stream()
                .filter(gap -> !Set.of(OTHER_CHANGE, ONE_DROPPED).contains(gap.step)
                        && !gap.step.startsWith(OUTSIDE))
                .filter(gap -> own.contains(gap.type)).toList());
    }

    private static void compareWithKnown(List<Gap> found, List<Gap> known) {
        assertEquals(List.of(), found.stream().filter(gap -> known.stream().noneMatch(one -> one.covers(gap)))
                .map(gap -> String.join("\t", gap.type, gap.step, gap.found)).toList(),
                "An update left a resource other tags than the template has, or a case could not be deployed");
        assertEquals(List.of(), known.stream().filter(gap -> found.stream().noneMatch(gap::covers)).toList(),
                "These gaps are gone, so their rows in known-gaps.tsv go, too");
    }

    /**
     * An update whose rollback was skipped leaves its tags to the resource, while the template the stack is back at has
     * other ones. The next update changes another property and leaves them: it was not asked to put the tags back, and
     * nobody was asked for the right to. A type that has no other property to change in place has no case.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUpdateOfAnotherPropertyLeavesTheTags(int part) throws IOException {
        deployTheCommonStackOnce();
        Map<String, JsonNode> cases = otherChanges();
        List<String> types = List.copyOf(cases.keySet());
        List<Gap> found = new ArrayList<>();
        Set<String> own = new TreeSet<>();
        for (int number = part; number < types.size(); number += PARTS) {
            own.add(types.get(number));
            updateAnotherProperty(types.get(number), 1000 + number, cases.get(types.get(number)), found);
        }
        compareWithKnown(found, knownGaps().stream().filter(gap -> OTHER_CHANGE.equals(gap.step))
                .filter(gap -> own.contains(gap.type)).toList());
    }

    /** The first case of each type in {@code update-audit/cases.json} that changes another property than the tags. */
    private static Map<String, JsonNode> otherChanges() throws IOException {
        Map<String, JsonNode> changes = new TreeMap<>();
        MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-audit/cases.json", commonOutputs)).forEach(one -> {
            String type = one.get("type").asString();
            if (deployableCases.containsKey(type) && !changes.containsKey(type)) {
                ObjectNode after = keptInPlace(type, one);
                ObjectNode before = (ObjectNode) one.get("a").deepCopy();
                String holder = CfnHandlerRequests.tagPointer(type).split("/")[1];
                if (!after.without(holder).equals(before.without(holder))) {
                    changes.put(type, ((ObjectNode) one.deepCopy()).set("b", after));
                }
            }
        });
        return changes;
    }

    /** The properties {@code one} has after its update, those only another resource can have as they were before. */
    private static ObjectNode keptInPlace(String type, JsonNode one) {
        ObjectNode after = MAPPER.createObjectNode();
        one.get("b").properties().stream().filter(property -> !CfnCreateOnlyProperties.isCreateOnly(type,
                property.getKey())).forEach(property -> after.set(property.getKey(), property.getValue()));
        one.get("a").properties().stream().filter(property -> CfnCreateOnlyProperties.isCreateOnly(type,
                property.getKey())).forEach(property -> after.set(property.getKey(), property.getValue()));
        return after;
    }

    private void updateAnotherProperty(String type, int number, JsonNode one, List<Gap> found) throws IOException {
        String stack = "tags" + number;
        String value = "v" + number;
        ObjectNode before = (ObjectNode) one.deepCopy();
        JsonNode tagCase = deployableCases.get(type);
        String pointer = CfnHandlerRequests.tagPointer(type);
        if (given(one, pointer) == null && given(tagCase, pointer) != null) {
            ((ObjectNode) before.get("a")).set(pointer.split("/")[1], given(tagCase, pointer));
        }
        if (tagCase.has("tags")) {
            before.set("tags", tagCase.get("tags"));
        }
        ObjectNode after = before.deepCopy();
        after.set("a", one.get("b").deepCopy());
        if (given(before, pointer) != null) {
            ((ObjectNode) after.get("a")).set(pointer.split("/")[1], given(before, pointer));
        }
        Map<String, String> left = tags("Kept", value + "kept", "Changed", value + "old");
        Map<String, String> stated = tags("Changed", value + "new");
        String created = template(type, before, stack, OTHER_CHANGE, left, false);
        String previous = template(type, before, stack, OTHER_CHANGE, stated, false);
        String changed = template(type, after, stack, OTHER_CHANGE, stated, false);
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(one)) {
            try {
                String id = client.createStack(request -> request.stackName(stack).templateBody(created)).stackId();
                CfnStackWaits.awaitStatus(client, stack, "CREATE_COMPLETE");
                String resource = resource(client, stack);
                deployedFrom(stacks, previous, stack, one);
                CfnStackWaits.updateStack(client, stack, changed, "UPDATE_COMPLETE");
                Set<String> held = held(value).values().keySet();
                if (!held.equals(Set.of("kept", "old")) && resource.equals(resource(client, stack))) {
                    found.add(new Gap(type, OTHER_CHANGE, "has: " + held, ""));
                }
                delete(client, stack, id);
            } catch (RuntimeException | AssertionError failure) {
                found.add(new Gap(type, OTHER_CHANGE, "failed: " + failure.getMessage().replaceAll("\\s+", " ")
                        + failures(client, stack), ""));
            }
        }
    }

    /** Makes {@code template} the one {@code stack} is back at, as after a rollback that skipped the resource. */
    static void deployedFrom(CloudFormationService stacks, String template, String stack, JsonNode one) {
        stacks.describeStacks(stack, one.path("region").asString("us-east-1"),
                one.path("account").asString("000000000000")).forEach(deployed -> {
                    deployed.setTemplateBody(template);
                    deployed.setOriginalTemplateBody(template);
                    if (deployed.getDeployedTemplateBody() != null) {
                        deployed.setDeployedTemplateBody(template);
                    }
                });
    }

    /**
     * A tag that somebody gave the resource with the service's own API is none of the stack's. An update that changes
     * the tags of the template, the rollback of one, and an update that takes all of them away leave it.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUpdateLeavesATagGivenOutsideTheStack(int part) throws IOException {
        deployTheCommonStackOnce();
        List<String> types = deployableCases.keySet().stream().filter(type -> !tagsReplace(type)).toList();
        List<Gap> found = new ArrayList<>();
        Set<String> own = new TreeSet<>();
        for (int number = part; number < types.size(); number += PARTS) {
            own.add(types.get(number));
            updateBesideATagFromOutside(types.get(number), 2000 + number, deployableCases.get(types.get(number)),
                    found);
        }
        compareWithKnown(found, knownGaps().stream().filter(gap -> gap.step.startsWith(OUTSIDE))
                .filter(gap -> own.contains(gap.type)).toList());
    }

    private void updateBesideATagFromOutside(String type, int number, JsonNode one, List<Gap> found)
            throws IOException {
        String stack = "tags" + number;
        String value = "v" + number;
        Map<String, String> first = tags("Changed", value + "old", "Dropped", value + "dropped");
        Map<String, String> second = tags("Changed", value + "new", "Added", value + "added");
        Map<String, String> withOutside = new LinkedHashMap<>(first);
        withOutside.put("Outside", value + "stack");
        String step = "create";
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(one)) {
            try {
                String template = template(type, one, stack, step, withOutside, false);
                String id = client.createStack(request -> request.stackName(stack).templateBody(template)).stackId();
                CfnStackWaits.awaitStatus(client, stack, "CREATE_COMPLETE");
                String resource = resource(client, stack);
                deployedFrom(stacks, template(type, one, stack, step, first, false), stack, one);
                forgetTheTag("Outside", stack, one);
                step = "change";
                CfnStackWaits.updateStack(client, stack, template(type, one, stack, step, second, false),
                        "UPDATE_COMPLETE");
                requireTheTagFromOutside(type, step, value, found);
                if (!rollbackPolicies().getOrDefault(type, "").startsWith("none")) {
                    step = "rollback";
                    CfnStackWaits.updateStack(client, stack, template(type, one, stack, step, Map.of(), true),
                            "UPDATE_ROLLBACK_COMPLETE");
                    requireTheTagFromOutside(type, step, value, found);
                }
                step = "drop";
                CfnStackWaits.updateStack(client, stack, template(type, one, stack, step, Map.of(), false),
                        "UPDATE_COMPLETE");
                requireTheTagFromOutside(type, step, value, found);
                if (!resource.equals(resource(client, stack))) {
                    found.add(new Gap(type, OUTSIDE + step, "replaced", ""));
                }
                delete(client, stack, id);
            } catch (RuntimeException | AssertionError failure) {
                found.add(new Gap(type, OUTSIDE + step, "failed: " + failure.getMessage().replaceAll("\\s+", " ")
                        + failures(client, stack), ""));
            }
        }
    }

    /**
     * An update that only takes a tag away is asked for the right to do that, and none to give one. So it gives none:
     * another tag of the template that was changed outside the stack stays as it is.
     */
    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUpdateThatOnlyTakesATagAwayGivesNoOther(int part) throws IOException {
        deployTheCommonStackOnce();
        List<String> types = deployableCases.keySet().stream().filter(type -> !tagsReplace(type)).toList();
        List<Gap> found = new ArrayList<>();
        Set<String> own = new TreeSet<>();
        for (int number = part; number < types.size(); number += PARTS) {
            own.add(types.get(number));
            takeOneTagAway(types.get(number), 3000 + number, deployableCases.get(types.get(number)), found);
        }
        compareWithKnown(found, knownGaps().stream().filter(gap -> ONE_DROPPED.equals(gap.step))
                .filter(gap -> own.contains(gap.type)).toList());
    }

    private void takeOneTagAway(String type, int number, JsonNode one, List<Gap> found) throws IOException {
        String stack = "tags" + number;
        String value = "v" + number;
        String created = template(type, one, stack, ONE_DROPPED,
                tags("Changed", value + "old", "Dropped", value + "dropped"), false);
        String stated = template(type, one, stack, ONE_DROPPED,
                tags("Changed", value + "new", "Dropped", value + "dropped"), false);
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(one)) {
            try {
                String id = client.createStack(request -> request.stackName(stack).templateBody(created)).stackId();
                CfnStackWaits.awaitStatus(client, stack, "CREATE_COMPLETE");
                String resource = resource(client, stack);
                deployedFrom(stacks, stated, stack, one);
                CfnStackWaits.updateStack(client, stack, template(type, one, stack, ONE_DROPPED,
                        tags("Changed", value + "new"), false), "UPDATE_COMPLETE");
                Set<String> held = held(value).values().entrySet().stream().filter(tag -> !tag.getValue().stream()
                        .allMatch(place -> MADE_WITH.matcher(place).matches())).map(Map.Entry::getKey)
                        .collect(Collectors.toCollection(TreeSet::new));
                if (!held.equals(Set.of("old"))) {
                    found.add(new Gap(type, ONE_DROPPED, "has: " + held, ""));
                }
                if (!resource.equals(resource(client, stack))) {
                    found.add(new Gap(type, ONE_DROPPED, "replaced", ""));
                }
                delete(client, stack, id);
            } catch (RuntimeException | AssertionError failure) {
                found.add(new Gap(type, ONE_DROPPED, "failed: " + failure.getMessage().replaceAll("\\s+", " ")
                        + failures(client, stack), ""));
            }
        }
    }

    private void requireTheTagFromOutside(String type, String step, String value, List<Gap> found) throws IOException {
        if (held(value).values().getOrDefault("stack", Set.of()).stream()
                .allMatch(place -> MADE_WITH.matcher(place).matches())) {
            found.add(new Gap(type, OUTSIDE + step, "taken", ""));
        }
    }

    /** Has {@code stack} know nothing of the tag {@code key}, which it gave its resource, as if somebody else had. */
    private void forgetTheTag(String key, String stack, JsonNode one) {
        stacks.describeStacks(stack, one.path("region").asString("us-east-1"),
                one.path("account").asString("000000000000")).forEach(deployed -> deployed.getResources().get("R")
                        .getAttributes().replaceAll((name, recorded) -> without(key, recorded)));
    }

    /** What {@code recorded} is without the tag {@code key}: a list of keys or of tags, a map, or no record of tags. */
    private static String without(String key, String recorded) {
        if (recorded == null || !recorded.contains(key)) {
            return recorded;
        }
        if (!recorded.startsWith("[") && !recorded.startsWith("{")) {
            return Stream.of(recorded.split(",")).filter(each -> !each.equals(key)).collect(Collectors.joining(","));
        }
        JsonNode tags = MAPPER.readTree(recorded);
        if (tags.isObject()) {
            ((ObjectNode) tags).remove(key);
            return tags.toString();
        }
        ArrayNode left = MAPPER.createArrayNode();
        tags.forEach(tag -> {
            if (!key.equals(tag.isObject() ? tag.path("Key").asString("") : tag.asString(""))) {
                left.add(tag);
            }
        });
        return left.toString();
    }

    @Test
    void everyTypeWithTagsHasOneCase() throws IOException {
        Set<String> tagged = new TreeSet<>();
        for (String line : Files.readAllLines(RESOURCES.resolve("supported-resource-types.tsv"))) {
            String type = line.split("\t")[0];
            if (CfnHandlerRequests.tagPointer(type) != null) {
                tagged.add(type);
            }
        }
        Map<String, JsonNode> cases = cases(Map.of());
        Set<String> notMade = notMade();
        assertEquals(Set.of(), new TreeSet<>(notMade.stream().filter(type -> !tagged.contains(type)).toList()),
                "Types of not-made.tsv without tags");
        tagged.removeAll(notMade);
        assertEquals(tagged, new TreeSet<>(cases.keySet()), "A new resource type with tags needs a case in "
                + "update-audit/cases.json, or in update-tags/cases.json when that one has none");
        assertEquals(Set.of(), new TreeSet<>(knownGaps().stream().map(Gap::type)
                .filter(type -> !cases.containsKey(type)).toList()),
                "Types of known-gaps.tsv that no part would check");
    }

    private static List<Gap> knownGaps() throws IOException {
        return Files.readAllLines(RESOURCES.resolve("update-tags/known-gaps.tsv")).stream().map(Gap::of).toList();
    }

    static Set<String> notMade() throws IOException {
        return Files.readAllLines(RESOURCES.resolve("update-tags/not-made.tsv")).stream()
                .map(line -> line.split("\t")[0]).collect(Collectors.toSet());
    }

    /**
     * The case of each type, by its name: the test's own, or the first of the audit's that has tags.
     *
     * @param outputs what the names in the cases stand for
     */
    private static Map<String, JsonNode> cases(Map<String, String> outputs) throws IOException {
        Map<String, JsonNode> cases = new TreeMap<>();
        MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-audit/cases.json", outputs)).forEach(one -> {
            String type = one.get("type").asString();
            String pointer = CfnHandlerRequests.tagPointer(type);
            if (pointer != null && (!cases.containsKey(type)
                    || given(cases.get(type), pointer) == null && given(one, pointer) != null)) {
                cases.put(type, one);
            }
        });
        MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-tags/cases.json", outputs))
                .forEach(one -> cases.put(one.get("type").asString(), one));
        cases.keySet().removeAll(notMade());
        return cases;
    }

    private void deployTheCommonStackOnce() throws IOException {
        if (deployableCases == null) {
            commonOutputs = CloudFormationUpdateAuditTest.deployTheCommonStack();
            deployableCases = cases(commonOutputs);
        }
    }

    /** Takes the resource of one case through its updates. The values of its tags tell it from every other. */
    private void update(String type, int number, JsonNode one, List<Gap> found) throws IOException {
        String stack = "tags" + number;
        String value = "v" + number;
        Map<String, String> first = tags("Kept", value + "kept", "Changed", value + "old",
                "Dropped", value + "dropped");
        Map<String, String> second = tags("Kept", value + "kept", "Changed", value + "new", "Added", value + "added");
        String stackTag = value + "stack";
        String step = "create";
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(one)) {
            try {
                String template = template(type, one, stack, step, first, false);
                int before = held(value).systemTags();
                String id = client.createStack(request -> request.stackName(stack).templateBody(template)
                        .tags(tag -> tag.key("Stack").value(stackTag))).stackId();
                CfnStackWaits.awaitStatus(client, stack, "CREATE_COMPLETE");
                Held created = held(value);
                compare(type, step, first, stackTag, created, created, 0, found);
                String resource = resource(client, stack);
                step = "change";
                CfnStackWaits.updateStack(client, stack, template(type, one, stack, step, second, false), "UPDATE_COMPLETE");
                compare(type, step, second, stackTag, held(value), created, created.systemTags() - before, found);
                if (!resource.equals(resource(client, stack)) && !tagsReplace(type)) {
                    found.add(new Gap(type, step, "replaced", ""));
                }
                boolean rollsBack = !rollbackPolicies().getOrDefault(type, "").startsWith("none");
                if (rollsBack) {
                    step = "rollback";
                    CfnStackWaits.updateStack(client, stack, template(type, one, stack, step, Map.of(), true),
                            "UPDATE_ROLLBACK_COMPLETE");
                    compare(type, step, second, stackTag, held(value), created, created.systemTags() - before, found);
                }
                step = "drop";
                CfnStackWaits.updateStack(client, stack, template(type, one, stack, step, Map.of(), false),
                        "UPDATE_COMPLETE");
                compare(type, step, Map.of(), stackTag, held(value), created, created.systemTags() - before, found);

                resource = resource(client, stack);
                step = "stack tag";
                updateTheTagOfTheStack(client, stack, template(type, one, stack, "drop", Map.of(), false),
                        value + "next", "UPDATE_COMPLETE");
                String next = CfnHandlerPermissions.tags(type).filter(Tags::update).isPresent()
                        ? value + "next" : stackTag;
                compare(type, step, Map.of(), next, held(value), created, created.systemTags() - before, found);
                if (rollsBack) {
                    step = "stack tag rollback";
                    updateTheTagOfTheStack(client, stack, template(type, one, stack, "drop", Map.of(), true),
                            value + "failed", "UPDATE_ROLLBACK_COMPLETE");
                    compare(type, step, Map.of(), next, held(value), created, created.systemTags() - before, found);
                }
                if (!resource.equals(resource(client, stack))) {
                    found.add(new Gap(type, step, "replaced", ""));
                }
                delete(client, stack, id);
            } catch (RuntimeException | AssertionError failure) {
                found.add(new Gap(type, step, "failed: " + failure.getMessage().replaceAll("\\s+", " ")
                        + failures(client, stack), ""));
            }
        }
    }

    /** An account has one of some types. A resource that is protected, or a repository without its registry, stays. */
    private static void delete(CloudFormationClient client, String stack, String id) {
        client.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitTerminal(client, id);
    }

    private static void updateTheTagOfTheStack(CloudFormationClient client, String stack, String template, String value,
                                               String expectedStatus) {
        client.updateStack(request -> request.stackName(stack).templateBody(template)
                .tags(tag -> tag.key("Stack").value(value)));
        CfnStackWaits.awaitStatus(client, stack, expectedStatus);
    }

    private static String resource(CloudFormationClient client, String stack) {
        return client.describeStackResource(request -> request.stackName(stack).logicalResourceId("R"))
                .stackResourceDetail().physicalResourceId();
    }

    /** Whether a change of the tags of {@code type} makes another resource. */
    static boolean tagsReplace(String type) {
        return CfnCreateOnlyProperties.isCreateOnly(type, CfnHandlerRequests.tagPointer(type).split("/")[1]);
    }

    /** What the rollback of a stack does with an updated resource of a type; "none" where it cannot put one back. */
    private static Map<String, String> rollbackPolicies() throws IOException {
        Map<String, String> policies = new TreeMap<>();
        for (String line : Files.readAllLines(Path.of("src/main/resources/cloudformation/rollback-policy.tsv"))) {
            String[] parts = line.split("\t");
            if (parts.length > 1) {
                policies.put(parts[0], parts[1]);
            }
        }
        return policies;
    }

    /** Why the resources of {@code stack} failed, the latest first. */
    private static String failures(CloudFormationClient client, String stack) {
        try {
            return client.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .filter(event -> event.resourceStatusAsString().endsWith("_FAILED") && !event.logicalResourceId()
                            .equals(stack) && !event.logicalResourceId().equals("Later"))
                    .map(event -> " " + event.logicalResourceId() + ": " + event.resourceStatusReason())
                    .distinct().collect(Collectors.joining());
        } catch (CloudFormationException noStack) {
            return "";
        }
    }

    static Map<String, String> tags(String... keysAndValues) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            tags.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return tags;
    }

    /**
     * Adds what {@code held} has too much and too little of {@code wanted}, of the tag with the value {@code stackTag}
     * and of what the stack gave of its own.
     */
    private static void compare(String type, String step, Map<String, String> wanted, String stackTag, Held held,
                                Held created, int systemTags, List<Gap> found) {
        Map<String, Set<String>> values = new TreeMap<>(held.values());
        List<String> given = new ArrayList<>(wanted.values());
        if (CfnStackTags.reaches(type)) {
            given.add(stackTag);
        } else {
            // The resources a case makes beside it may have the tag.
            values.remove(stackTag.replaceFirst("^v\\d+", ""));
        }
        for (String value : given) {
            String name = value.replaceFirst("^v\\d+", "");
            if (values.remove(name) == null) {
                found.add(new Gap(type, step, "missing: " + name, ""));
            }
        }
        values.forEach((name, places) -> {
            places.removeIf(place -> MADE_WITH.matcher(place).matches());
            if (!places.isEmpty()) {
                found.add(new Gap(type, step, "left: " + name + " in " + places, ""));
            }
        });
        if (held.own() != CfnStackTags.hasOwn(type)) {
            found.add(new Gap(type, step, held.own() ? "own tags of the stack" : "no own tags of the stack", ""));
        }
        if (held.systemTags() - created.systemTags() != 0) {
            found.add(new Gap(type, step, "system tags: " + systemTags + " after the create, "
                    + (systemTags + held.systemTags() - created.systemTags()) + " now", ""));
        }
    }

    /** The template of {@code one} with {@code tags}, and with a resource after it that fails where {@code fails}. */
    private static String template(String type, JsonNode one, String stack, String step, Map<String, String> tags,
                                   boolean fails) throws IOException {
        ObjectNode template = MAPPER.createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        one.path("extra").properties().forEach(extra -> resources.set(extra.getKey(), extra.getValue()));
        ObjectNode resource = resources.putObject("R").put("Type", type);
        if (one.has("dependsOn")) {
            resource.set("DependsOn", one.get("dependsOn"));
        }
        ObjectNode properties = resource.putObject("Properties");
        Stream.of("fixed", "a").flatMap(part -> one.path(part).properties().stream())
                .forEach(property -> properties.set(property.getKey(), property.getValue()));
        tag(CfnHandlerRequests.tagPointer(type), one, properties, tags);
        String text = CloudFormationUpdateAuditTest.withPrimaryKey(
                template.toString().replace("{S}", stack).replace("{N}", stack + step), stack);
        return fails ? text.substring(0, text.length() - 2) + CfnStackWaits.failingResourceAfter("R") + "}}" : text;
    }

    /** What the case has where the schema says the type's tags are. */
    private static JsonNode given(JsonNode one, String pointer) {
        String holder = pointer.split("/")[1];
        return Stream.of("fixed", "a", "b").map(part -> one.path(part).get(holder)).filter(value -> value != null)
                .findFirst().orElse(null);
    }

    /** Gives {@code properties} the {@code tags}, in the form the case has them, or none of them. */
    static void tag(String pointer, JsonNode one, ObjectNode properties, Map<String, String> tags) {
        String holder = pointer.split("/")[1];
        properties.remove(holder);
        if (tags.isEmpty()) {
            return;
        }
        JsonNode given = given(one, pointer);
        if (pointer.endsWith("/Tags") && pointer.length() > "/Tags".length()) {
            ArrayNode specifications = (ArrayNode) given.deepCopy();
            specifications.forEach(specification -> ((ObjectNode) specification).set("Tags",
                    list(specification.path("Tags").path(0), tags)));
            properties.set(holder, specifications);
        } else if ("map".equals(one.path("tags").asString("")) || given != null && given.isObject()) {
            ObjectNode map = properties.putObject(holder);
            tags.forEach(map::put);
        } else {
            properties.set(holder, list(given == null ? MAPPER.createObjectNode() : given.path(0), tags));
        }
    }

    /** A list of {@code tags} whose entries have what {@code entry} has beside its key and value. */
    private static ArrayNode list(JsonNode entry, Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> {
            ObjectNode tag = entry.isObject() ? (ObjectNode) entry.deepCopy() : MAPPER.createObjectNode();
            list.add(tag.put("Key", key).put("Value", value));
        });
        return list;
    }

    /** What the storage holds of the case whose tag values begin with {@code value}, "v" and its number. */
    private Held held(String value) throws IOException {
        Pattern values = Pattern.compile("\\b" + value + "(kept|old|dropped|new|added|stack|next|failed)\\b");
        Map<String, Set<String>> held = new TreeMap<>();
        int systemTags = 0;
        boolean own = false;
        Path folder = Path.of(storage);
        for (Path path : CloudFormationUpdateAuditTest.storedFiles(folder)) {
            String store = CloudFormationUpdateAuditTest.storeName(folder.relativize(path));
            if (store.isEmpty() || OTHER_STORES.matcher(store).find()) {
                continue;
            }
            String text;
            try {
                text = Files.readString(path);
            } catch (NoSuchFileException gone) {
                continue;
            }
            int inStore = text.split(Pattern.quote(SYSTEM_TAG), -1).length - 1;
            systemTags += CHANGED.matcher(store).matches() ? inStore - MAPPER.readTree(text).size() : inStore;
            own = own || inStore > 0 && hasOwn(MAPPER.readTree(text), "tags" + value.substring(1));
            if (values.matcher(text).find()) {
                collect(MAPPER.readTree(text), store, values, held);
            }
        }
        return new Held(held, systemTags, own);
    }

    /** Whether the tags of the resource R of {@code stack} are in {@code node}, as a map or as a list of pairs. */
    private static boolean hasOwn(JsonNode node, String stack) {
        return has(node, SYSTEM_TAG, stack) && has(node, "aws:cloudformation:logical-id", "R")
                || node.valueStream().anyMatch(value -> value.isContainer() && hasOwn(value, stack));
    }

    private static boolean has(JsonNode tags, String key, String value) {
        return tags.isObject() ? value.equals(tags.path(key).asString(""))
                : tags.valueStream().anyMatch(tag -> tag.isObject() && tag.valueStream()
                        .map(member -> member.asString("")).collect(Collectors.toSet()).containsAll(Set.of(key, value)));
    }

    /** Adds to {@code held} where the texts in {@code node} have one of {@code values}. */
    private static void collect(JsonNode node, String place, Pattern values, Map<String, Set<String>> held) {
        if (node.isString()) {
            values.matcher(node.asString()).results().forEach(match ->
                    held.computeIfAbsent(match.group(1), ignored -> new TreeSet<>()).add(place));
        }
        node.properties().stream().filter(member -> !OF_REQUEST.matcher(member.getKey()).matches())
                .forEach(member -> collect(member.getValue(), place + " " + member.getKey(), values, held));
        if (node.isArray()) {
            node.forEach(element -> collect(element, place, values, held));
        }
    }
}
