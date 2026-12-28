package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.lambdaweb.LambdaWebCodeBuckets;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A provisioner that finds out for itself that an update has to replace the resource replaces nothing while the
 * operation refuses replacements, as one with {@code DisableRollback} does: the update fails with the reason that the
 * engine gives, the resource keeps its ID, and the services hold what they held.
 *
 * <p>Each row of {@code update-audit/replacements-decided-on-update.json} has a case of {@code cases.json}, or a type
 * with properties of its own, and what the update changes of it. The engine sees most of these changes itself and would
 * refuse them first, so the test stands between it and the provisioners: it says to these that nothing is replaced, and
 * that the operation refuses replacements. What a provisioner cannot see for itself is the engine's alone.
 *
 * <p>{@link #everyProvisionerThatDecidesHasARow} sees to it that a provisioner with the check has a row here.
 */
@QuarkusTest
@TestProfile(CloudFormationReplacementDecidedOnUpdateTest.Profile.class)
class CloudFormationReplacementDecidedOnUpdateTest {

    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation");
    private static final String ROWS = "update-audit/replacements-decided-on-update.json";
    private static final Path PROVISIONERS =
            Path.of("src/main/java/io/floci/aws/services/cloudformation/provisioners");
    /** The check with what it needs to know: whether what the update would replace still stands. */
    private static final Pattern CHECK = Pattern.compile(
            "ctx\\.(requireCreate\\(\\w+, \\w+,|requireReplacement\\()");
    private static final String REFUSED = "Replacement type updates not supported on stack with disable-rollback.";
    private static final String WEB_CODE = "own-replacements-web-code";
    private static final Pattern LAST_FIRED = Pattern.compile(",\"lastFiredAt\":(null|\"[^\"]*\")");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The place of the changes among the arguments of {@link CfnResourceDispatcher}'s longest {@code provision}. */
    private static final int CHANGES = 11;
    /** The place of {@code refusesReplacement}, the last one, there. */
    private static final int REFUSES = 17;

    private static Map<String, String> outputs;

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    @Inject
    CfnResourceDispatcher dispatcher;

    @Inject
    S3Service s3;

    private final CloudFormationUpdateAuditTest services = new CloudFormationUpdateAuditTest();

    /** A Floci of its own, as the common stack has the same name in each class that deploys it. */
    public static class Profile extends CloudFormationUpdateAuditTest.Profile { }

    @BeforeEach
    void refuseReplacementsTheEngineDoesNotSee() throws IOException {
        if (outputs == null) {
            outputs = CloudFormationUpdateAuditTest.deployTheCommonStack();
            LambdaWebCodeBuckets.create(s3, WEB_CODE);
            s3.putObject(WEB_CODE, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
            outputs.put("WebCode", WEB_CODE);
        }
        services.storage = storage;
        Answer<Object> real = AdditionalAnswers.delegatesTo(ClientProxy.unwrap(dispatcher));
        QuarkusMock.installMockForType(Mockito.mock(CfnResourceDispatcher.class, Mockito.withSettings()
                .defaultAnswer(invocation -> real.answer(refusing(invocation)))), CfnResourceDispatcher.class);
    }

    /** The {@code call}, which says of an update of the resource under test that the engine sees no replacement. */
    private static InvocationOnMock refusing(InvocationOnMock call) {
        Object[] arguments = call.getArguments();
        if ("provision".equals(call.getMethod().getName()) && arguments.length == REFUSES + 1
                && "R".equals(arguments[0]) && arguments[CHANGES] instanceof PropertyChanges changes) {
            arguments[CHANGES] = new PropertyChanges(changes.byName(), false);
            arguments[REFUSES] = true;
        }
        return call;
    }

    @AfterAll
    static void forgetTheCases() {
        outputs = null;
        CloudFormationUpdateAuditTest.forgetTheFiles();
    }

    static Stream<String> rows() throws IOException {
        JsonNode rows = MAPPER.readTree(Files.readString(RESOURCES.resolve(ROWS)));
        return IntStream.range(0, rows.size()).mapToObj(number -> number + " " + (rows.get(number).has("case")
                ? rows.get(number).get("case").asString() : rows.get(number).get("type").asString()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void nothingIsReplaced(String row) throws IOException {
        int number = Integer.parseInt(row.split(" ")[0]);
        JsonNode changed = MAPPER.readTree(CloudFormationUpdateAuditTest.filled(ROWS, outputs)).get(number);
        ObjectNode one = changed.has("case") ? caseOf(changed) : (ObjectNode) changed;
        String stack = "own" + number;
        ObjectNode after = MAPPER.createObjectNode();
        for (JsonNode properties : List.of(one.path("a"), changed.get("change"))) {
            properties.properties().forEach(property -> after.set(property.getKey(), property.getValue()));
        }
        try (CloudFormationClient client = CloudFormationUpdateAuditTest.client(one)) {
            CfnStackWaits.createStack(client, stack, CloudFormationUpdateAuditTest.template(one, one.path("a"), stack),
                    "CREATE_COMPLETE");
            String id = idOf(client, stack);
            Map<String, String> held = services.stored(CloudFormationUpdateAuditTest.OTHER_FILES);

            CfnStackWaits.updateStack(client, stack, CloudFormationUpdateAuditTest.template(one, after, stack),
                    "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(REFUSED, reason(client, stack));
            assertEquals(id, idOf(client, stack));
            assertEquals(List.of(), differences(held, services.stored(CloudFormationUpdateAuditTest.OTHER_FILES)));
        }
    }

    /** The case that {@code row} names, with what the row adds to it. */
    private static ObjectNode caseOf(JsonNode row) throws IOException {
        ObjectNode one = (ObjectNode) MAPPER.readTree(CloudFormationUpdateAuditTest.filled("update-audit/cases.json",
                outputs)).get(row.get("case").asString());
        if (row.has("extra")) {
            one.withObject("/extra").setAll((ObjectNode) row.get("extra"));
        }
        if (row.has("dependsOn")) {
            one.set("dependsOn", row.get("dependsOn"));
        }
        return one;
    }

    private static String idOf(CloudFormationClient client, String stack) {
        return client.describeStackResource(request -> request.stackName(stack).logicalResourceId("R"))
                .stackResourceDetail().physicalResourceId();
    }

    private static String reason(CloudFormationClient client, String stack) {
        return client.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> "R".equals(event.logicalResourceId())
                        && "UPDATE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse(null);
    }

    /** A record without the time its schedule last ran, which the scheduler writes on its own while a case runs. */
    private static String ofTheRequest(String record) {
        return record == null ? null : LAST_FIRED.matcher(record).replaceAll("");
    }

    private static List<String> differences(Map<String, String> before, Map<String, String> after) {
        List<String> differences = new ArrayList<>();
        Set<String> keys = new TreeSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (String key : keys) {
            if (!Objects.equals(ofTheRequest(before.get(key)), ofTheRequest(after.get(key)))) {
                differences.add(key + "\n    < " + before.get(key) + "\n    > " + after.get(key));
            }
        }
        return differences;
    }

    @Test
    void everyProvisionerThatDecidesHasARow() throws IOException {
        Set<String> deciding = new TreeSet<>();
        try (Stream<Path> files = Files.list(PROVISIONERS)) {
            for (Path file : files.toList()) {
                if (CHECK.matcher(Files.readString(file)).find()) {
                    deciding.add(file.getFileName().toString().replace(".java", ""));
                }
            }
        }
        Map<String, String> provisioners = new HashMap<>();
        for (String line : Files.readAllLines(RESOURCES.resolve("supported-resource-types.tsv"))) {
            String[] parts = line.split("\t");
            provisioners.put(parts[0], parts.length > 1 ? parts[1] : "");
        }
        JsonNode cases = MAPPER.readTree(Files.readString(RESOURCES.resolve("update-audit/cases.json")));
        Set<String> tested = new TreeSet<>();
        for (JsonNode row : MAPPER.readTree(Files.readString(RESOURCES.resolve(ROWS)))) {
            tested.add(provisioners.get((row.has("case") ? cases.get(row.get("case").asString()) : row).get("type")
                    .asString()));
        }
        assertEquals(deciding, tested, "A provisioner that decides on a replacement needs a row in " + ROWS);
    }
}
