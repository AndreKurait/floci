package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationUpdateAuditTest.Held;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsMetricFilterService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsSubscriptionFilterService;
import io.floci.aws.services.cognito.CognitoRiskConfigurations;
import io.floci.aws.services.cognito.CognitoUiCustomizations;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.ClientProxy;
import io.quarkus.arc.InjectableBean;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTestProfile;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.AdditionalAnswers;
import org.mockito.MockMakers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update of a resource that fails half way is undone: where a service refuses one of the calls that an update makes,
 * the resource has afterwards what it had before, the changes of the calls before it included.
 *
 * <p>The cases are those of {@link CloudFormationUpdateAuditTest}, each with other tags besides where an update can
 * change them, and those of {@link CloudFormationTagUpdateTest} for the types that the audit has none of. The test
 * stands between the provisioners and the services. It first lets an update through and notes which calls change what
 * the services have stored. Then it makes the update once for each of these calls but the first, and refuses that one.
 * A call that takes away what a replacement has replaced does not fail the update. After the last of them an update
 * may still read what the resource has now, so the first call that comes then is refused, too.
 *
 * <p>{@code half-made-updates.tsv} has what stays: a type, the start of a field, and the reason. A field with its
 * value, as {@code RawMessageDelivery = false}, is for this value alone, and a file with {@code >>} is for a record
 * that the update added to it, not for a field of one that was there, with {@code >> status = INACTIVE} for one that
 * has this value. The test fails for a row that nothing needs any more, so the file only shrinks.
 *
 * <p>What stays though it should not is no such row. {@code open-half-made-updates.tsv} has it until it is repaired: a
 * type, a field, the {@link Look looks} that see it, and what is wrong. The test fails once a look does not see it.
 *
 * {@code types-without-a-case.txt} names the types that this does not reach.
 *
 * <p>Each {@link Look} has {@link #SHARES} classes, which can run at the same time: each deploys what it needs to a
 * Floci of its own, for which it has a profile of its own. A class has its share of the types in {@link #PARTS} tests,
 * so that none takes much longer than a minute. {@link CloudFormationHalfMadeUpdateSharesTest} sees to it that no case
 * is left out.
 */
abstract class CloudFormationHalfMadeUpdateFixture {

    /** How many classes the types of a look are shared among. */
    static final int SHARES = 2;

    private static final Logger LOG = Logger.getLogger(CloudFormationHalfMadeUpdateFixture.class);
    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation/update-audit");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** How many tests of a class its types are shared among. */
    private static final int PARTS = 7;
    private static final String HALF_MADE = "half-made-updates.tsv";
    private static final String OPEN = "open-half-made-updates.tsv";
    /** Files that the audit leaves out, as other resources change them, too, by the types that keep their own there. */
    private static final Map<String, String> OWN_FILES = Map.of("AWS::Config::", "|(?<![a-z-])config-",
            "AWS::CloudWatch::", "|cwalarms", "AWS::ResourceExplorer2::", "|resourceexplorer2",
            "AWS::Scheduler::", "|scheduler-groups");
    private static final ServiceCalls CALLS = new ServiceCalls();
    /** The call that makes the log group which {@link #withLater} adds. */
    private static final String LATER = "CloudWatchLogsService.createLogGroup#1";

    /** The cases of the class's look, with what the names in them stand for. */
    private static Map<String, JsonNode> cases;

    /** What an update left, or a line of half-made-updates.tsv, which has a reason in the place of the text. */
    record Left(String type, String field, String text) {

        static Left of(String line) {
            String[] parts = line.split("\t");
            assertEquals(3, parts.length, "Expected type, field and reason in half-made-updates.tsv: " + line);
            return new Left(parts[0], parts[1], parts[2]);
        }

        boolean covers(Left left) {
            if (!type.equals(left.type)) {
                return false;
            }
            int added = field.indexOf(CloudFormationUpdateAuditTest.ADDED);
            if (added >= 0) {
                return field.substring(0, added).equals(left.field)
                        && CloudFormationUpdateAuditTest.adds(left.text, field);
            }
            if (field.contains(" =")) {
                // An added record in brackets has nothing but this value.
                return left.text.strip().endsWith(field) || left.text.strip().endsWith("[" + field + "]");
            }
            return left.field.startsWith(field);
        }
    }

    /** When the test looks at what a failed update left. */
    enum Look {

        /** The stack rolls the update back, and nothing refuses that. */
        AFTER_ITS_ROLLBACK(HALF_MADE, "rollback"),

        /**
         * With rollback disabled, and nothing undone as each call after the refused one is refused, too, unless it
         * only reads, the next operation that succeeds puts the resource right: an update back, or RollbackStack. What
         * stays has its rows in {@code not-undone-updates.tsv}, or in those of a rollback that nothing refuses.
         */
        AFTER_THE_NEXT_OPERATION("not-undone-updates.tsv", "next operation"),

        /**
         * A rollback of which each call is refused, unless it only reads, leaves the resource as the update made it.
         * Once ContinueUpdateRollback succeeds, nothing of the update is left: neither of one that failed for a later
         * resource, nor of one that failed at its last call. What stays has its rows in
         * {@code continued-rollbacks.tsv}, or in those of a rollback that nothing refuses. {@code replayed-cases.json}
         * adds cases, most of them of types that only their previous properties put back, some of which the other
         * looks have no case for.
         */
        AFTER_A_CONTINUED_ROLLBACK("continued-rollbacks.tsv", "continued rollback");

        private final String rows;
        /** Its name in {@code open-half-made-updates.tsv}. */
        final String title;

        Look(String rows, String title) {
            this.rows = rows;
            this.title = title;
        }
    }

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    final Look look;
    private final int share;
    private final CloudFormationUpdateAuditTest services = new CloudFormationUpdateAuditTest();

    /** @param share which of the {@link #SHARES} of the types the class has, from 0 on */
    CloudFormationHalfMadeUpdateFixture(Look look, int share) {
        this.look = look;
        this.share = share;
    }

    /** Each class has its own, which starts a Floci for it alone: the stacks have the same names in all of them. */
    abstract static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(
                    new CloudFormationUpdateAuditTest.Profile().getConfigOverrides());
            overrides.put("floci.storage.services.resourceexplorer2.mode", "persistent");
            overrides.put("floci.storage.persistent-path", "target/half-made-updates-" + UUID.randomUUID());
            return overrides;
        }
    }

    static IntStream parts() {
        return IntStream.range(0, PARTS);
    }

    @AfterAll
    static void forgetTheCases() {
        cases = null;
        CALLS.stands = null;
        CloudFormationUpdateAuditTest.forgetTheFiles();
    }

    @ParameterizedTest(name = "part {0} of " + PARTS)
    @MethodSource("parts")
    void nothingOfAFailedUpdateStays(int part) throws Exception {
        failEach(part, switch (look) {
            case AFTER_ITS_ROLLBACK -> this::refuseEach;
            case AFTER_THE_NEXT_OPERATION -> this::leaveAtTheLast;
            case AFTER_A_CONTINUED_ROLLBACK -> this::continueRollbacks;
        });
    }

    /**
     * The calls of an update.
     *
     * @param changing those that change something, in their order
     * @param after    the first one after them, or null
     */
    private record Calls(List<String> changing, String after) {

        /** Those that find something changed when they are refused, the last one first. */
        List<String> lastFirst() {
            List<String> calls = new ArrayList<>(changing.subList(Math.min(1, changing.size()), changing.size()));
            if (after != null) {
                calls.add(after);
            }
            return calls.reversed();
        }
    }

    private void refuseEach(CloudFormationClient client, String name, JsonNode one, JsonNode first, JsonNode second,
                            Calls made, List<Left> found) {
        List<String> calls = made.lastFirst();
        for (int number = 0; number < calls.size(); number++) {
            String call = calls.get(number);
            String stack = ("h" + name + number).toLowerCase();
            try {
                refuse(client, name, one, first, second, stack, call, found);
            } catch (Exception | AssertionError failed) {
                report(found, one.get("type").asString(), name, call, "failed", failed.toString());
            }
        }
    }

    private void leaveAtTheLast(CloudFormationClient client, String name, JsonNode one, JsonNode first,
                                JsonNode second, Calls made, List<Left> found) throws IOException {
        // The last call leaves the most behind. One after the update is done does not fail it.
        boolean failed = false;
        List<String> calls = made.lastFirst();
        for (int number = 0; number < calls.size() && !failed; number++) {
            String stack = ("n" + name + number).toLowerCase();
            String call = calls.get(number);
            failed = leave(client, name, one, first, second, stack, call, found) && !call.equals(made.after());
        }
    }

    private void continueRollbacks(CloudFormationClient client, String name, JsonNode one, JsonNode first,
                                   JsonNode second, Calls made, List<Left> found) throws IOException {
        continueRollback(client, name, one, first, second, ("c" + name).toLowerCase(), LATER, found);
        boolean failed = false;
        List<String> calls = made.lastFirst();
        for (int number = 0; number < calls.size() && !failed; number++) {
            String stack = ("c" + name + number).toLowerCase();
            String call = calls.get(number);
            failed = continueRollback(client, name, one, first, second, stack, call, found)
                    && !call.equals(made.after());
        }
    }

    /** Fails an update of a case at the {@code calls} it makes. */
    private interface Failure {
        void of(CloudFormationClient client, String name, JsonNode one, JsonNode first, JsonNode second,
                Calls calls, List<Left> found) throws IOException;
    }

    private void failEach(int part, Failure failure) throws Exception {
        List<Left> found = new ArrayList<>();
        services.storage = storage;
        if (cases == null) {
            cases = cases(look, CloudFormationUpdateAuditTest.deployTheCommonStack());
        }
        CALLS.standBeforeTheServices(Path.of(storage));
        Set<String> own = typesOfPart(cases, part);
        for (Map.Entry<String, JsonNode> named : casesOfPart(cases, part).entrySet()) {
            String name = named.getKey();
            JsonNode one = named.getValue();
            JsonNode first = one.path("a");
            JsonNode second = one.path("b");
            try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(one)) {
                services.cloudFormation = client;
                fail(client, name + "ab", one, first, second, failure, found);
                // Without settings of its own a case only changes tags, which is the same both ways.
                if (!one.has("oneWay") && one.has("b")) {
                    fail(client, name + "ba", one, second, first, failure, found);
                }
            }
        }
        check(look, found, own, typesOf(cases), rows(look.rows), rows(HALF_MADE), open().get(look));
    }

    /**
     * Fails for what an update left and no row has, and for a row that nothing needs any more.
     *
     * @param own the types whose updates left what was {@code found}, of all {@code types} that the look has a case for
     * @param known the rows of the look, {@code always} those of each look, and {@code open} what is to be repaired
     */
    static void check(Look look, List<Left> found, Set<String> own, Set<String> types, List<Left> known,
                      List<Left> always, List<Left> open) {
        List<Left> rows = Stream.of(known, always, open).flatMap(List::stream).toList();
        assertEquals(List.of(), found.stream().filter(left -> rows.stream().noneMatch(one -> one.covers(left)))
                        .toList(),
                "An update that failed half way left something changed. < is what the resource had, > what it has now");
        Predicate<Left> needless = one -> own.contains(one.type) && found.stream().noneMatch(one::covers)
                || !types.contains(one.type);
        assertEquals(List.of(), known.stream().filter(needless).toList(),
                "These differences are gone, so their rows in " + look.rows + " go, too");
        assertEquals(List.of(), open.stream().filter(needless).toList(),
                "These are repaired, so \"" + look.title + "\" goes from their lines in " + OPEN
                        + ", and a line without any other look");
    }

    /** What is still to be repaired, by the look that sees it. */
    static Map<Look, List<Left>> open() throws IOException {
        Map<Look, List<Left>> open = new EnumMap<>(Look.class);
        Map<String, Look> named = new HashMap<>();
        for (Look look : Look.values()) {
            open.put(look, new ArrayList<>());
            named.put(look.title, look);
        }
        for (String line : Files.readAllLines(RESOURCES.resolve(OPEN))) {
            String[] parts = line.split("\t");
            assertEquals(4, parts.length, "Expected type, field, looks and what is wrong in " + OPEN + ": " + line);
            for (String title : parts[2].split(", ")) {
                assertTrue(named.containsKey(title),
                        "Expected some of " + named.keySet() + " in " + OPEN + ": " + line);
                open.get(named.get(title)).add(new Left(parts[0], parts[1], parts[3]));
            }
        }
        return open;
    }

    private static List<Left> rows(String file) throws IOException {
        return Files.readAllLines(RESOURCES.resolve(file)).stream().map(Left::of).toList();
    }

    /**
     * The cases of the audit, those of the tag updates for the types that the audit has none of, and with
     * {@link Look#AFTER_A_CONTINUED_ROLLBACK} those of replayed-cases.json.
     *
     * @param outputs what the names in the cases stand for
     */
    static Map<String, JsonNode> cases(Look look, Map<String, String> outputs) throws IOException {
        Map<String, JsonNode> cases = new TreeMap<>();
        Set<String> types = new TreeSet<>();
        MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-audit/cases.json", outputs)).properties()
                .forEach(one -> {
                    cases.put(one.getKey(), one.getValue());
                    types.add(one.getValue().get("type").asString());
                });
        MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-tags/cases.json", outputs)).properties()
                .stream().filter(one -> !types.contains(one.getValue().get("type").asString()))
                .filter(one -> one.getValue().has("b")
                        || !CloudFormationTagUpdateTest.tagsReplace(one.getValue().get("type").asString()))
                .forEach(one -> cases.put(one.getKey(), one.getValue()));
        if (look == Look.AFTER_A_CONTINUED_ROLLBACK) {
            MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-audit/replayed-cases.json", outputs))
                    .properties().forEach(one -> cases.put(one.getKey(), one.getValue()));
        }
        return cases;
    }

    /** Those of {@code cases} that a part of this class has: all of a type are in one part, as are its rows. */
    Map<String, JsonNode> casesOfPart(Map<String, JsonNode> cases, int part) {
        Set<String> own = typesOfPart(cases, part);
        Map<String, JsonNode> ofPart = new TreeMap<>(cases);
        ofPart.values().removeIf(one -> !own.contains(one.get("type").asString()));
        return ofPart;
    }

    /** The types whose number leaves that of the part when divided by the number of parts of all shares. */
    private Set<String> typesOfPart(Map<String, JsonNode> cases, int part) {
        List<String> types = List.copyOf(typesOf(cases));
        Set<String> own = new TreeSet<>();
        for (int number = part * SHARES + share; number < types.size(); number += PARTS * SHARES) {
            own.add(types.get(number));
        }
        return own;
    }

    private static Set<String> typesOf(Map<String, JsonNode> cases) {
        return cases.values().stream().map(one -> one.get("type").asString())
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** Fails an update from {@code first} to {@code second}, once it is known which calls it makes. */
    private void fail(CloudFormationClient client, String name, JsonNode one, JsonNode first, JsonNode second,
                      Failure failure, List<Left> found) {
        String type = one.get("type").asString();
        String stack = ("w" + name).toLowerCase();
        List<String> changing = List.of();
        String after = null;
        try {
            String id = create(client, stack, template(one, type, first, stack, false));
            CALLS.watch(others(type));
            try {
                CfnStackWaits.updateStack(client, stack, template(one, type, second, stack, true), "UPDATE_COMPLETE");
            } finally {
                after = CALLS.afterThem();
                changing = CALLS.changing();
                delete(client, id);
            }
        } catch (Exception | AssertionError notUpdated) {
            report(found, type, name, "", "not updated", notUpdated.toString());
            return;
        }
        if (changing.isEmpty()) {
            report(found, type, name, "", "no call seen", "");
        }
        LOG.info("CALLS\t" + String.join("\t", type, name, String.join(" ", changing), "then " + after));
        try {
            failure.of(client, name, one, first, second, new Calls(changing, after), found);
        } catch (Exception | AssertionError failed) {
            report(found, type, name, "", "failed", failed.toString());
        }
    }

    private void refuse(CloudFormationClient client, String name, JsonNode one, JsonNode first, JsonNode second,
                        String stack, String call, List<Left> found) throws IOException {
        String type = one.get("type").asString();
        String id = create(client, stack, template(one, type, first, stack, false));
        try {
            Map<String, String> before = services.stored(others(type));
            CALLS.refuse(call, false);
            boolean refused;
            String status;
            try {
                String update = template(one, type, second, stack, true);
                client.updateStack(request -> request.stackName(stack).templateBody(update));
                status = CfnStackWaits.awaitTerminal(client, id).stackStatusAsString();
            } finally {
                refused = CALLS.refused();
            }
            if (!refused) {
                report(found, type, name, call, "not called", status);
                return;
            }
            if ("UPDATE_COMPLETE".equals(status)) {
                return;
            }
            if (!"UPDATE_ROLLBACK_COMPLETE".equals(status)) {
                report(found, type, name, call, "status", status);
            }
            compare(type, name, stack, call, before, found);
        } finally {
            delete(client, id);
        }
    }

    /** @return whether the update failed, and the next operation was looked at */
    private boolean leave(CloudFormationClient client, String name, JsonNode one, JsonNode first, JsonNode second,
                          String stack, String call, List<Left> found) throws IOException {
        String type = one.get("type").asString();
        String original = template(one, type, first, stack, false);
        String id = create(client, stack, original);
        try {
            Map<String, String> before = services.stored(others(type));
            CALLS.refuse(call, true);
            String status;
            try {
                String update = template(one, type, second, stack, true);
                client.updateStack(request -> request.stackName(stack).templateBody(update).disableRollback(true));
                status = CfnStackWaits.awaitTerminal(client, id).stackStatusAsString();
            } finally {
                CALLS.refused();
            }
            if ("UPDATE_COMPLETE".equals(status)) {
                return false;
            }
            assertEquals("UPDATE_FAILED", status);
            boolean updates = name.endsWith("ab");
            if (updates) {
                client.updateStack(request -> request.stackName(stack).templateBody(original).disableRollback(true));
            } else {
                client.rollbackStack(request -> request.stackName(stack));
            }
            Stack ended = CfnStackWaits.awaitTerminal(client, id);
            if (!(updates ? "UPDATE_COMPLETE" : "UPDATE_ROLLBACK_COMPLETE").equals(ended.stackStatusAsString())) {
                report(found, type, name, call, "status",
                        ended.stackStatusAsString() + ": " + ended.stackStatusReason());
            }
            compare(type, name, stack, call, before, found);
            return true;
        } finally {
            delete(client, id);
        }
    }

    /** @return whether the update failed, and its rollback was looked at */
    private boolean continueRollback(CloudFormationClient client, String name, JsonNode one, JsonNode first,
                                     JsonNode second, String stack, String call, List<Left> found) throws IOException {
        String type = one.get("type").asString();
        String original = template(one, type, first, stack, false);
        String id = create(client, stack, original);
        try {
            Map<String, String> before = services.stored(others(type));
            CALLS.refuse(call, true);
            String status;
            try {
                String update = template(one, type, second, stack, true);
                client.updateStack(request -> request.stackName(stack)
                        .templateBody(LATER.equals(call) ? withLater(update) : update));
                status = CfnStackWaits.awaitTerminal(client, id).stackStatusAsString();
            } finally {
                CALLS.refused();
            }
            if ("UPDATE_COMPLETE".equals(status)) {
                return false;
            }
            if ("UPDATE_ROLLBACK_FAILED".equals(status)) {
                client.continueUpdateRollback(request -> request.stackName(stack));
                Stack ended = CfnStackWaits.awaitTerminal(client, id);
                status = ended.stackStatusAsString();
                if (!"UPDATE_ROLLBACK_COMPLETE".equals(status)) {
                    report(found, type, name, call, "status", status + ": " + ended.stackStatusReason());
                }
            } else if (client.describeStackEventsPaginator(request -> request.stackName(id)).stackEvents().stream()
                    .anyMatch(event -> "DELETE_FAILED".equals(event.resourceStatusAsString()))) {
                // A new resource that the first rollback could not delete goes with the next update. What a continued
                // one leaves is a fault, as it was asked to delete it.
                CfnStackWaits.updateStack(client, stack, withOutput(original), "UPDATE_COMPLETE");
            }
            LOG.info("CONTINUED\t" + type + "\t" + name + "\t" + call + "\t" + status);
            compare(type, name, stack, call, before, found);
            return true;
        } finally {
            delete(client, id);
        }
    }

    /** The template with something new that changes none of its resources. */
    private static String withOutput(String template) {
        ObjectNode next = (ObjectNode) MAPPER.readTree(template);
        next.withObject("/Outputs/Next").put("Value", "next");
        return next.toString();
    }

    /** The template with a log group that comes after its resource {@code R}. */
    private static String withLater(String template) {
        ObjectNode later = (ObjectNode) MAPPER.readTree(template);
        ((ObjectNode) later.get("Resources")).putObject("Later")
                .put("Type", "AWS::Logs::LogGroup").put("DependsOn", "R");
        return later.toString();
    }

    /** Reports what the services have of the stack's resources that is not what they had {@code before}. */
    private void compare(String type, String name, String stack, String call, Map<String, String> before,
                         List<Left> found) throws IOException {
        Map<String, String> after = services.stored(others(type));
        Map<String, List<Held>> had = services.held(after, before, stack);
        for (String difference : new TreeSet<>(CloudFormationUpdateAuditTest.differences(had,
                services.held(before, after, stack)))) {
            String[] parts = difference.split("\t", 2);
            report(found, type, name, call, parts[0], parts[1]);
        }
    }

    private static void report(List<Left> found, String type, String name, String call, String field, String text) {
        String said = String.join(" ", name, call, text.replaceAll("\\s+", " "));
        LOG.info("HALF\t" + String.join("\t", type, name, call, field, text.replaceAll("\\s+", " ")));
        found.add(new Left(type, field, said));
    }

    /** The files that say nothing about a resource of {@code type}. */
    private static Pattern others(String type) {
        String others = CloudFormationUpdateAuditTest.OTHER_FILES.pattern();
        for (Map.Entry<String, String> own : OWN_FILES.entrySet()) {
            if (type.startsWith(own.getKey())) {
                others = others.replace(own.getValue(), "");
            }
        }
        return Pattern.compile(others);
    }

    private static String create(CloudFormationClient client, String stack, String template) {
        return CfnStackWaits.createStack(client, stack, template, "CREATE_COMPLETE").stackId();
    }

    /** An account has only so many of some resources. One that is protected from its deletion may stay. */
    private static void delete(CloudFormationClient client, String id) {
        client.deleteStack(request -> request.stackName(id));
        CfnStackWaits.awaitTerminal(client, id);
    }

    private static String template(JsonNode one, String type, JsonNode properties, String stack, boolean updated)
            throws IOException {
        ObjectNode template = (ObjectNode) MAPPER.readTree(
                CloudFormationUpdateAuditTest.template(one, properties, stack));
        String pointer = CfnHandlerRequests.tagPointer(type);
        if (pointer != null && !CloudFormationTagUpdateTest.notMade().contains(type)
                && !CloudFormationTagUpdateTest.tagsReplace(type)) {
            CloudFormationTagUpdateTest.tag(pointer, one,
                    (ObjectNode) template.get("Resources").get("R").get("Properties"),
                    updated ? CloudFormationTagUpdateTest.tags("Kept", "kept", "Changed", "new", "Added", "added")
                            : CloudFormationTagUpdateTest.tags("Kept", "kept", "Changed", "old", "Dropped", "dropped"));
        }
        return template.toString();
    }

    /** The calls that the provisioners make to the services, each named by its method and how often it came before. */
    private static final class ServiceCalls {

        private static final String SERVICES = "io.floci.aws.services.";
        private static final String CLOUD_FORMATION = CfnHandlerRequests.class.getPackageName();
        private static final String PROVISIONERS = CfnResourceDispatcher.class.getPackageName();
        /** Something else is written during a call that reads, which can be one of many until a resource is ready. */
        private static final Pattern READS = Pattern.compile("[.:](?i:get|describe|list|is|find|batchGet)(?=[A-Z]|$)");
        /** What a provisioner asks of a service besides, which changes nothing either. */
        private static final Pattern ASKS = Pattern.compile(
                "[.](canonical|customer|default|effective|has|holds|read|require|resolve|validate)(?=[A-Z]|$)");

        /** Objects that a service hands out and that do its work, so a call of one is a call of the service. */
        private static final Set<Class<?>> HANDED_OUT =
                Set.of(CognitoRiskConfigurations.class, CognitoUiCustomizations.class);

        private final Map<String, Integer> made = new TreeMap<>();
        /** Whether the thread is in such a call. What a service asks of another one is part of the call. */
        private final ThreadLocal<Boolean> inCall = ThreadLocal.withInitial(() -> false);
        private Map<ClientProxy, Object> stands;
        private Path storage;
        private Pattern others;
        private List<String> changing;
        /** The first call after the last of those that change something, or null. */
        private String afterThem;
        private String refused;
        private boolean refusesAllAfter;
        private boolean refusesAll;

        /** Puts a mock that passes every call on in the place of each service that a provisioner has, for one test. */
        void standBeforeTheServices(Path folder) throws ReflectiveOperationException {
            if (stands == null) {
                storage = folder;
                Set<ClientProxy> services = Collections.newSetFromMap(new IdentityHashMap<>());
                Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                ArcContainer container = Arc.container();
                for (Bean<?> bean : container.beanManager().getBeans(Object.class, Any.Literal.INSTANCE)) {
                    if (bean.getBeanClass().getPackageName().equals(PROVISIONERS)) {
                        collect(container.instance((InjectableBean<?>) bean).get(), services, seen);
                    }
                }
                stands = new IdentityHashMap<>();
                for (ClientProxy service : services) {
                    stands.put(service, stand(service.arc_bean().getBeanClass(), service.arc_contextualInstance()));
                }
                LOG.infov("Stands before {0} services of {1} objects", stands.size(), seen.size());
            }
            stands.forEach((service, stand) -> QuarkusMock.installMockForInstance(stand, service));
        }

        /** Adds the services that {@code holder}, or an object of the same package that it has, holds. */
        private static void collect(Object holder, Set<ClientProxy> services, Set<Object> seen)
                throws ReflectiveOperationException {
            if (holder == null) {
                return;
            }
            Object object = holder instanceof ClientProxy proxy ? proxy.arc_contextualInstance() : holder;
            if (!seen.add(object)) {
                return;
            }
            for (Class<?> type = object.getClass(); type != Object.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()
                            || !type.getName().startsWith(PROVISIONERS)) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(object);
                    for (Object one : value instanceof Map<?, ?> map ? map.values()
                            : value instanceof Collection<?> list ? list : Arrays.asList(value)) {
                        String kind = one == null ? "" : one.getClass().getName();
                        if (kind.startsWith(PROVISIONERS)) {
                            collect(one, services, seen);
                        } else if (one instanceof ClientProxy proxy && kind.startsWith(SERVICES)
                                && !kind.startsWith(CLOUD_FORMATION)) {
                            services.add(proxy);
                        }
                    }
                }
            }
        }

        private Object stand(Class<?> kind, Object service) {
            Answer<Object> passesOn = AdditionalAnswers.delegatesTo(service);
            // Only the inline maker can stand before what a service hands out, whose class is final.
            return Mockito.mock(kind, Mockito.withSettings().stubOnly()
                    .mockMaker(HANDED_OUT.contains(kind) ? MockMakers.INLINE : null)
                    .defaultAnswer(call -> call(kind.getSimpleName(), call, passesOn)));
        }

        private Object call(String service, InvocationOnMock call, Answer<Object> passesOn) throws Throwable {
            if (inCall.get() || !ofAProvisioner()) {
                return passesOn.answer(call);
            }
            // A service of a JSON protocol has one method that is given the name of the action.
            String method = service + "." + call.getMethod().getName() + ("handle".equals(call.getMethod().getName())
                    && call.getArgument(0) instanceof String action ? ":" + action : "");
            String name;
            boolean watched;
            boolean refuses;
            synchronized (this) {
                watched = changing != null;
                name = method + "#" + made.merge(method, 1, Integer::sum);
                refuses = name.equals(refused)
                        || refusesAll && !READS.matcher(method).find() && !ASKS.matcher(method).find();
                if (refuses) {
                    refused = null;
                    refusesAll = refusesAllAfter;
                }
            }
            if (refuses) {
                tellNotApplied(call);
                throw new AwsException("LimitExceededException", "Refused by the test", 400);
            }
            Map<Path, String> before = watched ? written() : null;
            inCall.set(true);
            try {
                Object answer = passesOn.answer(call);
                return answer != null && HANDED_OUT.contains(answer.getClass())
                        ? stand(answer.getClass(), answer) : answer;
            } finally {
                inCall.set(false);
                boolean changes = watched && !READS.matcher(method).find() && !written().equals(before);
                synchronized (this) {
                    if (changing != null && changes) {
                        changing.add(name);
                        afterThem = null;
                    } else if (changing != null && !changing.isEmpty() && afterThem == null) {
                        afterThem = name;
                    }
                }
            }
        }

        /** The services of the filters tell their caller whether a call was applied before they refuse it. */
        @SuppressWarnings("unchecked")
        private static void tellNotApplied(InvocationOnMock call) {
            Class<?> service = call.getMethod().getDeclaringClass();
            for (Object argument : call.getArguments()) {
                if (!(argument instanceof Consumer<?> outcome)) {
                    continue;
                }
                if (service == CloudWatchLogsMetricFilterService.class) {
                    ((Consumer<CloudWatchLogsMetricFilterService.MutationResult>) outcome).accept(
                            new CloudWatchLogsMetricFilterService.MutationResult(
                                    CloudWatchLogsMetricFilterService.MutationOutcome.NOT_APPLIED, null));
                } else if (service == CloudWatchLogsSubscriptionFilterService.class) {
                    ((Consumer<CloudWatchLogsSubscriptionFilterService.MutationResult>) outcome).accept(
                            new CloudWatchLogsSubscriptionFilterService.MutationResult(
                                    CloudWatchLogsSubscriptionFilterService.MutationOutcome.NOT_APPLIED, null));
                }
            }
        }

        private static boolean ofAProvisioner() {
            return StackWalker.getInstance().walk(frames ->
                    frames.anyMatch(frame -> frame.getClassName().startsWith(PROVISIONERS)));
        }

        /** Notes from now on the calls that change a file whose name {@code others} does not find. */
        synchronized void watch(Pattern others) {
            made.clear();
            this.others = others;
            changing = new ArrayList<>();
            afterThem = null;
        }

        synchronized List<String> changing() {
            List<String> calls = changing;
            changing = null;
            return calls;
        }

        synchronized String afterThem() {
            return afterThem;
        }

        /** Refuses {@code call}, and with {@code allAfter} each later one that can change something. */
        synchronized void refuse(String call, boolean allAfter) {
            made.clear();
            refused = call;
            refusesAllAfter = allAfter;
        }

        /** Whether the call was made and refused. */
        synchronized boolean refused() {
            boolean done = refused == null;
            refused = null;
            refusesAll = false;
            return done;
        }

        /** When each file that counts was written last. */
        private Map<Path, String> written() throws IOException {
            Map<Path, String> written = new HashMap<>();
            for (Path path : CloudFormationUpdateAuditTest.storedFiles(storage)) {
                String store = CloudFormationUpdateAuditTest.storeName(storage.relativize(path));
                if (!store.isEmpty() && !others.matcher(store).find()) {
                    try {
                        BasicFileAttributes file = Files.readAttributes(path, BasicFileAttributes.class);
                        written.put(path, file.lastModifiedTime() + " " + file.fileKey());
                    } catch (NoSuchFileException gone) {
                        // It is being replaced, and has its final name again on the next look.
                    }
                }
            }
            return written;
        }
    }
}
