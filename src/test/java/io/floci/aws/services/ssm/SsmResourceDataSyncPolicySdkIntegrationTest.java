package io.floci.aws.services.ssm;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.InventoryItem;
import software.amazon.awssdk.services.ssm.model.ResourceDataSyncItem;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class SsmResourceDataSyncPolicySdkIntegrationTest {
    private static final String SYNC_NAME = "central-inventory";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount bucketOwner = new TestAccount();

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({
        "us-east-1,us-west-2,aws",
        "us-gov-west-1,us-gov-east-1,aws-us-gov"
    })
    void bucketPolicyControlsCrossAccountDeliveryAndRepairsRetryAutomatically(
            String sourceRegion, String bucketRegion, String partition) throws Exception {
        AccessKey source = account.user(IamTestPolicies.allow("\"*\"", "*"));
        AccessKey owner = bucketOwner.user(IamTestPolicies.allow("\"*\"", "*"));
        SsmClient ssm = account.client(SsmClient.builder(), Region.of(sourceRegion), credentials(source));
        SsmClient foreign = bucketOwner.client(SsmClient.builder(), Region.of(sourceRegion), credentials(owner));
        S3Client s3 = bucketOwner.client(S3Client.builder().forcePathStyle(true), Region.of(bucketRegion),
                credentials(owner));
        String bucket = "inventory-policy-" + UUID.randomUUID();
        String instance = "i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        String key = "reports/AWS:Application/accountid=" + account.id() + "/region=" + sourceRegion
                + "/resourcetype=ManagedInstanceInventory/" + instance + ".json";
        register(account.id(), sourceRegion, instance);
        register(bucketOwner.id(), sourceRegion, instance);
        s3.createBucket(request -> request.bucket(bucket).createBucketConfiguration(
                configuration -> configuration.locationConstraint(bucketRegion)));
        upload(ssm, instance, "source-report");
        upload(foreign, instance, "foreign-report");
        ssm.createResourceDataSync(request -> request.syncName(SYNC_NAME).s3Destination(destination ->
                destination.bucketName(bucket).region(bucketRegion).prefix("reports").syncFormat("JsonSerDe")));
        ResourceDataSyncItem denied = awaitState(ssm, "Failed", "s3:GetBucketAcl");
        assertNull(denied.lastSuccessfulSyncTime());
        assertTrue(s3.listObjectsV2(request -> request.bucket(bucket)).contents().isEmpty());

        String correct = policy(bucket, account.id(), sourceRegion, partition);
        String wrongSource = correct.replace("\"aws:SourceAccount\":\"" + account.id(),
                "\"aws:SourceAccount\":\"" + bucketOwner.id());
        s3.putBucketPolicy(request -> request.bucket(bucket).policy(wrongSource));
        awaitState(ssm, "Failed", "s3:PutObject");
        assertTrue(s3.listObjectsV2(request -> request.bucket(bucket)).contents().isEmpty());

        s3.putBucketPolicy(request -> request.bucket(bucket).policy(correct));
        ResourceDataSyncItem successful = awaitState(ssm, "Successful", "successfully");
        Instant lastSuccess = successful.lastSuccessfulSyncTime();
        assertNotNull(lastSuccess);
        String original = s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String();
        assertTrue(original.contains("source-report"));
        assertEquals(1, s3.listObjectsV2(request -> request.bucket(bucket)).contents().size(),
                "The bucket must not receive another account's report for the same instance ID.");
        String ownerId = s3.getBucketAcl(request -> request.bucket(bucket)).owner().id();
        assertTrue(s3.getObjectAcl(request -> request.bucket(bucket).key(key)).grants().stream()
                .anyMatch(grant -> ownerId.equals(grant.grantee().id())
                        && "FULL_CONTROL".equals(grant.permissionAsString())));

        String explicitDeny = correct.replace("\"Allow\",\"Action\":\"s3:PutObject\"",
                "\"Deny\",\"Action\":\"s3:PutObject\"");
        s3.putBucketPolicy(request -> request.bucket(bucket).policy(explicitDeny));
        upload(ssm, instance, "changed-report");
        ResourceDataSyncItem failedUpdate = awaitState(ssm, "Failed", "s3:PutObject");
        assertEquals(lastSuccess, failedUpdate.lastSuccessfulSyncTime());
        assertEquals(original, s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String());

        String wrongSignature = correct.replace("AWS4-HMAC-SHA256", "AWS");
        s3.putBucketPolicy(request -> request.bucket(bucket).policy(wrongSignature));
        ResourceDataSyncItem signatureDenied = awaitState(ssm, "Failed", "s3:GetBucketAcl");
        assertEquals(lastSuccess, signatureDenied.lastSuccessfulSyncTime());
        assertEquals(original, s3.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String());

        s3.putBucketPolicy(request -> request.bucket(bucket).policy(correct));
        awaitState(ssm, "Successful", "successfully");
        assertTrue(s3.getObjectAsBytes(request -> request.bucket(bucket).key(key))
                .asUtf8String().contains("changed-report"));
        ssm.deleteResourceDataSync(request -> request.syncName(SYNC_NAME));
        assertNotNull(s3.headObject(request -> request.bucket(bucket).key(key)).eTag());
    }

    /** S3 asks AWS KMS for the key of the bucket as Systems Manager, which the key's policy alone can let use it. */
    @Test
    void aBucketWithAKeyTakesReportsOnlyOnceTheKeysPolicyLetsSystemsManagerUseIt() {
        String region = "us-east-1";
        String bucket = "inventory-key-" + UUID.randomUUID();
        String instance = "i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        AccessKey administrator = account.user(IamTestPolicies.allow("\"*\"", "*"));
        SsmClient ssm = account.client(SsmClient.builder(), administrator);
        KmsClient kms = account.client(KmsClient.builder(), administrator);
        S3Client s3 = account.client(S3Client.builder().forcePathStyle(true), administrator);
        register(account.id(), region, instance);
        KeyMetadata key = kms.createKey(request -> request.description("inventory")).keyMetadata();
        s3.createBucket(request -> request.bucket(bucket));
        s3.putBucketPolicy(request -> request.bucket(bucket)
                .policy(policy(bucket, account.id(), region, "aws")));
        s3.putBucketEncryption(request -> request.bucket(bucket).serverSideEncryptionConfiguration(rules ->
                rules.rules(rule -> rule.applyServerSideEncryptionByDefault(byDefault ->
                        byDefault.sseAlgorithm("aws:kms").kmsMasterKeyID(key.arn())))));
        upload(ssm, instance, "report");
        ssm.createResourceDataSync(request -> request.syncName(SYNC_NAME).s3Destination(destination ->
                destination.bucketName(bucket).region(region).prefix("reports").syncFormat("JsonSerDe")));
        ResourceDataSyncItem refused = awaitState(ssm, "Failed", "kms:GenerateDataKey");
        assertTrue(refused.lastSyncStatusMessage().contains("ssm.amazonaws.com"), refused::toString);
        assertTrue(s3.listObjectsV2(request -> request.bucket(bucket)).contents().isEmpty());

        kms.putKeyPolicy(request -> request.keyId(key.keyId()).policyName("default")
                .policy(keyPolicy(account.id(), "111122223333")));
        awaitState(ssm, "Failed", "kms:GenerateDataKey");
        assertTrue(s3.listObjectsV2(request -> request.bucket(bucket)).contents().isEmpty());

        kms.putKeyPolicy(request -> request.keyId(key.keyId()).policyName("default")
                .policy(keyPolicy(account.id(), account.id())));
        awaitState(ssm, "Successful", "successfully");
        String object = s3.listObjectsV2(request -> request.bucket(bucket)).contents().getFirst().key();
        assertEquals(key.arn(), s3.headObject(request -> request.bucket(bucket).key(object)).ssekmsKeyId());
    }

    /** The policy of a key of {@code account} that lets Systems Manager use it for the syncs of {@code syncsOf}. */
    private static String keyPolicy(String account, String syncsOf) {
        return """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                 {"Effect":"Allow","Principal":{"Service":"ssm.amazonaws.com"},"Action":"kms:GenerateDataKey",
                  "Resource":"*","Condition":{"StringLike":{"aws:SourceAccount":"%2$s"},
                  "ArnLike":{"aws:SourceArn":"arn:aws:ssm:*:%2$s:resource-data-sync/*"}}}]}"""
                .formatted(account, syncsOf);
    }

    private static ResourceDataSyncItem awaitState(SsmClient client, String status, String message) {
        AtomicReference<ResourceDataSyncItem> observed = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ResourceDataSyncItem item = client.listResourceDataSync().resourceDataSyncItems().getFirst();
            assertEquals(status, item.lastStatusAsString(), item::toString);
            assertTrue(item.lastSyncStatusMessage().contains(message), item::toString);
            observed.set(item);
        });
        return observed.get();
    }

    private static String policy(String bucket, String account, String region, String partition) {
        return """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"s3:GetBucketAcl","Resource":"arn:%1$s:s3:::%2$s",
                  "Principal":{"Service":"ssm.amazonaws.com"}},
                 {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:%1$s:s3:::%2$s/reports/*/accountid=%3$s/*",
                  "Principal":{"Service":"ssm.amazonaws.com"},"Condition":{
                   "StringEquals":{"aws:SourceAccount":"%3$s","s3:x-amz-acl":"bucket-owner-full-control"},
                   "ArnLike":{"aws:SourceArn":"arn:%1$s:ssm:%4$s:%3$s:resource-data-sync/%5$s"},
                   "Null":{"aws:SecureTransport":"true","s3:TlsVersion":"true","aws:SourceIp":"true",
                           "aws:VpcSourceIp":"true"}}},
                 {"Effect":"Deny","Action":"s3:*","Resource":["arn:%1$s:s3:::%2$s","arn:%1$s:s3:::%2$s/*"],
                  "Principal":{"Service":"ssm.amazonaws.com"},
                  "Condition":{"StringNotEquals":{"s3:signatureversion":"AWS4-HMAC-SHA256"}}},
                 {"Effect":"Deny","Action":"s3:*","Resource":["arn:%1$s:s3:::%2$s","arn:%1$s:s3:::%2$s/*"],
                  "Principal":{"Service":"ssm.amazonaws.com"},
                  "Condition":{"Bool":{"aws:SecureTransport":"false"}}}]}"""
                .formatted(partition, bucket, account, region, SYNC_NAME);
    }

    private static AwsCredentials credentials(AccessKey key) {
        return AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
    }

    private static void upload(SsmClient client, String instance, String name) {
        client.putInventory(request -> request.instanceId(instance)
                .items(InventoryItem.builder().typeName("AWS:Application").schemaVersion("1.1")
                        .captureTime("2026-01-02T03:04:05Z").content(Map.of("Name", name)).build()));
    }

    private static void register(String account, String region, String instance) {
        // The agent's heartbeat, which under enforcement only the instance's own IMDS session may send.
        SsmCommandService commands = Arc.container().instance(SsmCommandService.class).get();
        RequestScopes.runAs(account, region, () -> commands.updateInstanceInformation(JsonNodeFactory.instance
                .objectNode().put("InstanceId", instance).put("AgentName", "amazon-ssm-agent")
                .put("PlatformType", "Linux").put("PlatformName", "Example Linux").put("AgentVersion", "3.3.0"),
                region));
    }
}
