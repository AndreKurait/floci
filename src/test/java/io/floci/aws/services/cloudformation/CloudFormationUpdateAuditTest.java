package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update reaches the services: a resource created with new properties, and one that an update changed to them, leave
 * the services the same state. A property that a provisioner reads on a create and forgets on an update shows as a
 * difference, while the stack says UPDATE_COMPLETE.
 *
 * <p>Each case in {@code update-audit/cases.json} has a type and two property sets that AWS changes into each other in
 * place. The test goes both ways, so it also sees a property the update drops, except for a {@code oneWay} case, which
 * cannot be changed back. It reads what the services hold from their persistent storage, and so knows nothing about any
 * type. {@code @{Name}} in a case is an output of {@code common-stack.json}, and {@code {S}} the name of the case's own
 * stack.
 *
 * <p>The same cases show that an update which fails is undone: a resource whose stack rolls back after its own update
 * was done has what it had before. A rollback is an update the other way round, so what an update of the case leaves
 * may stay, and {@code known-rollback-differences.tsv} has what stays besides.
 *
 * <p>A new resource type needs a case. {@code types-without-a-case.txt} names the ones that have none yet.
 * {@code known-differences.tsv} has the differences that stay: a case, {@code ab}, {@code ba} or {@code both}, the start
 * of a field, and the reason. AWS has most of them, too. A reason that begins with "gap:" is still to be repaired, and
 * one with "open:" needs a look at real AWS first. All three files only shrink.
 *
 * <p>The cases run in {@link #PARTS} tests, so that none comes near the time limit of a test: part {@code n} has the
 * cases whose number in {@code cases.json} leaves {@code n} when divided by {@link #PARTS}. A part needs nothing from
 * another, and {@link #everyCaseIsAuditedByExactlyOnePart} sees to it that no case is left out.
 */
@QuarkusTest
@TestProfile(CloudFormationUpdateAuditTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloudFormationUpdateAuditTest {

    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation/update-audit");
    private static final String KNOWN_DIFFERENCES = "known-differences.tsv";
    /** The same for a resource that a failed update left changed. */
    private static final String KNOWN_ROLLBACK_DIFFERENCES = "known-rollback-differences.tsv";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    /** How many tests the cases are shared among. */
    private static final int PARTS = 6;

    /** Files that describe a stack, a point in time or a whole account, not the resource. */
    static final Pattern OTHER_FILES = Pattern.compile("cloudformation|cloudtrail-event|resourceexplorer2|"
            + "cloudwatch-metric|(?<!app)config-|tagging|billing|health|route53-changes|cwlogs-streams|cwalarms|sqs-messages|"
            + "cloudmap-operations|eks-updates|codedeploy-deployment-configs|scheduler-groups|scheduler-schedule-runs|"
            + "iam-sessions|lightsail-operations");
    /** Fields that differ between any two resources, or tell only when and how often one was changed. */
    private static final Pattern OTHER_FIELDS = Pattern.compile("(?i)associationid|iam-policies\\.attachmentcount|"
            + "ssm-parameters\\.version|revision|lastmodified|lastupdate|updated|modified|created|createdat|creationdate|"
            + "starttime|timestamp|etag|sequence|nonce|expiration|codesha|versionid|clienttoken|clientrequesttoken|"
            + "settledat|launchtime|attachtime|histor(y|ies)|macaddress|privatednsname|resourcerecordsetcount|"
            + "servicescount|"
            + "taskscount|backingkeys|signingsecret|requesttags|delegationnameservers|route53-records\\[]\\.records|"
            + "certificatebody|privatekey|eks-oidc-keys\\.publickey|acm-certificates\\.serial|resourcerecord|"
            + "iam-saml-providers\\.uuid|"
            + "availableipaddresscount|"
            + "lastcompleteddeployment|lastsettleddeployment|versionnumber|hostedzoneid|zones\\.id|rootresourceid|"
            + "loggingtime|lastfiredat|lastaccesseddate|apigateway-\\w+\\.id|cachenamespace|runningcount|pendingcount|"
            + "proxyport|rds-instances\\.endpoint\\.port|neptune-(clusters|instances)\\.port|"
            + "(amazonmq-brokers|msk-clusters)\\.(volumeid|dockervolumename)|msk-clusters\\.currentversion");
    /** Generated values, replaced one after the other. */
    private static final Map<Pattern, String> GENERATED = new LinkedHashMap<>();

    static {
        GENERATED.put(Pattern.compile("\\d{4}-\\d\\d-\\d\\dT[\\d:.]+(Z|[+-]\\d\\d:?\\d\\d)?"), "<time>");
        // The version of a user pool's domain.
        GENERATED.put(Pattern.compile("\\b20\\d{12}\\b"), "<time>");
        // The point of a P-256 key, alone or in its SubjectPublicKeyInfo.
        GENERATED.put(Pattern.compile("(MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE)?[A-Za-z0-9+/]{86}=="), "<public key>");
        GENERATED.put(Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "<uuid>");
        GENERATED.put(Pattern.compile("(?<=AWSServiceRoleForAmazonPrometheusScraper_)[0-9a-f-]+"), "<id>");
        GENERATED.put(Pattern.compile("\\be-[0-9a-z]{10}\\b"), "<environment id>");
        GENERATED.put(Pattern.compile("\\b(vpc|subnet|sg|sgr|eni|rtb|rtbassoc|igw|nat|eipalloc|eipassoc|vpce|vpce-svc|lt|pl|acl|"
                + "fl|i|vol|ami|asg|key)-[0-9a-f]{8,}\\b"), "<id>");
        GENERATED.put(Pattern.compile("(?<=\\.amazonaws\\.com/id/)[0-9A-F]{32}\\b"), "<issuer id>");
        GENERATED.put(Pattern.compile("(?<=/)a-[0-9a-z]{17}\\b"), "<association id>");
        // Before <hex>, which an id that happens to be all digits would be taken for.
        GENERATED.put(Pattern.compile("\\b(db|cluster)-[0-9A-F]{24}\\b"), "<id>");
        GENERATED.put(Pattern.compile("\\bd[0-9a-z]{13}(?=\\.cloudfront\\.net\\b)"), "<distribution>");
        GENERATED.put(Pattern.compile("\\b[0-9a-f]{16,}\\b"), "<hex>");
        GENERATED.put(Pattern.compile("\\b(AROA|AIDA|AGPA|ANPA|AIPA|AKIA|ASCA)[A-Z0-9]{12,}\\b"), "<iam id>");
        GENERATED.put(Pattern.compile("\\bcar-[a-z0-9]{8}\\b"), "<id>");
        GENERATED.put(Pattern.compile("(?<=:domainconfiguration/[\\w:<>-]{1,128}/)[0-9a-f]{5}\\b"), "<id>");
        // The secret of an access key.
        GENERATED.put(Pattern.compile("(?<![\\w+/])[A-Za-z0-9+/]{40}(?![\\w+/=])"), "<secret>");
        // Before a time, which one of digits alone looks like.
        GENERATED.put(Pattern.compile("(?<=-)[0-9a-f]{8,13}\\b"), "<random>");
        GENERATED.put(Pattern.compile("\\b1[6-9]\\d{8}(\\d{3})?(\\.\\d+)?\\b"), "<time>");
        GENERATED.put(Pattern.compile("\\b10\\.\\d+\\.\\d+\\.\\d+\\b(?!/)"), "<address>");
    }

    /** One record of a service's file: its fields, each with how often it has that value. */
    record Held(Map<String, Integer> fields) {

        int inCommonWith(Held other) {
            return fields.entrySet().stream()
                    .mapToInt(field -> Math.min(field.getValue(), other.fields.getOrDefault(field.getKey(), 0))).sum();
        }
    }

    private record StoredFile(String text, Map<String, String> records) { }

    /** A line of known-differences.tsv or known-rollback-differences.tsv. */
    private record Known(String name, String direction, String field, String reason) {

        static Known of(String line) {
            String[] parts = line.split("\t");
            assertEquals(4, parts.length, "Expected case, direction, field and reason: " + line);
            return new Known(parts[0], parts[1], parts[2], parts[3]);
        }

        boolean covers(String difference) {
            String[] parts = difference.split("\t");
            return name.equals(parts[0]) && ("both".equals(direction) || direction.equals(parts[1]))
                    && parts[2].startsWith(field);
        }
    }

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    /** What was read of each file of the storage, which the parts run one after the other and so share. */
    private static final Map<Path, StoredFile> FILES = new HashMap<>();
    /** {@code cases.json} with the outputs of the common stack filled in. */
    private static String deployableCases;

    CloudFormationClient cloudFormation;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            // S3 objects, metric data points and log events are journaled, and their file changes only when the journal
            // is compacted, a minute after the store opened in a test. A run that takes longer than that would have the
            // compaction put everything written since the start into whichever case it falls in.
            return Map.of("floci.storage.mode", "persistent", "floci.services.rds.mock", "true",
                    "floci.services.docdb.mock", "true", "floci.services.neptune.mock", "true",
                    "floci.storage.wal.compaction-interval-ms", String.valueOf(Duration.ofHours(1).toMillis()),
                    "floci.storage.persistent-path", "target/update-audit-" + UUID.randomUUID());
        }
    }

    /** Deploys the common stack in the first part to run, as the port of the app is only known once a test runs. */
    private void deployTheCommonStackOnce() throws IOException {
        if (deployableCases != null) {
            return;
        }
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            String cases = Files.readString(RESOURCES.resolve("cases.json"));
            for (Output output : deployTheCommonStack(client)) {
                cases = cases.replace("@{" + output.outputKey() + "}", output.outputValue());
            }
            deployableCases = cases;
        }
    }

    /** Deploys what the cases share, and returns its outputs. */
    static List<Output> deployTheCommonStack(CloudFormationClient client) throws IOException {
        // Its repository also starts the image registry, which lists what earlier tests left in it, before a case.
        // Its permission set stores the account's Identity Center instance, which Floci makes when it is first used.
        // Its rule groups start Cortex where Docker is there, whose image takes longer to pull than a case waits.
        String template = Files.readString(RESOURCES.resolve("common-stack.json"));
        client.createStack(request -> request.stackName("update-audit-common").templateBody(template));
        CfnStackWaits.awaitStatusWithin("update-audit-common", "CREATE_COMPLETE", Duration.ofMinutes(1));
        return CfnStackWaits.awaitStatus(client, "update-audit-common", "CREATE_COMPLETE").outputs();
    }

    @AfterAll
    static void forgetTheFiles() {
        FILES.clear();
        deployableCases = null;
    }

    static IntStream parts() {
        return IntStream.range(0, PARTS);
    }

    /** The cases of one part, in the order of {@code cases.json}: those whose number leaves {@code part} modulo PARTS. */
    static List<String> casesOfPart(List<String> names, int part) {
        List<String> own = new ArrayList<>();
        for (int number = part; number < names.size(); number += PARTS) {
            own.add(names.get(number));
        }
        return own;
    }

    private static List<String> namesOf(JsonNode cases) {
        List<String> names = new ArrayList<>();
        cases.properties().forEach(named -> names.add(named.getKey()));
        return names;
    }

    /** What the two states that one direction of a case is to have the same have not in common. */
    private interface Audit {
        List<String> differences(JsonNode one, String stack, JsonNode first, JsonNode second) throws IOException;
    }

    @ParameterizedTest(name = "cases numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    @Order(1)
    void anUpdateLeavesTheServicesWhatACreateDoes(int part) throws IOException {
        audit(part, KNOWN_DIFFERENCES, List.of(), this::betweenUpdateAndCreate, "An update left another state than a "
                + "create, or a case could not be deployed. < is in the created resource, > in the updated one.");
    }

    /** After the other one, which makes what a rollback would otherwise be the first to make in the account. */
    @ParameterizedTest(name = "cases numbered {0} modulo " + PARTS)
    @MethodSource("parts")
    @Order(2)
    void anUpdateThatFailsLeavesTheServicesWhatTheyHad(int part) throws IOException {
        List<Known> updates = known(KNOWN_DIFFERENCES).stream()
                .map(one -> new Known(one.name(), "both", one.field(), one.reason())).toList();
        audit(part, KNOWN_ROLLBACK_DIFFERENCES, updates, this::betweenRollbackAndBefore, "The rollback of an update "
                + "left another state than there was before, or failed. < is in the resource before the update, > in the "
                + "one after.");
    }

    private static List<Known> known(String file) throws IOException {
        return Files.readAllLines(RESOURCES.resolve(file)).stream().map(Known::of).toList();
    }

    private void audit(int part, String knownDifferences, List<Known> allowed, Audit audit, String message)
            throws IOException {
        deployTheCommonStackOnce();
        Set<String> found = new TreeSet<>();
        List<String> report = new ArrayList<>();
        JsonNode cases = MAPPER.readTree(deployableCases);
        List<String> own = casesOfPart(namesOf(cases), part);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            cloudFormation = client;
            for (String name : own) {
                JsonNode one = cases.get(name);
                compare(audit, name, one, "ab", one.get("a"), one.get("b"), found, report);
                if (!one.has("oneWay")) {
                    compare(audit, name, one, "ba", one.get("b"), one.get("a"), found, report);
                }
            }
        }
        List<Known> known = known(knownDifferences);
        assertEquals(List.of(), report.stream()
                        .filter(line -> allowed.stream().noneMatch(one -> one.covers(line.split("\n")[0])))
                        .filter(line -> known.stream().noneMatch(one -> one.covers(line.split("\n")[0]))).toList(),
                message);
        assertEquals(List.of(), known.stream().filter(one -> own.contains(one.name()))
                        .filter(one -> found.stream().noneMatch(one::covers)).toList(),
                "These differences are gone, so their rows in " + knownDifferences + " go, too");
    }

    @Test
    void everyCaseIsAuditedByExactlyOnePart() throws IOException {
        List<String> names = namesOf(MAPPER.readTree(Files.readString(RESOURCES.resolve("cases.json"))));
        Map<String, Integer> audited = new TreeMap<>();
        parts().forEach(part -> casesOfPart(names, part).forEach(name -> audited.merge(name, 1, Integer::sum)));
        Map<String, Integer> once = new TreeMap<>();
        names.forEach(name -> once.put(name, 1));
        assertEquals(once, audited, "Each case of update-audit/cases.json belongs to one part, and to no more");

        Set<String> unknown = new TreeSet<>();
        for (String file : List.of(KNOWN_DIFFERENCES, KNOWN_ROLLBACK_DIFFERENCES)) {
            for (String line : Files.readAllLines(RESOURCES.resolve(file))) {
                String name = Known.of(line).name();
                if (!once.containsKey(name)) {
                    unknown.add(file + " " + name);
                }
            }
        }
        assertEquals(Set.of(), unknown, "These rows are of cases that cases.json does not have, which no part would check");
    }

    @Test
    void everyResourceTypeHasACaseOrIsListed() throws IOException {
        Set<String> types = new TreeSet<>();
        for (String line : Files.readAllLines(Path.of("src/test/resources/cloudformation/supported-resource-types.tsv"))) {
            types.add(line.split("\t")[0]);
        }
        MAPPER.readTree(Files.readString(RESOURCES.resolve("cases.json")))
                .forEach(one -> types.remove(one.get("type").asString()));
        assertEquals(new TreeSet<>(Files.readAllLines(RESOURCES.resolve("types-without-a-case.txt"))), types,
                "A new resource type needs a case in update-audit/cases.json; one that got a case leaves the list");
    }

    /** Compares a resource created from {@code second} with one created from {@code first} and updated to it. */
    private List<String> betweenUpdateAndCreate(JsonNode one, String stack, JsonNode first, JsonNode second)
            throws IOException {
        String created = "c" + stack;
        String updated = "u" + stack;
        Map<String, String> before = stored();
        CfnStackWaits.createStack(cloudFormation, created, template(one, second, created), "CREATE_COMPLETE");
        Map<String, String> between = stored();
        Map<String, List<Held>> wanted = held(before, between, created);
        CfnStackWaits.createStack(cloudFormation, updated, template(one, first, updated), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(cloudFormation, updated, template(one, second, updated), "UPDATE_COMPLETE");
        return differences(wanted, held(between, stored(), updated));
    }

    /** Compares a resource before an update to {@code second} that a later resource fails with it after the rollback. */
    private List<String> betweenRollbackAndBefore(JsonNode one, String name, JsonNode first, JsonNode second)
            throws IOException {
        String stack = "r" + name;
        String id = CfnStackWaits.createStack(cloudFormation, stack, template(one, first, stack), "CREATE_COMPLETE")
                .stackId();
        try {
            Map<String, String> before = stored();
            ObjectNode failing = (ObjectNode) MAPPER.readTree(template(one, second, stack));
            ((ObjectNode) failing.get("Resources")).setAll((ObjectNode) MAPPER.readTree(
                    "{" + CfnStackWaits.failingResourceAfter("R").strip().substring(1) + "}"));
            CfnStackWaits.updateStack(cloudFormation, stack, failing.toString(), "UPDATE_ROLLBACK_COMPLETE");
            Map<String, String> after = stored();
            return differences(held(after, before, stack), held(before, after, stack));
        } finally {
            // An account has only so many of some resources. One that is protected from its deletion may stay.
            cloudFormation.deleteStack(request -> request.stackName(id));
            CfnStackWaits.awaitTerminal(id);
        }
    }

    private static void compare(Audit audit, String name, JsonNode one, String direction, JsonNode first,
                                JsonNode second, Set<String> found, List<String> report) throws IOException {
        List<String> differences = new ArrayList<>();
        try {
            differences.addAll(audit.differences(one, (name + direction).toLowerCase(), first, second));
        } catch (RuntimeException | AssertionError failure) {
            differences.add("not deployed\t" + failure);
        }
        for (String difference : new TreeSet<>(differences)) {
            String[] parts = difference.split("\t", 2);
            String key = String.join("\t", name, direction, parts[0]);
            found.add(key);
            report.add(key + "\n    " + parts[1]);
        }
    }

    static String template(JsonNode one, JsonNode properties, String stack) {
        ObjectNode template = MAPPER.createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        one.path("extra").properties().forEach(extra -> resources.set(extra.getKey(), extra.getValue()));
        ObjectNode resource = resources.putObject("R").put("Type", one.get("type").asString());
        ObjectNode all = resource.putObject("Properties");
        one.path("fixed").properties().forEach(fixed -> all.set(fixed.getKey(), fixed.getValue()));
        properties.properties().forEach(property -> all.set(property.getKey(), property.getValue()));
        return template.toString().replace("{S}", stack);
    }

    /** Everything the services hold: "file key" to the record's JSON. */
    private Map<String, String> stored() throws IOException {
        return stored(OTHER_FILES);
    }

    /** What the services hold in the files whose names {@code others} does not find. */
    Map<String, String> stored(Pattern others) throws IOException {
        Map<String, String> stored = new HashMap<>();
        Path folder = Path.of(storage);
        for (Path path : storedFiles(folder)) {
            String name = storeName(folder.relativize(path));
            if (name.isEmpty() || others.matcher(name).find()) {
                continue;
            }
            StoredFile file = read(path);
            if (file != null) {
                file.records().forEach((key, value) -> {
                    // A function's first run makes its log group, whenever that run happens to be.
                    if (!key.contains("/aws/lambda/")) {
                        stored.put(name + " " + key, value);
                    }
                });
            }
        }
        return stored;
    }

    static List<Path> storedFiles(Path folder) throws IOException {
        List<Path> paths = new ArrayList<>();
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                if (path.toString().endsWith(".json")) {
                    paths.add(path);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path path, IOException gone) {
                return FileVisitResult.CONTINUE; // a temporary file that has its final name by now
            }
        });
        return paths;
    }

    /**
     * The name of the store a file holds, without its ending: a store with a Region in its keys keeps its records in
     * {@code regional-v2/<its encoded name>/<generation>/data.json}. Empty for the receipt beside them.
     */
    static String storeName(Path file) {
        String name = file.toString();
        if (file.startsWith("regional-v2")) {
            if (file.endsWith("ready.json")) {
                return "";
            }
            name = new String(Base64.getUrlDecoder().decode(file.getName(1).toString()), StandardCharsets.UTF_8);
        }
        return name.replaceFirst("\\.json$", "");
    }

    private StoredFile read(Path path) throws IOException {
        String text;
        try {
            text = Files.readString(path);
        } catch (NoSuchFileException e) {
            return null;
        }
        StoredFile known = FILES.get(path);
        if (known != null && known.text().equals(text)) {
            return known;
        }
        Map<String, String> records = new HashMap<>();
        JsonNode content = MAPPER.readTree(text);
        if (content.isObject()) {
            content.properties().forEach(entry -> records.put(entry.getKey(), entry.getValue().toString()));
        } else if (content.isArray()) {
            for (int i = 0; i < content.size(); i++) {
                records.put(String.valueOf(i), content.get(i).toString());
            }
        }
        StoredFile file = new StoredFile(text, records);
        FILES.put(path, file);
        return file;
    }

    /** The records this stack made or changed, by file. Of one that was there before, only what the stack changed in it. */
    Map<String, List<Held>> held(Map<String, String> before, Map<String, String> after, String stack) {
        Map<String, String> names = new TreeMap<>(Comparator.comparing(String::length).reversed()
                .thenComparing(Comparator.naturalOrder()));
        for (StackResource resource : cloudFormation.describeStackResources(request -> request.stackName(stack))
                .stackResources()) {
            String id = resource.physicalResourceId();
            for (String part : List.of(id, id.substring(id.lastIndexOf('/') + 1), id.substring(id.lastIndexOf(':') + 1),
                    id.substring(id.lastIndexOf('|') + 1))) {
                if (part.length() > (part.chars().allMatch(Character::isDigit) ? 5 : 3) && !ACCOUNT.equals(part)) {
                    // A policy or a permission can have the id of the resource it belongs to.
                    names.merge(part, "<" + resource.logicalResourceId() + ">",
                            (one, other) -> one.compareTo(other) < 0 ? one : other);
                }
            }
        }
        UnaryOperator<String> plain = value -> plain(value, stack, names);
        Map<String, List<Held>> held = new TreeMap<>();
        after.forEach((key, text) -> {
            String old = before.get(key);
            if (text.equals(old)) {
                return;
            }
            String file = key.substring(0, key.indexOf(' '));
            Map<String, Integer> fields = new TreeMap<>();
            fields(MAPPER.readTree(text), file, plain, (path, value) -> {
                if (!OTHER_FIELDS.matcher(path).find()) {
                    fields.merge(path + " = " + value, 1, Integer::sum);
                }
            });
            if (old != null) {
                fields(MAPPER.readTree(old), file, plain, (path, value) ->
                        fields.computeIfPresent(path + " = " + value, (field, count) -> count > 1 ? count - 1 : null));
            }
            if (!fields.isEmpty()) {
                held.computeIfAbsent(file, ignored -> new ArrayList<>()).add(new Held(fields));
            }
        });
        return held;
    }

    private static String plain(String text, String stack, Map<String, String> names) {
        String plain = text;
        for (Map.Entry<String, String> name : names.entrySet()) {
            plain = plain.replace(name.getKey(), name.getValue());
        }
        plain = plain.replace(stack, "<S>");
        for (Map.Entry<Pattern, String> generated : GENERATED.entrySet()) {
            plain = generated.getKey().matcher(plain).replaceAll(generated.getValue());
        }
        return plain;
    }

    /**
     * Every value in {@code node} with its path, generated values and points in time replaced. A document that a string
     * holds is taken apart, too.
     */
    private static void fields(JsonNode node, String path, UnaryOperator<String> plain, BiConsumer<String, String> field) {
        if (node.isObject() && !node.isEmpty()) {
            node.properties().forEach(member ->
                    fields(member.getValue(), path + "." + plain.apply(member.getKey()), plain, field));
        } else if (node.isArray() && !node.isEmpty()) {
            node.forEach(member -> fields(member, path + "[]", plain, field));
        } else if (node.isNumber() && (between(node, 1.6e9, 2e9) || between(node, 1.6e12, 2e12))) {
            field.accept(path, "<time>");
        } else if (node.isString()) {
            JsonNode document = document(node.asString());
            if (document != null) {
                fields(document, path, plain, field);
            } else {
                field.accept(path, plain.apply(node.asString()));
            }
        } else {
            field.accept(path, node.toString());
        }
    }

    private static boolean between(JsonNode number, double low, double high) {
        return number.asDouble() > low && number.asDouble() < high;
    }

    /** The JSON object or array that {@code text} is, or null. */
    private static JsonNode document(String text) {
        if (!text.startsWith("{") && !text.startsWith("[")) {
            return null;
        }
        try {
            JsonNode document = MAPPER.readTree(text);
            return document.isContainer() && !document.isEmpty() ? document : null;
        } catch (JacksonException notJson) {
            return null;
        }
    }

    /** Each difference as "path TAB text". The two most similar records of a file are taken for the same one. */
    static List<String> differences(Map<String, List<Held>> wanted, Map<String, List<Held>> got) {
        List<String> differences = new ArrayList<>();
        Set<String> names = new TreeSet<>(wanted.keySet());
        names.addAll(got.keySet());
        for (String file : names) {
            List<Held> left = new ArrayList<>(wanted.getOrDefault(file, List.of()));
            List<Held> right = new ArrayList<>(got.getOrDefault(file, List.of()));
            while (!left.isEmpty() && !right.isEmpty()) {
                Held one = left.getFirst();
                Held other = right.getFirst();
                for (Held a : left) {
                    for (Held b : right) {
                        if (a.inCommonWith(b) > one.inCommonWith(other)) {
                            one = a;
                            other = b;
                        }
                    }
                }
                left.remove(one);
                right.remove(other);
                Set<String> fields = new TreeSet<>(one.fields().keySet());
                fields.addAll(other.fields().keySet());
                for (String field : fields) {
                    int difference = one.fields().getOrDefault(field, 0) - other.fields().getOrDefault(field, 0);
                    if (difference != 0) {
                        differences.add(field.substring(0, field.indexOf(" = ")) + "\t" + (difference > 0 ? "< " : "> ") + field);
                    }
                }
            }
            left.forEach(record -> differences.add(file + "\t<< one more record: " + record.fields().keySet()));
            right.forEach(record -> differences.add(file + "\t>> one more record: " + record.fields().keySet()));
        }
        return differences;
    }
}
