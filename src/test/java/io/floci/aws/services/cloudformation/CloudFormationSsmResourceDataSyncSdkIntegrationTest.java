package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.provisioners.SsmResourceDataSyncAdmissionTimeline;
import io.floci.aws.services.cloudformation.provisioners.SsmResourceDataSyncCfnProvisioner;
import io.floci.aws.services.ssm.SsmResourceDataSyncService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.floci.aws.testing.TestTime;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.InventoryItem;
import software.amazon.awssdk.services.ssm.model.ResourceDataSyncItem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSsmResourceDataSyncSdkIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /** Marks the one test that keeps the provisioner's real two-second admission pause. */
    private static final String REAL_ADMISSION_PAUSE = "real-admission-pause";

    @Inject
    SsmResourceDataSyncService syncs;

    private final TestTime time = TestTime.create();
    private final String account = TestAccounts.randomId();
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sync", account);
    /** The name of the stack's sync. */
    private final String name = stack.name();
    private final String bucket = "inventory-" + name;
    private final String instance = "i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
    private final ObjectNode template = (ObjectNode) JSON.readTree("""
            {"Resources": {"Sync": {"Type": "AWS::SSM::ResourceDataSync", "Properties": {
               "SyncName": {"Ref": "AWS::StackName"}, "BucketName": "%s", "BucketRegion": {"Ref": "AWS::Region"},
               "BucketPrefix": "reports", "SyncFormat": "JsonSerDe"}}},
             "Outputs": {"SyncRef": {"Value": {"Ref": "Sync"}}}}""".formatted(bucket));
    private final ObjectNode resources = template.withObject("/Resources");
    private final ObjectNode properties = resources.withObject("/Sync/Properties");
    private String region;

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /**
     * The provider's admission pauses (two seconds, then ten-second retries) pass on this test's
     * timeline, so no stack operation here is held for real seconds. The pause schedule itself is
     * covered by SsmResourceDataSyncCfnProvisionerTest; the tagged test keeps the real pause and the
     * real sync worker.
     */
    @BeforeEach
    void putAdmissionPausesOnTheTimeline(TestInfo test) {
        if (!test.getTags().contains(REAL_ADMISSION_PAUSE)) {
            QuarkusMock.installMockForType(SsmResourceDataSyncAdmissionTimeline.provisioner(syncs, time),
                    SsmResourceDataSyncCfnProvisioner.class);
        }
    }

    @ParameterizedTest
    @CsvSource({"us-east-1, false", "us-east-1, true", "us-gov-west-1, false", "us-gov-west-1, true"})
    void stackOwnsSyncAndExportsUploadedInventory(String region, boolean nested) {
        in(region);
        if (nested) {
            nestDestination();
        }
        stack.create(template.toString());
        assertEquals(TestTime.DEFAULT_START.plusSeconds(2), time.now(),
                "admission starts with one two-second callback");
        assertEquals(name, stack.output("SyncRef"),
                "Ref must name the real SSM sync, not a CloudFormation placeholder");
        assertEquals(name, stack.resources(name).get("Sync"));
        ResourceDataSyncItem sync = sync(name);
        assertEquals("SyncToDestination", sync.syncType());
        assertEquals(bucket, sync.s3Destination().bucketName());
        assertEquals(region, sync.s3Destination().region());
        assertEquals("reports", sync.s3Destination().prefix());
        assertEquals("JsonSerDe", sync.s3Destination().syncFormatAsString());
        try (SsmClient foreign = AwsTestClients.create(SsmClient.builder(), TestAccounts.randomId(), Region.of(region));
             SsmClient otherRegion = AwsTestClients.create(SsmClient.builder(), account, Region.US_WEST_2)) {
            assertEquals(List.of(), foreign.listResourceDataSync().resourceDataSyncItems());
            assertEquals(List.of(), otherRegion.listResourceDataSync().resourceDataSyncItems());
        }
        upload("first");
        awaitExport("reports", "first");
        // The worker writes the export before it records the cycle's outcome.
        assertNotNull(await("the exporting cycle records its success").atMost(Duration.ofSeconds(10))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> sync(name).lastSuccessfulSyncTime(), Objects::nonNull));

        stack.delete();
        assertEquals(List.of(), syncNames());
        String retained = body("reports");
        upload("second");
        createOutside("observer", "observer");
        awaitExport("observer", "second");
        assertEquals(retained, body("reports"),
                "A worker cycle after stack deletion must preserve the old export without refreshing it");
        remove("observer");
    }

    @Test
    void destinationChangeWithTheSameNameFailsWithoutChangingTheExistingSync() {
        in("us-east-1");
        stack.create(template.toString());
        ResourceDataSyncItem before = sync(name);
        properties.put("BucketPrefix", "changed");
        assertReplacementPreview();
        update("UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(name), syncNames());
        assertUnchanged(before);
        assertFailedFor("custom-named");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void renamedReplacementHonorsRetentionAndNewDestination(boolean retain) {
        in("us-east-1");
        if (retain) {
            resources.withObject("/Sync").put("UpdateReplacePolicy", "Retain");
        }
        stack.create(template.toString());
        String next = name + "-next";
        properties.put("SyncName", next).put("BucketPrefix", "next");
        assertReplacementPreview();
        update("UPDATE_COMPLETE");
        assertEquals(next, stack.output("SyncRef"));
        assertEquals("next", sync(next).s3Destination().prefix());
        assertEquals(retain, syncNames().contains(name));
        upload("replacement");
        awaitExport("next", "replacement");
        stack.delete();
        assertEquals(retain ? List.of(name) : List.of(), syncNames());
        if (retain) {
            remove(name);
        }
    }

    @Test
    void laterFailureRestoresThePreviousSyncAndAllowsTheReplacementToBeRetried() {
        in("us-east-1");
        stack.create(template.toString());
        ResourceDataSyncItem before = sync(name);
        String next = name + "-next";
        properties.put("SyncName", next).put("BucketPrefix", "next");
        resources.set("Collision", resources.withObject("/Sync").deepCopy().put("DependsOn", "Sync"));
        update("UPDATE_ROLLBACK_COMPLETE");
        assertEquals(name, stack.output("SyncRef"));
        assertEquals(List.of(name), syncNames());
        assertUnchanged(before);
        resources.remove("Collision");
        update("UPDATE_COMPLETE");
        assertEquals(next, stack.output("SyncRef"));
        assertEquals(List.of(next), syncNames());
    }

    @Test
    void duplicateNameDoesNotAdoptOrDeleteAConfigurationOutsideTheStack() {
        in("us-east-1");
        createOutside(name, "outside");
        ResourceDataSyncItem before = sync(name);
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        stack.delete();
        assertUnchanged(before);
        remove(name);
    }

    @Test
    @Tag(REAL_ADMISSION_PAUSE)
    void aFailedAsynchronousDestinationFailsAdmissionAndRemovesItsSync() {
        in("us-east-1");
        properties.put("BucketRegion", "us-west-2");
        assertCreateFailsFor("did not stabilize", "specified Region");
        assertTrue(s3().listObjectsV2(request -> request.bucket(bucket)).contents().isEmpty());
    }

    @Test
    void ambiguousDestinationFailsWithoutCreatingASync() {
        in("us-east-1");
        properties.putObject("S3Destination").put("BucketName", bucket).put("BucketRegion", region)
                .put("SyncFormat", "JsonSerDe");
        assertCreateFailsFor("Two configurations");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void encryptionCannotBeSilentlyDroppedFromEitherDestinationForm(boolean nested) {
        in("us-east-1");
        ObjectNode destination = nested ? nestDestination() : properties;
        destination.put("KMSKeyArn", "arn:aws:kms:us-east-1:" + account + ":key/" + UUID.randomUUID());
        assertCreateFailsFor("KMS-encrypted");
    }

    @Test
    void explorerCannotBecomeAnInventoryDestination() {
        in("us-east-1");
        properties.remove(List.of("BucketName", "BucketRegion", "BucketPrefix", "SyncFormat"));
        properties.put("SyncType", "SyncFromSource").putObject("SyncSource").put("SourceType", "AwsRegions")
                .put("IncludeFutureRegions", true).putArray("SourceRegions").add(region);
        assertCreateFailsFor("Explorer");
    }

    @Test
    void reportingConditionCreatesAndRemovesTheBackingSync() {
        in("us-east-1");
        template.set("Parameters", JSON.readTree("""
                {"Enabled": {"Type": "String", "Default": "false"}}"""));
        template.set("Conditions", JSON.readTree("""
                {"Reporting": {"Fn::Equals": [{"Ref": "Enabled"}, "true"]}}"""));
        resources.withObject("/Sync").put("Condition", "Reporting");
        template.withObject("/Outputs/SyncRef").put("Condition", "Reporting");
        assertTrue(stack.create(template.toString()).outputs().isEmpty());
        assertEquals(List.of(), syncNames());
        stack.update(template.toString(), "Enabled", "true", "UPDATE_COMPLETE");
        assertEquals(name, stack.output("SyncRef"));
        upload("conditional");
        awaitExport("reports", "conditional");
        assertTrue(stack.update(template.toString(), "Enabled", "false", "UPDATE_COMPLETE").outputs().isEmpty());
        assertEquals(List.of(), syncNames());
        assertTrue(body("reports").contains("conditional"));
    }

    /** Has the stack, its bucket and the managed node whose inventory is exported in {@code region}. */
    private void in(String region) {
        this.region = region;
        stack.in(Region.of(region));
        s3().createBucket(request -> {
            request.bucket(bucket);
            if (!"us-east-1".equals(region)) {
                request.createBucketConfiguration(configuration -> configuration.locationConstraint(region));
            }
        });
        given().header("X-Amz-Target", "AmazonSSM.UpdateInstanceInformation")
                .header("Authorization", EnforcementFixtures.auth(account, region, "ssm"))
                .contentType("application/x-amz-json-1.1")
                .body(Map.of("InstanceId", instance, "AgentName", "amazon-ssm-agent",
                        "PlatformType", "Linux", "PlatformName", "Example Linux", "AgentVersion", "3.3.0"))
                .post("/").then().statusCode(200);
    }

    private S3Client s3() {
        return stack.client(S3Client.builder().forcePathStyle(true));
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }

    /** Gives the sync its destination in {@code S3Destination}, the newer form, and returns that. */
    private ObjectNode nestDestination() {
        ObjectNode destination = JSON.createObjectNode();
        for (String field : List.of("BucketName", "BucketRegion", "BucketPrefix", "SyncFormat")) {
            destination.set(field, properties.remove(field));
        }
        properties.put("SyncType", "SyncToDestination").set("S3Destination", destination);
        return destination;
    }

    private void update(String expected) {
        stack.update(template.toString(), expected);
    }

    private void assertReplacementPreview() {
        assertEquals("True", stack.preview(template.toString(), "Sync").replacementAsString());
    }

    private void assertCreateFailsFor(String... reasons) {
        stack.create(template.toString(), "ROLLBACK_COMPLETE");
        assertEquals(List.of(), syncNames());
        assertFailedFor(reasons);
    }

    private void assertFailedFor(String... reasons) {
        String failure = CfnStackWaits.failedResourceReason(name, EnforcementFixtures.auth(account, "cloudformation"));
        for (String reason : reasons) {
            assertThat(failure, containsString(reason));
        }
    }

    private void createOutside(String syncName, String prefix) {
        ssm().createResourceDataSync(request -> request.syncName(syncName).s3Destination(destination -> destination
                .bucketName(bucket).region(region).prefix(prefix).syncFormat("JsonSerDe")));
    }

    /** Deletes a sync the stack does not own, whose worker would go on after the test. */
    private void remove(String syncName) {
        ssm().deleteResourceDataSync(request -> request.syncName(syncName));
    }

    private List<String> syncNames() {
        return ssm().listResourceDataSync().resourceDataSyncItems().stream().map(ResourceDataSyncItem::syncName)
                .toList();
    }

    private ResourceDataSyncItem sync(String syncName) {
        return ssm().listResourceDataSync().resourceDataSyncItems().stream()
                .filter(value -> syncName.equals(value.syncName())).findFirst().orElseThrow();
    }

    /** Asserts that the sync is the one {@code before} describes, with its destination. */
    private void assertUnchanged(ResourceDataSyncItem before) {
        ResourceDataSyncItem after = sync(before.syncName());
        assertEquals(before.syncCreatedTime(), after.syncCreatedTime());
        assertEquals(before.s3Destination(), after.s3Destination());
    }

    private void upload(String value) {
        ssm().putInventory(request -> request.instanceId(instance)
                .items(InventoryItem.builder().typeName("AWS:Application").schemaVersion("1.1")
                        .captureTime("2026-01-02T03:04:05Z").contentHash(value)
                        .content(Map.of("Name", value)).build()));
    }

    private String body(String prefix) {
        String key = prefix + "/AWS:Application/accountid=" + account + "/region=" + region
                + "/resourcetype=ManagedInstanceInventory/" + instance + ".json";
        return s3().getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String();
    }

    private void awaitExport(String prefix, String value) {
        await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .ignoreExceptions().untilAsserted(() -> {
                    JsonNode row = JSON.readTree(body(prefix));
                    assertEquals(value, row.path("Name").asString());
                    assertEquals(instance, row.path("resourceId").asString());
                });
    }
}
