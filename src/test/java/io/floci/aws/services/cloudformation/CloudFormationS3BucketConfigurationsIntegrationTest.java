package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AnalyticsConfiguration;
import software.amazon.awssdk.services.s3.model.AnalyticsS3BucketDestination;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.IntelligentTieringConfiguration;
import software.amazon.awssdk.services.s3.model.InventoryConfiguration;
import software.amazon.awssdk.services.s3.model.InventoryS3BucketDestination;
import software.amazon.awssdk.services.s3.model.ReplicationRule;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The analytics, tiering, inventory, replication and ABAC settings a stack gives a bucket, as S3 answers them. */
@QuarkusTest
class CloudFormationS3BucketConfigurationsIntegrationTest {

    private static final String CONFIGURATIONS = """
            {"VersioningConfiguration": {"Status": "Enabled"},
             "AbacStatus": "Enabled",
             "AnalyticsConfigurations": [
               {"Id": "plain", "StorageClassAnalysis": {}},
               {"Id": "exported", "Prefix": "logs/", "TagFilters": [{"Key": "team", "Value": "blue"}],
                "StorageClassAnalysis": {"DataExport": {"OutputSchemaVersion": "V_1",
                  "Destination": {"BucketArn": "arn:aws:s3:::reports", "Format": "CSV", "Prefix": "a/",
                    "BucketAccountId": "111122223333"}}}}],
             "IntelligentTieringConfigurations": [
               {"Id": "archive", "Status": "Enabled", "Prefix": "old/",
                "Tierings": [{"AccessTier": "ARCHIVE_ACCESS", "Days": 90}]}],
             "InventoryConfigurations": [
               {"Id": "weekly", "Enabled": true, "IncludedObjectVersions": "Current", "ScheduleFrequency": "Weekly",
                "Prefix": "in/", "OptionalFields": ["Size", "ETag"],
                "Destination": {"BucketArn": "arn:aws:s3:::reports", "Format": "ORC",
                  "BucketAccountId": "111122223333"}}],
             "ReplicationConfiguration": {"Role": "arn:aws:iam::111122223333:role/replication", "Rules": [
               {"Id": "rule", "Priority": 1, "Status": "Enabled",
                "Filter": {"And": {"Prefix": "r/", "TagFilters": [{"Key": "env", "Value": "dev"}]}},
                "DeleteMarkerReplication": {"Status": "Disabled"},
                "SourceSelectionCriteria": {"SseKmsEncryptedObjects": {"Status": "Enabled"}},
                "Destination": {"Bucket": "arn:aws:s3:::replica", "StorageClass": "STANDARD_IA",
                  "EncryptionConfiguration": {"ReplicaKmsKeyID": "arn:aws:kms:us-east-1:111122223333:key/k"},
                  "ReplicationTime": {"Status": "Enabled", "Time": {"Minutes": 15}},
                  "Metrics": {"Status": "Enabled", "EventThreshold": {"Minutes": 15}}}}]}}
            """;

    private final String stack = "bucket-configurations-" + UUID.randomUUID();
    private final String bucket = "configurations-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private S3Client s3;

    @BeforeEach
    void clients() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try {
            if (cfn.describeStacks().stacks().stream().anyMatch(value -> stack.equals(value.stackName()))) {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        } finally {
            s3.close();
            cfn.close();
        }
    }

    @Test
    void declaredConfigurationsAreReturnedByS3() {
        createConfiguredBucket();

        assertEquals("Enabled", s3.getBucketAbac(request -> request.bucket(bucket)).abacStatus().statusAsString());
        assertEquals(List.of("exported", "plain"), analyticsIds());
        AnalyticsConfiguration exported = s3.getBucketAnalyticsConfiguration(
                request -> request.bucket(bucket).id("exported")).analyticsConfiguration();
        assertEquals("logs/", exported.filter().and().prefix());
        assertEquals("blue", exported.filter().and().tags().getFirst().value());
        AnalyticsS3BucketDestination report = exported.storageClassAnalysis().dataExport().destination()
                .s3BucketDestination();
        assertEquals("arn:aws:s3:::reports", report.bucket());
        assertEquals("a/", report.prefix());
        assertEquals("111122223333", report.bucketAccountId());

        IntelligentTieringConfiguration tiering = s3.getBucketIntelligentTieringConfiguration(
                request -> request.bucket(bucket).id("archive")).intelligentTieringConfiguration();
        assertEquals("old/", tiering.filter().prefix());
        assertEquals(90, tiering.tierings().getFirst().days());

        InventoryConfiguration inventory = s3.getBucketInventoryConfiguration(
                request -> request.bucket(bucket).id("weekly")).inventoryConfiguration();
        assertTrue(inventory.isEnabled());
        assertEquals("in/", inventory.filter().prefix());
        assertEquals("Weekly", inventory.schedule().frequencyAsString());
        assertEquals(List.of("Size", "ETag"), inventory.optionalFieldsAsStrings());
        InventoryS3BucketDestination destination = inventory.destination().s3BucketDestination();
        assertEquals("ORC", destination.formatAsString());
        assertEquals("111122223333", destination.accountId());

        ReplicationRule rule = replicationRule();
        assertEquals("rule", rule.id());
        assertEquals("r/", rule.filter().and().prefix());
        assertEquals("dev", rule.filter().and().tags().getFirst().value());
        assertEquals("Disabled", rule.deleteMarkerReplication().statusAsString());
        assertEquals("Enabled", rule.sourceSelectionCriteria().sseKmsEncryptedObjects().statusAsString());
        assertEquals("arn:aws:s3:::replica", rule.destination().bucket());
        assertEquals("STANDARD_IA", rule.destination().storageClassAsString());
        assertEquals("arn:aws:kms:us-east-1:111122223333:key/k",
                rule.destination().encryptionConfiguration().replicaKmsKeyID());
        assertEquals(15, rule.destination().replicationTime().time().minutes());
        assertEquals(15, rule.destination().metrics().eventThreshold().minutes());
    }

    @Test
    void anUpdateRemovesWhatItDropsAndKeepsAConfigurationAddedThroughS3() {
        createConfiguredBucket();
        s3.putBucketAnalyticsConfiguration(request -> request.bucket(bucket).id("external")
                .analyticsConfiguration(configuration -> configuration.id("external")
                        .storageClassAnalysis(analysis -> { })));

        CfnStackWaits.updateStack(cfn, stack, template("{}").toString(), "UPDATE_COMPLETE");

        assertEquals(List.of("external"), analyticsIds());
        assertTrue(s3.listBucketIntelligentTieringConfigurations(request -> request.bucket(bucket))
                .intelligentTieringConfigurationList().isEmpty());
        assertTrue(s3.listBucketInventoryConfigurations(request -> request.bucket(bucket))
                .inventoryConfigurationList().isEmpty());
        assertEquals("Disabled", s3.getBucketAbac(request -> request.bucket(bucket)).abacStatus().statusAsString());
        assertEquals("ReplicationConfigurationNotFoundError", assertThrows(S3Exception.class,
                this::replicationRule).awsErrorDetails().errorCode());
    }

    @Test
    void aFailedUpdatePutsTheConfigurationsBack() {
        createConfiguredBucket();

        ObjectNode failed = template("{}");
        ObjectNode secret = failed.withObject("/Resources").putObject("Failure");
        secret.put("Type", "AWS::SecretsManager::Secret").put("DependsOn", "Bucket");
        secret.putObject("Properties").put("SecretString", "explicit")
                .putObject("GenerateSecretString").put("PasswordLength", 32);
        CfnStackWaits.updateStack(cfn, stack, failed.toString(), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("exported", "plain"), analyticsIds());
        assertEquals("archive", s3.listBucketIntelligentTieringConfigurations(request -> request.bucket(bucket))
                .intelligentTieringConfigurationList().getFirst().id());
        assertEquals("weekly", s3.listBucketInventoryConfigurations(request -> request.bucket(bucket))
                .inventoryConfigurationList().getFirst().id());
        assertEquals("rule", replicationRule().id());
        assertEquals("Enabled", s3.getBucketAbac(request -> request.bucket(bucket)).abacStatus().statusAsString());
    }

    @Test
    void aConfigurationS3RefusesFailsTheBucketAndLeavesNothingBehind() {
        CfnStackWaits.createStack(cfn, stack, template("""
                {"InventoryConfigurations": [{"Id": "weekly"}]}
                """).toString(), "ROLLBACK_COMPLETE");

        assertTrue(s3.listBuckets().buckets().isEmpty(), "Creation rollback must remove the bucket");
    }

    private void createConfiguredBucket() {
        s3.createBucket(request -> request.bucket("replica"));
        s3.putBucketVersioning(request -> request.bucket("replica")
                .versioningConfiguration(versioning -> versioning.status(BucketVersioningStatus.ENABLED)));
        CfnStackWaits.createStack(cfn, stack, template(CONFIGURATIONS).toString(), "CREATE_COMPLETE");
    }

    private List<String> analyticsIds() {
        return s3.listBucketAnalyticsConfigurations(request -> request.bucket(bucket)).analyticsConfigurationList()
                .stream().map(AnalyticsConfiguration::id).sorted().toList();
    }

    private ReplicationRule replicationRule() {
        return s3.getBucketReplication(request -> request.bucket(bucket)).replicationConfiguration().rules()
                .getFirst();
    }

    private ObjectNode template(String properties) {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode resource = template.putObject("Resources").putObject("Bucket").put("Type", "AWS::S3::Bucket");
        resource.set("Properties", JacksonConfig.jsonMapper().readTree(properties));
        ((ObjectNode) resource.get("Properties")).put("BucketName", bucket);
        return template;
    }
}
