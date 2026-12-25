package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final List<String> done = new ArrayList<>();
    private String policy;
    private String afterTheWrite;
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
        assertEquals(List.of("write", "undo"), done);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(stack).getStatus());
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

    private static Set<String> types() {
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
        ObjectNode template = mapper.createObjectNode();
        template.putObject("Resources").putObject("One").put("Type", type)
                .set("Properties", mapper.readTree(properties));
        String name = kind.toLowerCase() + done.size() + (afterTheWrite == null ? "" : afterTheWrite.length());
        service.createChangeSet(stack, name, kind, template.toString(), null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSet(stack, name, REGION).get(30, TimeUnit.SECONDS);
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
                return;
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
            CfnRollback.guarded(resource, ctx, false, () -> { }, () -> rollbackUpdate(resource), () -> {
                done.add("write");
                policy = afterTheWrite;
                throw new AwsException("InternalFailure", "Half way", 500);
            });
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            done.add("undo");
            return true;
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
