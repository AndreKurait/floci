package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationUpdateAuditTest.Held;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.ClientProxy;
import io.quarkus.arc.InjectableBean;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.Bean;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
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
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update of a resource that fails half way is undone: where a service refuses one of the calls that an update makes,
 * the resource has afterwards what it had before, the changes of the calls before it included.
 *
 * <p>The cases are those of {@link CloudFormationUpdateAuditTest}, each with other tags besides where an update can
 * change them. The test stands between the provisioners and the services. It first lets an update through and notes
 * which calls change what the services have stored. Then it makes the update once for each of these calls but the first, and
 * refuses that one. A type whose update makes only one such call has nothing to undo, and a call that takes away what a
 * replacement has replaced does not fail the update.
 *
 * <p>{@code half-made-updates.tsv} has what stays: a type, the start of a field, and the reason. A reason that begins
 * with "gap:" is still to be repaired. The test fails for a row that nothing needs any more, so the file only shrinks.
 * {@code types-without-a-case.txt} names the types that this does not reach.
 *
 * <p>The types run in {@link #PARTS} tests, so that none takes much longer than a minute: part {@code n} has the types
 * whose number leaves {@code n} when divided by {@link #PARTS}.
 */
@QuarkusTest
@TestProfile(CloudFormationHalfMadeUpdateTest.Profile.class)
class CloudFormationHalfMadeUpdateTest {

    private static final Logger LOG = Logger.getLogger(CloudFormationHalfMadeUpdateTest.class);
    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation/update-audit");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int PARTS = 10;
    /** Files that the audit leaves out, as other resources change them, too, by the types that keep their own there. */
    private static final Map<String, String> OWN_FILES = Map.of("AWS::Config::", "|(?<!app)config-",
            "AWS::CloudWatch::", "|cwalarms", "AWS::ResourceExplorer2::", "|resourceexplorer2",
            "AWS::Scheduler::", "|scheduler-groups");
    private static final ServiceCalls CALLS = new ServiceCalls();

    private static JsonNode cases;

    /** What an update left, or a line of half-made-updates.tsv, which has a reason in the place of the text. */
    private record Left(String type, String field, String text) {

        static Left of(String line) {
            String[] parts = line.split("\t");
            assertEquals(3, parts.length, "Expected type, field and reason in half-made-updates.tsv: " + line);
            return new Left(parts[0], parts[1], parts[2]);
        }

        boolean covers(Left left) {
            return type.equals(left.type) && left.field.startsWith(field);
        }
    }

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    private final CloudFormationUpdateAuditTest services = new CloudFormationUpdateAuditTest();

    public static class Profile implements QuarkusTestProfile {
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
        CloudFormationUpdateAuditTest.forgetTheFiles();
    }

    @ParameterizedTest(name = "types numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    void anUpdateThatFailsHalfWayIsUndone(int part) throws Exception {
        List<Left> found = new ArrayList<>();
        Set<String> own = new TreeSet<>();
        services.storage = storage;
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1)) {
            services.cloudFormation = client;
            if (cases == null) {
                String text = Files.readString(RESOURCES.resolve("cases.json"));
                for (Output output : CloudFormationUpdateAuditTest.deployTheCommonStack(client)) {
                    text = text.replace("@{" + output.outputKey() + "}", output.outputValue());
                }
                cases = MAPPER.readTree(text);
            }
            CALLS.standBeforeTheServices(Path.of(storage));
            List<String> types = typesWithACase();
            for (int number = part; number < types.size(); number += PARTS) {
                own.add(types.get(number));
            }
            for (Map.Entry<String, JsonNode> named : cases.properties()) {
                String name = named.getKey();
                JsonNode one = named.getValue();
                if (!own.contains(one.get("type").asString())) {
                    continue;
                }
                fail(client, name, one, "ab", one.get("a"), one.get("b"), found);
                if (!one.has("oneWay")) {
                    fail(client, name, one, "ba", one.get("b"), one.get("a"), found);
                }
            }
        }
        List<Left> known = Files.readAllLines(RESOURCES.resolve("half-made-updates.tsv")).stream()
                .map(Left::of).toList();
        assertEquals(List.of(), found.stream()
                        .filter(left -> known.stream().noneMatch(one -> one.covers(left))).toList(),
                "An update that failed half way left something changed. < is what the resource had, > what it has now");
        List<String> types = typesWithACase();
        assertEquals(List.of(), known.stream()
                        .filter(one -> own.contains(one.type) && found.stream().noneMatch(one::covers)
                                || !types.contains(one.type)).toList(),
                "These differences are gone, so their rows in half-made-updates.tsv go, too");
    }

    /** The types in the order in which the parts take them. All cases of a type are in one part, as are its rows. */
    private static List<String> typesWithACase() {
        return cases.valueStream().map(one -> one.get("type").asString()).distinct().sorted().toList();
    }

    /** Refuses each changing call but the first of an update from {@code first} to {@code second}, one at a time. */
    private void fail(CloudFormationClient client, String name, JsonNode one, String direction, JsonNode first,
                      JsonNode second, List<Left> found) {
        String type = one.get("type").asString();
        String stack = ("h" + name + direction).toLowerCase();
        List<String> calls = List.of();
        try {
            String id = create(client, stack, template(one, type, first, stack, false));
            CALLS.watch(others(type));
            try {
                CfnStackWaits.updateStack(client, stack, template(one, type, second, stack, true), "UPDATE_COMPLETE");
            } finally {
                calls = CALLS.changing();
                delete(client, id);
            }
        } catch (Exception | AssertionError failure) {
            report(found, type, name + direction, "", "not updated", failure.toString());
            return;
        }
        if (calls.isEmpty()) {
            report(found, type, name + direction, "", "no call seen", "");
        }
        LOG.info("CALLS\t" + type + "\t" + name + direction + "\t" + String.join(" ", calls));
        for (int number = 1; number < calls.size(); number++) {
            String call = calls.get(number);
            try {
                refuse(client, type, name + direction, one, first, second, stack + number, call, found);
            } catch (Exception | AssertionError failure) {
                report(found, type, name + direction, call, "failed", failure.toString());
            }
        }
    }

    private void refuse(CloudFormationClient client, String type, String name, JsonNode one, JsonNode first,
                        JsonNode second, String stack, String call, List<Left> found) throws IOException {
        String id = create(client, stack, template(one, type, first, stack, false));
        try {
            Map<String, String> before = services.stored(others(type));
            CALLS.refuse(call);
            boolean refused;
            String status;
            try {
                String update = template(one, type, second, stack, true);
                client.updateStack(request -> request.stackName(stack).templateBody(update));
                status = CfnStackWaits.awaitTerminal(id).status();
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
            Map<String, String> after = services.stored(others(type));
            Map<String, List<Held>> had = services.held(after, before, stack);
            for (String difference : new TreeSet<>(CloudFormationUpdateAuditTest.differences(had,
                    services.held(before, after, stack)))) {
                String[] parts = difference.split("\t", 2);
                report(found, type, name, call, parts[0], parts[1]);
            }
        } finally {
            delete(client, id);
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
        CfnStackWaits.awaitTerminal(id);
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

        private final Map<String, Integer> made = new TreeMap<>();
        /** Whether the thread is in such a call. What a service asks of another one is part of the call. */
        private final ThreadLocal<Boolean> inCall = ThreadLocal.withInitial(() -> false);
        private Map<ClientProxy, Object> stands;
        private Path storage;
        private Pattern others;
        private List<String> changing;
        private String refused;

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
            return Mockito.mock(kind, Mockito.withSettings().stubOnly()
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
            synchronized (this) {
                watched = changing != null;
                name = method + "#" + made.merge(method, 1, Integer::sum);
                if (name.equals(refused)) {
                    refused = null;
                    throw new AwsException("LimitExceededException", "Refused by the test", 400);
                }
            }
            Map<Path, String> before = watched ? written() : null;
            inCall.set(true);
            try {
                return passesOn.answer(call);
            } finally {
                inCall.set(false);
                if (watched && !written().equals(before)) {
                    synchronized (this) {
                        if (changing != null) {
                            changing.add(name);
                        }
                    }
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
        }

        synchronized List<String> changing() {
            List<String> calls = changing;
            changing = null;
            return calls;
        }

        synchronized void refuse(String call) {
            made.clear();
            refused = call;
        }

        /** Whether the call was made and refused. */
        synchronized boolean refused() {
            boolean done = refused == null;
            refused = null;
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
