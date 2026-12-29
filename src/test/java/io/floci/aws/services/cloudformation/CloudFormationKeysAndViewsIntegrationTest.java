package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.codegurureviewer.CodeGuruReviewerService;
import io.floci.aws.services.codegurureviewer.model.RepositoryAssociation;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyService;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.resourceexplorer2.ResourceExplorer2Service;
import io.floci.aws.services.resourceexplorer2.model.Index;
import io.floci.aws.services.resourceexplorer2.model.IndexType;
import io.floci.aws.services.resourceexplorer2.model.View;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.QueryLoggingConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scheduling policies, payment keys, Resource Explorer's indexes and views, repository associations, serverless
 * snapshots, delegation sets, query logging and Dedicated Hosts that stacks make.
 */
@QuarkusTest
class CloudFormationKeysAndViewsIntegrationTest {

    private static final String ACCOUNT = "639485271606";
    private static final String REGION = Region.US_EAST_1.id();
    private static final String STEP = "\"Tags\": [{\"Key\": \"step\", \"Value\": \"%s\"}]";
    private static final String KEY = """
            "Exportable": true, "KeyAttributes": {"KeyUsage": "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
              "KeyClass": "SYMMETRIC_KEY", "KeyAlgorithm": "%s",
              "KeyModesOfUse": {"Encrypt": true, "Decrypt": true}}""";

    @Inject
    BatchService batch;
    @Inject
    PaymentCryptographyService keys;
    @Inject
    ResourceExplorer2Service explorer;
    @Inject
    CodeGuruReviewerService reviewer;
    @Inject
    RedshiftServerlessService serverless;
    @Inject
    Route53Service route53;
    @Inject
    Ec2Service ec2;

    private final String stack = "views-" + UUID.randomUUID().toString().substring(0, 8);

    @Test
    void aSchedulingPolicyFollowsTheTemplate() {
        String policy = """
                "Name": "%s", "FairsharePolicy": {"ShareDecaySeconds": %d, "ShareDistribution": [
                  {"ShareIdentifier": "red*", "WeightFactor": 0.5}]}, "Tags": {"step": "%s"}""";
        String arn = "arn:aws:batch:us-east-1:" + ACCOUNT + ":scheduling-policy/" + stack;
        follow("AWS::Batch::SchedulingPolicy", "Arn", policy.formatted(stack, 600, "one"),
                policy.formatted(stack, 900, "two"), true, (created, step) -> {
                    assertEquals(arn, output(created, "Ref"));
                    assertEquals(arn, output(created, "Att"));
                    JsonNode held = schedulingPolicies(arn).path(0);
                    assertEquals("one".equals(step) ? 600 : 900,
                            held.at("/fairsharePolicy/shareDecaySeconds").intValue());
                    assertEquals(Map.of("step", step), StackTags.others(callIn(() -> batch.listTagsForResource(arn))));
                });
        assertTrue(schedulingPolicies(arn).isEmpty());
    }

    private JsonNode schedulingPolicies(String arn) {
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.putArray("arns").add(arn);
        return callIn(() -> batch.describeSchedulingPolicies(request)).path("schedulingPolicies");
    }

    @Test
    void aPaymentKeyChangesWhereItIsAndKeepsWhatIsFixed() {
        String first = KEY.formatted("AES_128") + ", \"Enabled\": false, \"Policy\": \"" + policy("GetKey")
                + "\", \"ReplicationRegions\": [\"eu-west-1\", \"us-west-2\"], " + STEP.formatted("one");
        String second = KEY.formatted("AES_128") + ", \"Enabled\": true, \"ReplicationRegions\": [\"us-west-2\"], "
                + STEP.formatted("two");
        String[] made = new String[1];
        follow("AWS::PaymentCryptography::Key", "KeyState", first, second, false, (created, step) -> {
            String arn = output(created, "Ref");
            assertTrue(made[0] == null || made[0].equals(arn));
            made[0] = arn;
            assertEquals("CREATE_COMPLETE", output(created, "Att"));
            PaymentCryptographyKey key = callIn(() -> keys.findKey(REGION, arn));
            boolean one = "one".equals(step);
            assertEquals(!one, key.isEnabled());
            assertEquals(one ? Set.of("eu-west-1", "us-west-2") : Set.of("us-west-2"),
                    Set.copyOf(key.getReplicationRegions()));
            assertEquals(one ? policy("GetKey").replace("\\", "") : null, callIn(() -> keys.policyOf(key)));
            assertEquals(Map.of("step", step), StackTags.others(callIn(() -> keys.listTags(key))));
        });
        assertEquals("DELETE_PENDING", callIn(() -> keys.findKey(REGION, made[0])).getKeyState());
    }

    @Test
    void aPaymentKeysMaterialIsNotReplaced() {
        String type = "AWS::PaymentCryptography::Key";
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        stackOf(type, null, KEY.formatted("AES_128"), ""), "CREATE_COMPLETE");
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, null, KEY.formatted("AES_256"), ""),
                        "UPDATE_ROLLBACK_COMPLETE");
                String arn = output(created, "Ref");
                assertEquals("AES_128", callIn(() -> keys.findKey(REGION, arn)).getKeyAlgorithm());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static String policy(String action) {
        return ("{'Version':'2012-10-17','Statement':[{'Effect':'Allow','Principal':{'AWS':'arn:aws:iam::" + ACCOUNT
                + ":root'},'Action':'payment-cryptography:" + action + "','Resource':'*'}]}").replace("'", "\\\"");
    }

    @Test
    void anAliasOfAPaymentKeyMovesAndIsDetached() {
        String name = "alias/" + stack;
        String more = ", \"X\": {\"Type\": \"AWS::PaymentCryptography::Key\", \"Properties\": {"
                + KEY.formatted("AES_128") + "}}";
        String type = "AWS::PaymentCryptography::Alias";
        String named = "\"AliasName\": \"" + name + "\"";
        String pointing = named + ", \"KeyArn\": {\"Ref\": \"X\"}";
        try (CloudFormationClient cfn = cfn()) {
            try {
                assertEquals(name, output(CfnStackWaits.createStack(cfn, stack, stackOf(type, null, pointing, more),
                        "CREATE_COMPLETE"), "Ref"));
                String key = callIn(() -> keys.findAlias(REGION, name)).getKeyArn();
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, null, named, more + failingResourceAfter("Made")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(key, callIn(() -> keys.findAlias(REGION, name)).getKeyArn());
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, null, named, more), "UPDATE_COMPLETE");
                assertNull(callIn(() -> keys.findAlias(REGION, name)).getKeyArn());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
        assertNull(callIn(() -> keys.findAlias(REGION, name)));
    }

    @Test
    void anIndexTakesThePlaceOfTheOneFlociMadeAndNoOther() {
        String baseline = callIn(() -> explorer.getIndex(REGION)).arn();
        String index = "\"Type\": \"%s\", \"Tags\": {\"step\": \"%s\"}";
        follow("AWS::ResourceExplorer2::Index", "IndexState", index.formatted("LOCAL", "one"),
                index.formatted("AGGREGATOR", "two"), true, (created, step) -> {
                    Index held = callIn(() -> explorer.getIndex(REGION));
                    assertEquals(baseline, held.arn());
                    assertEquals(baseline, output(created, "Ref"));
                    assertEquals("ACTIVE", output(created, "Att"));
                    assertEquals("one".equals(step) ? IndexType.LOCAL : IndexType.AGGREGATOR, held.type());
                    assertEquals(Map.of("step", step), StackTags.others(held.tags()));
                });
        assertNotEquals(baseline, callIn(() -> explorer.getIndex(REGION)).arn());
    }

    /** Its Region can have another index by then, which stays with its views. */
    @Test
    void anIndexDeletedOutsideItsStackIsGoneForTheStack() {
        String region = Region.EU_WEST_3.id();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.EU_WEST_3)) {
            String arn = output(CfnStackWaits.createStack(cfn, stack, stackOf("AWS::ResourceExplorer2::Index", null,
                    "\"Type\": \"LOCAL\"", ""), "CREATE_COMPLETE"), "Ref");
            String[] later = RequestScopes.callAs(ACCOUNT, region, () -> {
                explorer.deleteIndex(arn);
                return new String[] {explorer.createIndex(region, Map.of()).arn(),
                        explorer.createView(region, stack, null, null, null, Map.of()).viewArn()};
            });

            CfnStackWaits.deleteStack(cfn, stack);

            RequestScopes.runAs(ACCOUNT, region, () -> {
                assertEquals(later[0], explorer.getIndex(region).arn());
                assertEquals(later[1], explorer.getView(later[1]).viewArn());
            });
        }
    }

    @Test
    void aViewFollowsTheTemplate() {
        String view = """
                "ViewName": "%s", "Filters": {"FilterString": "service:%s"}, "Tags": {"step": "%s"}""";
        String[] made = new String[1];
        follow("AWS::ResourceExplorer2::View", "ViewArn", view.formatted(stack, "s3", "one")
                        + ", \"IncludedProperties\": [{\"Name\": \"tags\"}]",
                view.formatted(stack, "sqs", "two"), true, (created, step) -> {
                    made[0] = output(created, "Ref");
                    assertEquals(made[0], output(created, "Att"));
                    View held = callIn(() -> explorer.getView(made[0]));
                    boolean one = "one".equals(step);
                    assertEquals("service:" + (one ? "s3" : "sqs"), held.filters().filterString());
                    assertEquals(one, held.includesTags());
                    assertEquals(Map.of("step", step), StackTags.others(held.tags()));
                });
        assertThrows(AwsException.class, () -> callIn(() -> explorer.getView(made[0])));
    }

    @Test
    void theDefaultViewIsPutBackByARollbackAndLeftOutByADelete() {
        String region = Region.EU_WEST_2.id();
        String[] views = RequestScopes.callAs(ACCOUNT, region, () -> {
            explorer.createIndex(region, Map.of());
            return Stream.of("a", "b", "c").map(name -> explorer.createView(region, name + "-" + stack, null,
                    null, null, Map.of()).viewArn()).toArray(String[]::new);
        });
        RequestScopes.runAs(ACCOUNT, region, () -> explorer.associateDefaultView(region, views[0]));
        String type = "AWS::ResourceExplorer2::DefaultViewAssociation";
        String view = "\"ViewArn\": \"%s\"";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.EU_WEST_2)) {
            CfnStackWaits.createStack(cfn, stack, stackOf(type, null, view.formatted(views[1]),
                    failingResourceAfter("Made")), "ROLLBACK_COMPLETE");
            assertEquals(views[0], defaultView(region));
            CfnStackWaits.deleteStack(cfn, stack);
            assertEquals(views[0], defaultView(region));
            String made = stack + "-2";
            try {
                assertEquals(ACCOUNT, output(CfnStackWaits.createStack(cfn, made,
                        stackOf(type, "AssociatedAwsPrincipal", view.formatted(views[1]), ""), "CREATE_COMPLETE"),
                        "Ref"));
                assertEquals(views[1], defaultView(region));
                CfnStackWaits.updateStack(cfn, made, stackOf(type, null, view.formatted(views[2]),
                        failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(views[1], defaultView(region));
                CfnStackWaits.updateStack(cfn, made, stackOf(type, null, view.formatted(views[2]), ""),
                        "UPDATE_COMPLETE");
                assertEquals(views[2], defaultView(region));
            } finally {
                CfnStackWaits.deleteStack(cfn, made);
            }
        }
        assertNull(defaultView(region));
    }

    private String defaultView(String region) {
        return RequestScopes.callAs(ACCOUNT, region, () -> explorer.getDefaultView(region));
    }

    @Test
    void aChangedRepositoryAssociationIsAnotherOne() {
        String association = "\"Name\": \"%s\", \"Type\": \"S3Bucket\", \"BucketName\": \"codeguru-reviewer-x\"";
        String[] made = new String[1];
        follow("AWS::CodeGuruReviewer::RepositoryAssociation", "AssociationArn", association.formatted("a-" + stack),
                association.formatted("b-" + stack) + ", " + STEP.formatted("two"), false, (created, step) -> {
                    String arn = output(created, "Ref");
                    assertEquals(arn, output(created, "Att"));
                    boolean one = "one".equals(step);
                    RepositoryAssociation held = callIn(() -> reviewer.describeRepositoryAssociation(arn, REGION));
                    assertEquals((one ? "a-" : "b-") + stack, held.getName());
                    assertEquals(one ? Map.of() : Map.of("step", "two"), held.getTags());
                    if (!one) {
                        assertThrows(AwsException.class,
                                () -> callIn(() -> reviewer.describeRepositoryAssociation(made[0], REGION)));
                    }
                    made[0] = arn;
                });
        assertThrows(AwsException.class,
                () -> callIn(() -> reviewer.describeRepositoryAssociation(made[0], REGION)));
    }

    @Test
    void aServerlessSnapshotKeepsItsPeriodUntilTheTemplateGivesAnother() {
        String namespace = "ns-" + stack;
        String more = ", \"Ns\": {\"Type\": \"AWS::RedshiftServerless::Namespace\", \"Properties\": {"
                + "\"NamespaceName\": \"" + namespace + "\"}}";
        String type = "AWS::RedshiftServerless::Snapshot";
        String owner = "Snapshot.NamespaceName";
        String fixed = "\"SnapshotName\": \"" + stack + "\", \"NamespaceName\": {\"Ref\": \"Ns\"}";
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, stackOf(type, owner, fixed, more),
                        "CREATE_COMPLETE");
                assertEquals(stack, output(created, "Ref"));
                assertEquals(namespace, output(created, "Att"));
                assertEquals(-1, retention());
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, owner, fixed + ", \"RetentionPeriod\": 5",
                        more + failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(-1, retention());
                CfnStackWaits.updateStack(cfn, stack,
                        stackOf(type, owner, fixed + ", \"RetentionPeriod\": 5", more), "UPDATE_COMPLETE");
                assertEquals(5, retention());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
        assertFalse(callIn(() -> serverless.findSnapshot(stack, REGION)).isPresent());
    }

    private int retention() {
        Integer days = callIn(() -> serverless.getSnapshot(stack, REGION)).getRetentionPeriod();
        return days == null ? -1 : days;
    }

    @Test
    void aZonesQueryLoggingIsReplacedAndPutBack() {
        String more = """
                , "Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {"Name": "%s.example.com"}},
                "Red": {"Type": "AWS::Logs::LogGroup"}, "Blue": {"Type": "AWS::Logs::LogGroup"},
                "Set": {"Type": "AWS::Route53::DelegationSet"}""".formatted(stack);
        String type = "AWS::Route53::QueryLoggingConfig";
        String logging = "\"HostedZoneId\": {\"Ref\": \"Zone\"}, \"CloudWatchLogsLogGroupArn\": "
                + "{\"Fn::GetAtt\": [\"%s\", \"Arn\"]}";
        String outputs = "\"Outputs\": {\"Set\": {\"Value\": {\"Fn::GetAtt\": [\"Set\", \"Id\"]}}, "
                + "\"Servers\": {\"Value\": {\"Fn::Join\": [\",\", {\"Fn::GetAtt\": [\"Set\", \"NameServers\"]}]}}, ";
        String set;
        QueryLoggingConfig last;
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        stackOf(type, "Id", logging.formatted("Red"), more).replace("\"Outputs\": {", outputs),
                        "CREATE_COMPLETE");
                set = output(created, "Set");
                String id = set;
                assertEquals(String.join(",", callIn(() -> route53.getReusableDelegationSet(id)).nameServers()),
                        output(created, "Servers"));
                QueryLoggingConfig first = logging(output(created, "Att"));
                assertEquals(first.getId(), AwsArnUtils.afterLastSlash(output(created, "Ref")));

                Stack undone = CfnStackWaits.updateStack(cfn, stack, stackOf(type, "Id", logging.formatted("Blue"),
                        more + failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(first.getId(), output(undone, "Att"));
                assertEquals(first.getCloudWatchLogsLogGroupArn(),
                        logging(first.getId()).getCloudWatchLogsLogGroupArn());

                Stack updated = CfnStackWaits.updateStack(cfn, stack,
                        stackOf(type, "Id", logging.formatted("Blue"), more), "UPDATE_COMPLETE");
                last = logging(output(updated, "Att"));
                assertNotEquals(first.getCloudWatchLogsLogGroupArn(), last.getCloudWatchLogsLogGroupArn());
                assertThrows(AwsException.class, () -> logging(first.getId()));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
        assertThrows(AwsException.class, () -> logging(last.getId()));
        assertThrows(AwsException.class, () -> callIn(() -> route53.getReusableDelegationSet(set)));
    }

    private QueryLoggingConfig logging(String id) {
        return callIn(() -> route53.getQueryLoggingConfig(id));
    }

    @Test
    void aDedicatedHostFollowsTheTemplate() {
        String host = """
                "AvailabilityZone": "us-east-1a", "InstanceType": "m5.large", "AutoPlacement": "%s", """ + " " + STEP;
        String[] made = new String[1];
        follow("AWS::EC2::Host", "HostId", host.formatted("on", "one"), host.formatted("off", "two"), false,
                (created, step) -> {
                    String id = output(created, "Ref");
                    assertTrue(made[0] == null || made[0].equals(id));
                    made[0] = id;
                    assertEquals(id, output(created, "Att"));
                    Host held = host(id);
                    assertEquals("one".equals(step) ? "on" : "off", held.getAutoPlacement());
                    assertEquals(1, callIn(() -> ec2.describeHosts(REGION, List.of(id),
                            Map.of("tag:step", List.of(step)))).size());
                });
        assertEquals("released", host(made[0]).getState());
    }

    private Host host(String id) {
        return callIn(() -> ec2.describeHosts(REGION, List.of(id), Map.of())).getFirst();
    }

    private interface Check {
        void check(Stack stack, String step);
    }

    /**
     * The step "one" after the create and after an update to {@code second} that fails, and "two" after one that
     * does not; with {@code alone} a second stack gets no resource like it, and leaves the first one's.
     */
    private void follow(String type, String attribute, String first, String second, boolean alone, Check check) {
        String other = stack + "-2";
        try (CloudFormationClient cfn = cfn()) {
            try {
                check.check(CfnStackWaits.createStack(cfn, stack, stackOf(type, attribute, first, ""),
                        "CREATE_COMPLETE"), "one");
                Stack undone = CfnStackWaits.updateStack(cfn, stack,
                        stackOf(type, attribute, second, failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                check.check(undone, "one");
                Stack updated = CfnStackWaits.updateStack(cfn, stack, stackOf(type, attribute, second, ""),
                        "UPDATE_COMPLETE");
                check.check(updated, "two");
                if (alone) {
                    CfnStackWaits.createStack(cfn, other, stackOf(type, attribute, first, ""), "ROLLBACK_COMPLETE");
                    CfnStackWaits.deleteStack(cfn, other);
                    check.check(updated, "two");
                }
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static String stackOf(String type, String attribute, String properties, String more) {
        String att = attribute == null ? ""
                : ", \"Att\": {\"Value\": {\"Fn::GetAtt\": [\"Made\", \"" + attribute + "\"]}}";
        return "{\"Resources\": {\"Made\": {\"Type\": \"" + type + "\", \"Properties\": {" + properties + "}}" + more
                + "}, \"Outputs\": {\"Ref\": {\"Value\": {\"Ref\": \"Made\"}}" + att + "}}";
    }

    private static <T> T callIn(Supplier<T> read) {
        return RequestScopes.callAs(ACCOUNT, REGION, read::get);
    }

    private static CloudFormationClient cfn() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }
}
