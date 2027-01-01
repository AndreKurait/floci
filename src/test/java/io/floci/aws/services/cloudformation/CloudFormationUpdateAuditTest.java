package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.awaitility.core.ConditionTimeoutException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.organizations.OrganizationsClient;
import software.amazon.awssdk.services.organizations.model.PolicyType;
import software.amazon.awssdk.services.s3.S3Client;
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
import java.util.HashSet;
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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update reaches the services: a resource created with new properties, and one that an update changed to them, leave
 * the services the same state. A property that a provisioner reads on a create and forgets on an update shows as a
 * difference, while the stack says UPDATE_COMPLETE.
 *
 * <p>Each case in {@code update-audit/cases.json} has a type and two property sets that AWS changes into each other in
 * place. The test goes both ways, so it also sees a property the update drops, except for a {@code oneWay} case, which
 * cannot be changed back. It reads what the services hold from their persistent storage, and so knows nothing about any
 * type. {@code @{Name}} in a case is an output of {@code common-stack.json} or one of the few things a stack cannot
 * make, {@code {S}} the name of the case's own stack, and {@code {KEY}} a multi-Region key in us-east-1 of that stack.
 * A case may have an {@code account} and a {@code region} of its own. An account has one resource of a {@code single}
 * type, so each stack of such a case goes before the next one comes.
 *
 * <p>The same cases show that an update which fails is undone: a resource whose stack rolls back after its own update
 * was done has what it had before. A rollback is an update the other way round, so what an update of the case leaves
 * may stay, and {@code known-rollback-differences.tsv} has what stays besides.
 *
 * <p>A new resource type needs a case. {@code types-without-a-case.txt} names the ones that have none yet, with the
 * reason where this test cannot make one.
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
    /** Follows the file in a row that is for one more record of it, before the value that the record has, if any. */
    static final String ADDED = " >>";
    private static final String KNOWN_DIFFERENCES = "known-differences.tsv";
    /** The same for a resource that a failed update left changed. */
    private static final String KNOWN_ROLLBACK_DIFFERENCES = "known-rollback-differences.tsv";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String EMPTY_CRL = "-----BEGIN X509 CRL-----\nMAA=\n-----END X509 CRL-----\n";
    /** How many tests the cases are shared among. */
    private static final int PARTS = 6;

    private static final String CONFIG_FILES = "(?<![a-z-])config-(evaluations|recorder|tags)|";
    private static final String EXPLORER_FILES = "resourceexplorer2-(?!views)|";
    /** Files that describe a stack, a point in time or a whole account, not the resource. */
    static final Pattern OTHER_FILES = Pattern.compile("cloudformation(?!-stackset(s|-instances)$)|"
            + "cloudtrail-event|" + EXPLORER_FILES + "cloudwatch-metric|" + CONFIG_FILES + "tagging|billing|"
            + "(?<!route53-)health|route53-changes|cwlogs-streams|sqs-messages|cloudmap-operations|"
            + "eks-updates|codedeploy-deployment-configs|scheduler-schedule-runs|iam-sessions|"
            + "lightsail-operations");
    /** Fields that differ between any two resources, or tell only when and how often one was changed. */
    private static final Pattern OTHER_FIELDS = Pattern.compile("(?i)associationid|iam-policies\\.attachmentcount|"
            + "ssm-parameters\\.version|^(?!amazonmq-).*revision|lastmodified|lastupdate|updated|modified|created|"
            + "createdat|creationdate|drainingtargets|"
            + "starttime|timestamp|etag(?!s)|sequence|nonce|expiration|codesha|versionid|clienttoken|"
            + "settledat|launchtime|attachtime|histor(y|ies)|macaddress|privatednsname|resourcerecordsetcount|"
            + "servicescount|clientrequesttoken|"
            + "taskscount|backingkeys|signingsecret|requesttags|delegationnameservers|route53-records\\[]\\.records|"
            + "certificatebody|privatekey|eks-oidc-keys\\.publickey|acm-certificates\\.serial|resourcerecord|"
            + "amplify-domains\\.verification\\.(name|target)|"
            + "amplifygen3-domains\\.validation\\.(name|target)|"
            + "iam-saml-providers\\.uuid|"
            + "organizations-policies\\.attachmentorders|"
            + "availableipaddresscount|"
            + "lastcompleteddeployment|lastsettleddeployment|versionnumber|hostedzoneid|zones\\.id|rootresourceid|"
            + "cwalarms\\.state|loggingtime|lastfiredat|lastaccesseddate|apigateway-\\w+\\.id|cachenamespace|runningcount|pendingcount|"
            + "proxyport|(rds|memorydb|elasticache)-[\\w-]+\\.\\w*endpoint\\.port|secretstring\\.port|"
            + "(memorydb|elasticache)-[\\w-]+\\.containerport|"
            + "neptune-(clusters|instances)\\.port|"
            + "hostkeyfingerprint|instancegroups\\[]\\.id|profileversion|workloadidentityarn|agentcore-identities\\.name|"
            + "(amazonmq-brokers|msk-clusters|opensearch-domains)\\.(volumeid|dockervolumename)|"
            + "msk-clusters\\.currentversion");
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
        GENERATED.put(Pattern.compile("\\b[de][0-9a-z]{13}(?=\\.cloudfront\\.net\\b)"), "<distribution>");
        GENERATED.put(Pattern.compile("\\b[0-9a-f]{16,}\\b"), "<hex>");
        GENERATED.put(Pattern.compile("\\b(AROA|AIDA|AGPA|ANPA|AIPA|AKIA|ASCA)[A-Z0-9]{12,}\\b"), "<iam id>");
        GENERATED.put(Pattern.compile("\\bcar-[a-z0-9]{8}\\b"), "<id>");
        GENERATED.put(Pattern.compile("(?<=:domainconfiguration/[\\w:<>-]{1,128}/)[0-9a-f]{5}\\b"), "<id>");
        // The secret of an access key.
        GENERATED.put(Pattern.compile("(?<![\\w+/])[A-Za-z0-9+/]{40}(?![\\w+/=])"), "<secret>");
        GENERATED.put(Pattern.compile("(?<=-)[0-9a-z]{26}(?=\\.[a-z0-9-]+\\.es\\.)"), "<random>");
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

        int size() {
            return fields.values().stream().mapToInt(Integer::intValue).sum();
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

        /**
         * A field with its value is for this value alone, also where it is all that a record has more, one with
         * {@link #ADDED} for one more record, and one without either for each that starts with it.
         */
        boolean covers(String difference) {
            String[] parts = difference.split("\n")[0].split("\t");
            String text = difference.strip();
            return name.equals(parts[0]) && ("both".equals(direction) || direction.equals(parts[1]))
                    && (field.contains(ADDED) ? parts[2].equals(field.substring(0, field.indexOf(ADDED)))
                            && adds(text, field)
                            : field.contains(" =") ? text.endsWith(field) || text.endsWith("[" + field + "]")
                            : parts[2].startsWith(field));
        }
    }

    @ConfigProperty(name = "floci.storage.persistent-path")
    String storage;

    /** What was read of each file of the storage, which the parts run one after the other and so share. */
    private static final Map<Path, StoredFile> FILES = new HashMap<>();
    /** What {@link #underWay is under way} still after the wait for it. */
    private static final Set<String> STAY_UNDER_WAY = new HashSet<>();
    /** What stands for the generated names of the common stack. */
    private static final Map<String, String> COMMON_NAMES = new HashMap<>();
    /** The multi-Region key of each stack that has a {@code {KEY}}: a key has one replica in a Region, deleted or not. */
    private static final Map<String, String> PRIMARY_KEYS = new HashMap<>();
    /** {@code cases.json} with the outputs of the common stack filled in. */
    private static String deployableCases;

    CloudFormationClient cloudFormation;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            // S3 objects, metric data points and log events are journaled, and their file changes only when the journal
            // is compacted, a minute after the store opened in a test. A run that takes longer than that would have the
            // compaction put everything written since the start into whichever case it falls in.
            return Map.of("floci.storage.mode", "persistent",
                    "floci.storage.services.resourceexplorer2.mode", "persistent", "floci.services.rds.mock", "true",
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
        Map<String, String> outputs = deployTheCommonStack();
        // A key or a subnet shows as the one it is, not as any: its id alone is no more than a generated value.
        outputs.forEach((output, id) -> {
            if (!id.contains(":") && !id.contains("\n") && !generated(id).equals(id)) {
                COMMON_NAMES.put(id, "<" + output + ">");
            }
        });
        deployableCases = filled("update-audit/cases.json", outputs);
        MAPPER.readTree(deployableCases).forEach(CloudFormationUpdateAuditTest::useItsAccountOnce);
    }

    /** Makes the default VPC and event bus of a case's own account and Region, which their first use makes. */
    private static void useItsAccountOnce(JsonNode one) {
        if (one.has("account") || one.has("region")) {
            try (Ec2Client ec2 = client(Ec2Client.builder(), one);
                    EventBridgeClient events = client(EventBridgeClient.builder(), one)) {
                ec2.describeVpcs();
                events.listEventBuses(request -> { });
            }
        }
    }

    /** The text of {@code file} with the {@code outputs} in the places of their names. */
    static String filled(String file, Map<String, String> outputs) throws IOException {
        String cases = Files.readString(RESOURCES.resolveSibling(file));
        for (Map.Entry<String, String> output : outputs.entrySet()) {
            String quoted = MAPPER.writeValueAsString(output.getValue());
            cases = cases.replace("@{" + output.getKey() + "}", quoted.substring(1, quoted.length() - 1));
        }
        return cases;
    }

    /** Makes what the cases share, and returns what the names in the cases stand for. */
    static Map<String, String> deployTheCommonStack() throws IOException {
        Map<String, String> outputs = new LinkedHashMap<>();
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            deployTheCommonStack(client).forEach(output -> outputs.put(output.outputKey(), output.outputValue()));
        }
        CertificateGenerator.GeneratedCertificate certificate = new CertificateGenerator()
                .generateSelfSignedCertificate("tags.example.com", List.of(), KeyAlgorithm.RSA_2048);
        outputs.put("CertificateBody", certificate.certificatePem());
        outputs.put("PrivateKey", certificate.privateKeyPem());
        outputs.put("Crl", EMPTY_CRL);
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1)) {
            for (String key : List.of("ca.pem", "a.zip", "dags/dag.py")) {
                s3.putObject(request -> request.bucket(outputs.get("BucketA")).key(key),
                        RequestBody.fromString(certificate.certificatePem()));
            }
        }
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1)) {
            // The first list makes the account's keys for the services of AWS.
            kms.listAliases();
        }
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1)) {
            // The first table of the account with either setting has the service's role made.
            for (String service : List.of("kinesisreplication", "contributorinsights")) {
                iam.createServiceLinkedRole(request -> request.awsServiceName(service + ".dynamodb.amazonaws.com"));
            }
        }
        try (OrganizationsClient organizations = AwsTestClients.create(OrganizationsClient.builder(), "test",
                Region.US_EAST_1)) {
            String root = organizations.listRoots(request -> { }).roots().getFirst().id();
            organizations.enablePolicyType(request -> request.rootId(root)
                    .policyType(PolicyType.SERVICE_CONTROL_POLICY));
        }
        return outputs;
    }

    private static List<Output> deployTheCommonStack(CloudFormationClient client) throws IOException {
        // Its repository also starts the image registry, which lists what earlier tests left in it, before a case.
        // Its permission set stores the account's Identity Center instance, which Floci makes when it is first used.
        // Its rule groups start Cortex where Docker is there, whose image takes longer to pull than a case waits.
        // Its schedule has the scheduler make the default group.
        String template = Files.readString(RESOURCES.resolve("common-stack.json"));
        client.createStack(request -> request.stackName("update-audit-common").templateBody(template));
        CfnStackWaits.awaitStatusWithin("update-audit-common", "CREATE_COMPLETE", Duration.ofMinutes(1));
        return CfnStackWaits.awaitStatus(client, "update-audit-common", "CREATE_COMPLETE").outputs();
    }

    @AfterAll
    static void forgetTheFiles() {
        FILES.clear();
        STAY_UNDER_WAY.clear();
        PRIMARY_KEYS.clear();
        COMMON_NAMES.clear();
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
        List<String> report = new ArrayList<>();
        JsonNode cases = MAPPER.readTree(deployableCases);
        List<String> own = casesOfPart(namesOf(cases), part);
        for (String name : own) {
            JsonNode one = cases.get(name);
            try (CloudFormationClient client = client(one)) {
                cloudFormation = client;
                compare(audit, name, one, "ab", one.get("a"), one.get("b"), report);
                if (!one.has("oneWay")) {
                    compare(audit, name, one, "ba", one.get("b"), one.get("a"), report);
                }
            }
        }
        List<Known> known = known(knownDifferences);
        assertEquals(List.of(), report.stream()
                        .filter(line -> allowed.stream().noneMatch(one -> one.covers(line)))
                        .filter(line -> known.stream().noneMatch(one -> one.covers(line))).toList(),
                message);
        assertEquals(List.of(), known.stream().filter(one -> own.contains(one.name()))
                        .filter(one -> report.stream().noneMatch(one::covers)).toList(),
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
        assertEquals(Files.readAllLines(RESOURCES.resolve("types-without-a-case.txt")).stream()
                        .map(line -> line.split("\t")[0]).collect(Collectors.toCollection(TreeSet::new)), types,
                "A new resource type needs a case in update-audit/cases.json; one that got a case leaves the list");
    }

    /** For the account and the Region of {@code one}, which each have one of some resources only. */
    static CloudFormationClient client(JsonNode one) {
        return client(CloudFormationClient.builder(), one);
    }

    private static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C client(B builder,
            JsonNode one) {
        return AwsTestClients.create(builder, one.path("account").asString(ACCOUNT),
                Region.of(one.path("region").asString("us-east-1")));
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
        if (one.has("single")) {
            CfnStackWaits.deleteStack(cloudFormation, created);
            between = stored();
        }
        CfnStackWaits.createStack(cloudFormation, updated, template(one, first, updated), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(cloudFormation, updated, template(one, second, updated), "UPDATE_COMPLETE");
        Map<String, List<Held>> has = held(between, stored(), updated);
        if (one.has("single")) {
            CfnStackWaits.deleteStack(cloudFormation, updated);
        }
        return differences(wanted, has);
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
            CfnStackWaits.awaitTerminal(cloudFormation, id);
        }
    }

    private static void compare(Audit audit, String name, JsonNode one, String direction, JsonNode first,
                                JsonNode second, List<String> report) throws IOException {
        List<String> differences = new ArrayList<>();
        try {
            differences.addAll(audit.differences(one, (name + direction).toLowerCase(), first, second));
        } catch (RuntimeException | AssertionError failure) {
            differences.add("not deployed\t" + failure);
        }
        for (String difference : new TreeSet<>(differences)) {
            String[] parts = difference.split("\t", 2);
            report.add(String.join("\t", name, direction, parts[0]) + "\n    " + parts[1]);
        }
    }

    static String template(JsonNode one, JsonNode properties, String stack) {
        ObjectNode template = MAPPER.createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        one.path("extra").properties().forEach(extra -> resources.set(extra.getKey(), extra.getValue()));
        ObjectNode resource = resources.putObject("R").put("Type", one.get("type").asString());
        if (one.has("dependsOn")) {
            resource.set("DependsOn", one.get("dependsOn"));
        }
        ObjectNode all = resource.putObject("Properties");
        one.path("fixed").properties().forEach(fixed -> all.set(fixed.getKey(), fixed.getValue()));
        properties.properties().forEach(property -> all.set(property.getKey(), property.getValue()));
        return withPrimaryKey(template.toString().replace("{S}", stack).replace("{N}", stack), stack);
    }

    /** {@code template} with a KMS key of the stack's own for {@code {KEY}}: a key has one replica a Region. */
    static String withPrimaryKey(String template, String stack) {
        return !template.contains("{KEY}") ? template
                : template.replace("{KEY}", PRIMARY_KEYS.computeIfAbsent(stack, ignored -> createPrimaryKey()));
    }

    private static String createPrimaryKey() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1)) {
            return kms.createKey(request -> request.multiRegion(true)).keyMetadata().arn();
        }
    }

    /** {@link #OTHER_FILES} but the ones where a resource of {@code type} is: one of a whole account, or its tags. */
    static String otherFiles(String type) {
        String own = type.startsWith("AWS::Config::") ? CONFIG_FILES
                : type.startsWith("AWS::ResourceExplorer2::") ? EXPLORER_FILES : "";
        return OTHER_FILES.pattern().replace(own, "");
    }

    /** Everything the services hold: "file key" to the record's JSON. */
    private Map<String, String> stored() throws IOException {
        return stored(OTHER_FILES);
    }

    /**
     * What the services hold in the files whose names {@code others} does not find. EMR attaches the scaling policy of
     * an instance group, and takes it down, after it has answered, and EC2 brings a fleet to what it was asked for
     * then: this waits for the groups and fleets that are not done, once for each, so that one that stays so is left
     * to the comparison.
     */
    Map<String, String> stored(Pattern others) throws IOException {
        Map<String, String> stored = storedNow(others);
        if (STAY_UNDER_WAY.containsAll(underWay(stored))) {
            return stored;
        }
        try {
            return await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20))
                    .until(() -> storedNow(others), now -> STAY_UNDER_WAY.containsAll(underWay(now)));
        } catch (ConditionTimeoutException stays) {
            stored = storedNow(others);
            STAY_UNDER_WAY.addAll(underWay(stored));
            return stored;
        }
    }

    /** The scaling of EMR instance groups and the EC2 fleets that their service still works on. */
    private static Set<String> underWay(Map<String, String> stored) {
        Set<String> underWay = halfScaled(stored);
        stored.forEach((key, value) -> {
            if (key.startsWith("ec2-fleets ") && Set.of("submitted", "modifying").contains(
                    MAPPER.readTree(value).path("state").path("fleetState").asString())) {
                underWay.add(key);
            }
        });
        return underWay;
    }

    /**
     * What EMR has not attached yet for the automatic scaling of its instance groups, or not taken down: a group with a
     * policy has a target and, for each rule, a policy and an alarm, which is the last to come. One without has none.
     */
    private static Set<String> halfScaled(Map<String, String> stored) {
        Set<String> wanted = new HashSet<>();
        Set<String> attached = new HashSet<>();
        stored.forEach((key, value) -> {
            if (key.startsWith("emr-clusters ")) {
                JsonNode cluster = MAPPER.readTree(value);
                if (!cluster.path("state").asString().startsWith("TERMINATED")) {
                    cluster.path("instanceGroups").valueStream().filter(group -> group.hasNonNull("autoScalingPolicy"))
                            .forEach(group -> wanted.addAll(scalingOf(cluster.get("id").asString(), group)));
                }
            } else if (key.startsWith("application-autoscaling-targets ") && key.contains("::instancegroup/")) {
                attached.add("target " + MAPPER.readTree(value).get("resourceId").asString());
            } else if (key.startsWith("application-autoscaling-policies ") && key.contains("::instancegroup/")) {
                JsonNode policy = MAPPER.readTree(value);
                attached.add("policy " + policy.get("resourceId").asString() + " "
                        + policy.get("policyName").asString());
            } else if (key.startsWith("cwalarms ") && key.endsWith("_EMR_Auto_Scaling")) {
                attached.add("alarm " + MAPPER.readTree(value).get("alarmName").asString());
            }
        });
        Set<String> half = new HashSet<>(wanted);
        half.addAll(attached);
        half.removeIf(one -> wanted.contains(one) && attached.contains(one));
        return half;
    }

    private static Set<String> scalingOf(String cluster, JsonNode group) {
        String id = group.get("id").asString();
        String resource = "instancegroup/" + cluster + "/" + id;
        Set<String> scaling = new HashSet<>(Set.of("target " + resource));
        MAPPER.readTree(group.get("autoScalingPolicy").asString()).get("Rules").valueStream()
                .map(rule -> rule.get("Name").asString()).forEach(rule -> {
                    scaling.add("policy " + resource + " " + rule);
                    scaling.add("alarm " + cluster + "-" + id + "-" + rule + "_EMR_Auto_Scaling");
                });
        return scaling;
    }

    private Map<String, String> storedNow(Pattern others) throws IOException {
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
        names.putAll(COMMON_NAMES);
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
        return held(before, after, value -> plain(value, stack, names));
    }

    /** The same with each value as {@code plain} gives it. */
    static Map<String, List<Held>> held(Map<String, String> before, Map<String, String> after,
                                        UnaryOperator<String> plain) {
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
        return generated(plain.replace(stack, "<S>"));
    }

    private static String generated(String text) {
        String plain = text;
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

    /** Whether {@code difference} is one more record of the file that {@code row} names, with its value if any. */
    static boolean adds(String difference, String row) {
        String record = ADDED + " one more record: [";
        int start = difference.indexOf(record);
        if (start < 0) {
            return false;
        }
        int added = row.indexOf(ADDED);
        String value = row.substring(added + ADDED.length()).strip();
        String values = ", " + difference.substring(start + record.length()).strip().replaceAll("]$", ", ");
        return value.isEmpty() || values.contains(", " + row.substring(0, added) + "." + value + ", ");
    }

    /**
     * Each difference as "path TAB text". The two most similar records of a file are taken for the same one: those with
     * the most in common, and of these the ones with the fewest fields besides.
     */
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
                        int more = a.inCommonWith(b) - one.inCommonWith(other);
                        if (more > 0 || more == 0 && a.size() + b.size() < one.size() + other.size()) {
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
