package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectLockLegalHoldStatus;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.ObjectOwnership;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.model.StorageClass;
import software.amazon.awssdk.services.s3.model.Tag;

import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What reaches the destination buckets of a replication configuration, and what the objects then report. */
@QuarkusTest
class S3ReplicationCopyIntegrationTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String ON = "<DeleteMarkerReplication><Status>Enabled</Status></DeleteMarkerReplication>";
    private static final String OFF = "<DeleteMarkerReplication><Status>Disabled</Status></DeleteMarkerReplication>";
    private static final String ALL = "<Filter><Prefix></Prefix></Filter>";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service service;
    @Inject
    S3Replication replication;
    @Inject
    S3LifecycleSweeper sweeper;

    private final String source = EnforcementFixtures.uniqueName("repl-source");
    private final String target = EnforcementFixtures.uniqueName("repl-target");
    private S3Client s3;
    private S3Client europe;
    private S3Client other;

    @BeforeEach
    void setUp() {
        s3 = client(ACCOUNT, Region.US_EAST_1);
        europe = client(ACCOUNT, Region.EU_WEST_1);
        other = client(OTHER_ACCOUNT, Region.US_EAST_1);
        createBucket(s3, ACCOUNT, source);
    }

    @AfterEach
    void closeClients() {
        s3.close();
        europe.close();
        other.close();
    }

    @Test
    void aNewObjectIsCopiedToAnotherRegionWithEverythingItHas() {
        createBucket(europe, ACCOUNT, target);
        replicate(source, rule(1, ALL + OFF, target, "<StorageClass>STANDARD_IA</StorageClass>"));

        String version = s3.putObject(request -> request.bucket(source).key("docs/a b.txt").contentType("text/x-a")
                .cacheControl("no-store").metadata(Map.of("color", "blue")).tagging("team=red"),
                RequestBody.fromString("hello")).versionId();

        HeadObjectResponse written = settled(s3, source, "docs/a b.txt");
        assertEquals("COMPLETED", written.replicationStatusAsString());
        HeadObjectResponse replica = head(europe, target, "docs/a b.txt");
        assertEquals("REPLICA", replica.replicationStatusAsString());
        assertEquals(version, replica.versionId());
        assertEquals(written.eTag(), replica.eTag());
        assertEquals(written.lastModified(), replica.lastModified());
        assertEquals("text/x-a", replica.contentType());
        assertEquals("no-store", replica.cacheControl());
        assertEquals(Map.of("color", "blue"), replica.metadata());
        assertEquals(StorageClass.STANDARD_IA, replica.storageClass());
        assertEquals(Map.of("team", "red"), tags(europe, target, "docs/a b.txt"));
        assertEquals("hello", text(europe, target, "docs/a b.txt"));
        RestAssured.given().header("Authorization", auth(ACCOUNT, "eu-west-1", "s3"))
                .get("/" + target + "/docs/a b.txt").then().statusCode(200)
                .header("x-amz-replication-status", "REPLICA");
    }

    @Test
    void onlyAnObjectAnEnabledRuleMatchesIsReplicatedAndTheHighestPriorityWins() {
        createBucket(s3, ACCOUNT, target);
        put("old.txt", null);
        String tagged = "<Filter><And><Prefix>logs/</Prefix><Tag><Key>keep</Key><Value>yes</Value></Tag></And></Filter>";
        replicate(source, rule(1, "<Filter><Prefix>logs/</Prefix></Filter>" + OFF, target,
                        "<StorageClass>ONEZONE_IA</StorageClass>"),
                rule(2, tagged + OFF, target, "<StorageClass>STANDARD_IA</StorageClass>"),
                rule(3, ALL + OFF, target, "").replace("<Status>Enabled</Status><Priority>",
                        "<Status>Disabled</Status><Priority>"));

        put("logs/plain", null);
        put("logs/tagged", "keep=yes");
        put("other", "keep=yes");

        assertEquals("COMPLETED", settled(s3, source, "logs/plain").replicationStatusAsString());
        assertEquals("COMPLETED", settled(s3, source, "logs/tagged").replicationStatusAsString());
        assertEquals(StorageClass.ONEZONE_IA, head(s3, target, "logs/plain").storageClass());
        assertEquals(StorageClass.STANDARD_IA, head(s3, target, "logs/tagged").storageClass());
        for (String key : List.of("other", "old.txt")) {
            assertNull(head(s3, source, key).replicationStatusAsString(), key);
            assertThrows(NoSuchKeyException.class, () -> head(s3, target, key), key);
        }
    }

    @Test
    void deleteMarkersFollowTheRuleAndDeletedVersionsStay() {
        String without = target + "-without";
        createBucket(s3, ACCOUNT, target);
        createBucket(s3, ACCOUNT, without);
        replicate(source, rule(1, ALL + ON, target, ""), rule(2, ALL + OFF, without, ""));

        String version = put("a", null);
        // A version that is deleted before its copy is made is never copied.
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        String marker = s3.deleteObject(request -> request.bucket(source).key("a")).versionId();
        s3.deleteObject(request -> request.bucket(source).key("a").versionId(version));
        put("a", null);

        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals(List.of(marker), markers(s3, target));
        assertEquals(List.of(), markers(s3, without));
        assertEquals("a", s3.getObjectAsBytes(request -> request.bucket(target).key("a").versionId(version))
                .asUtf8String());

        // A rule without a filter is one of the first schema, which replicates delete markers unasked.
        replicate(source, rule(1, "<Prefix></Prefix>", without, "").replaceAll("<Priority>.*?</Priority>", ""));
        String second = s3.deleteObject(request -> request.bucket(source).key("a")).versionId();
        put("a", null);
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals(List.of(second), markers(s3, without));
    }

    @Test
    void bucketsThatReplicateToEachOtherDoNotReplicateReplicas() {
        String third = target + "-third";
        createBucket(s3, ACCOUNT, target);
        createBucket(s3, ACCOUNT, third);
        replicate(source, rule(1, ALL + ON, target, ""));
        replicate(target, rule(1, ALL + ON, source, ""), rule(2, ALL + ON, third, ""));

        put("a", null);
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        s3.putObject(request -> request.bucket(target).key("a"), RequestBody.fromString("from the target"));
        assertEquals("COMPLETED", settled(s3, target, "a").replicationStatusAsString());

        assertEquals("REPLICA", head(s3, source, "a").replicationStatusAsString());
        assertEquals("from the target", text(s3, source, "a"));
        assertEquals(1, s3.listObjectVersions(request -> request.bucket(third)).versions().size());
        assertEquals(2, s3.listObjectVersions(request -> request.bucket(source)).versions().size());
        assertEquals(2, s3.listObjectVersions(request -> request.bucket(target)).versions().size());
    }

    @Test
    void aReplicaInAnotherAccountBelongsToTheSourceObjectsOwnerUnlessTheRuleOverridesIt() {
        String overridden = target + "-overridden";
        for (String bucket : List.of(target, overridden)) {
            other.createBucket(request -> request.bucket(bucket).objectOwnership(ObjectOwnership.OBJECT_WRITER));
            cleanup.register(() -> EnforcementFixtures.removeBucket(RestAssured.port, auth(OTHER_ACCOUNT, "s3"),
                    bucket));
            EnforcementFixtures.enableVersioning(RestAssured.port, auth(OTHER_ACCOUNT, "s3"), bucket);
        }
        String account = "<Account>" + OTHER_ACCOUNT + "</Account>";
        replicate(source, rule(1, "<Filter><Prefix></Prefix></Filter>" + ON, target, account),
                rule(2, ALL + ON, overridden, account
                        + "<AccessControlTranslation><Owner>Destination</Owner></AccessControlTranslation>"));

        put("a", null);

        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals(AwsCanonicalUserId.forAccount(ACCOUNT), owner(target, "a"));
        assertEquals(AwsCanonicalUserId.forAccount(OTHER_ACCOUNT), owner(overridden, "a"));
        assertEquals("a", text(other, overridden, "a"));
    }

    @Test
    void anObjectUnderAKmsKeyIsReplicatedUnderTheRulesKeyWhereTheRuleSelectsIt() {
        createBucket(europe, ACCOUNT, target);
        String sourceKey = EnforcementFixtures.createKmsKeyNamed(RestAssured.port, auth(ACCOUNT, "kms"),
                "alias/" + source);
        String targetKey = EnforcementFixtures.createKmsKeyNamed(RestAssured.port,
                auth(ACCOUNT, "eu-west-1", "kms"), "alias/" + target);
        String kms = "<SourceSelectionCriteria><SseKmsEncryptedObjects><Status>Enabled</Status>"
                + "</SseKmsEncryptedObjects></SourceSelectionCriteria>";
        String key = "<EncryptionConfiguration><ReplicaKmsKeyID>" + targetKey
                + "</ReplicaKmsKeyID></EncryptionConfiguration>";
        replicate(source, rule(1, "<Filter><Prefix>kms/</Prefix></Filter>" + OFF + kms, target, key),
                rule(2, "<Filter><Prefix>plain/</Prefix></Filter>" + OFF, target, ""));

        for (String name : List.of("kms/a", "plain/a")) {
            s3.putObject(request -> request.bucket(source).key(name).serverSideEncryption(ServerSideEncryption.AWS_KMS)
                    .ssekmsKeyId(sourceKey).bucketKeyEnabled(true), RequestBody.fromString("secret"));
        }
        put("kms/b", null);

        assertEquals("COMPLETED", settled(s3, source, "kms/a").replicationStatusAsString());
        HeadObjectResponse replica = head(europe, target, "kms/a");
        assertEquals(targetKey, replica.ssekmsKeyId());
        assertEquals(true, replica.bucketKeyEnabled());
        assertEquals("secret", text(europe, target, "kms/a"));
        assertEquals("COMPLETED", settled(s3, source, "kms/b").replicationStatusAsString());
        assertEquals(ServerSideEncryption.AES256, head(europe, target, "kms/b").serverSideEncryption());
        assertNull(head(s3, source, "plain/a").replicationStatusAsString());
    }

    @Test
    void anObjectUnderAMultiRegionKeyIsReplicatedUnderTheRelatedKey() {
        createBucket(europe, ACCOUNT, target);
        String sourceKey;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            sourceKey = kms.createKey(request -> request.multiRegion(true)).keyMetadata().arn();
            kms.replicateKey(request -> request.keyId(sourceKey).replicaRegion("eu-west-1"));
        }
        replicate(source, rule(1, ALL + OFF + "<SourceSelectionCriteria><SseKmsEncryptedObjects><Status>Enabled"
                        + "</Status></SseKmsEncryptedObjects></SourceSelectionCriteria>", target,
                "<EncryptionConfiguration><UseSourceMultiRegionKey><Status>Enabled</Status></UseSourceMultiRegionKey>"
                        + "</EncryptionConfiguration>"));

        s3.putObject(request -> request.bucket(source).key("a").serverSideEncryption(ServerSideEncryption.AWS_KMS)
                .ssekmsKeyId(sourceKey), RequestBody.fromString("secret"));

        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals(sourceKey.replace("us-east-1", "eu-west-1"), head(europe, target, "a").ssekmsKeyId());
        assertEquals("secret", text(europe, target, "a"));
    }

    @Test
    void anObjectUnderACustomersKeyIsReplicatedUnderIt() throws Exception {
        createBucket(s3, ACCOUNT, target);
        for (String bucket : List.of(source, target)) {
            RestAssured.given().header("Authorization", auth(ACCOUNT, "s3")).contentType("application/xml").body("""
                    <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                    <SSEAlgorithm>AES256</SSEAlgorithm></ApplyServerSideEncryptionByDefault>
                    <BlockedEncryptionTypes><EncryptionType>NONE</EncryptionType></BlockedEncryptionTypes>
                    </Rule></ServerSideEncryptionConfiguration>""").put("/" + bucket + "?encryption")
                    .then().statusCode(200);
        }
        replicate(source, rule(1, ALL + OFF, target, ""));
        byte[] key = new byte[32];
        String encoded = Base64.getEncoder().encodeToString(key);
        String md5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(key));

        s3.putObject(request -> request.bucket(source).key("a").sseCustomerAlgorithm("AES256").sseCustomerKey(encoded)
                .sseCustomerKeyMD5(md5), RequestBody.fromString("secret"));

        String[] status = {"PENDING"};
        await(() -> {
            status[0] = s3.headObject(request -> request.bucket(source).key("a").sseCustomerAlgorithm("AES256")
                    .sseCustomerKey(encoded).sseCustomerKeyMD5(md5)).replicationStatusAsString();
            return !"PENDING".equals(status[0]);
        });
        assertEquals("COMPLETED", status[0]);
        assertEquals("secret", s3.getObjectAsBytes(request -> request.bucket(target).key("a")
                .sseCustomerAlgorithm("AES256").sseCustomerKey(encoded).sseCustomerKeyMD5(md5)).asUtf8String());
        assertThrows(S3Exception.class, () -> text(s3, target, "a"));
    }

    @Test
    void aMultipartObjectKeepsItsParts() {
        createBucket(s3, ACCOUNT, target);
        replicate(source, rule(1, ALL + OFF, target, ""));
        byte[] first = new byte[5 * 1024 * 1024];
        Arrays.fill(first, (byte) 'x');
        String upload = s3.createMultipartUpload(request -> request.bucket(source).key("big").tagging("a=b")).uploadId();
        List<CompletedPart> parts = List.of(part(upload, 1, first), part(upload, 2, new byte[] {1, 2, 3}));
        s3.completeMultipartUpload(request -> request.bucket(source).key("big").uploadId(upload)
                .multipartUpload(completed -> completed.parts(parts)));

        assertEquals("COMPLETED", settled(s3, source, "big").replicationStatusAsString());
        assertEquals(head(s3, source, "big").eTag(), head(s3, target, "big").eTag());
        assertEquals(Map.of("a", "b"), tags(s3, target, "big"));
        assertArrayEquals(new byte[] {1, 2, 3}, s3.getObjectAsBytes(request -> request.bucket(target).key("big")
                .partNumber(2)).asByteArray());
    }

    @Test
    void laterChangesToTagsAndObjectLockReachTheReplica() {
        s3.deleteBucket(request -> request.bucket(source));
        for (String bucket : List.of(source, target)) {
            s3.createBucket(request -> request.bucket(bucket).objectLockEnabledForBucket(true));
        }
        cleanup.register(() -> EnforcementFixtures.removeBucket(RestAssured.port, auth(ACCOUNT, "s3"), target));
        Instant until = Instant.now().plus(1, ChronoUnit.SECONDS).truncatedTo(ChronoUnit.SECONDS);
        replicate(source, rule(1, ALL + OFF, target, ""));
        s3.putObject(request -> request.bucket(source).key("a").objectLockMode("GOVERNANCE")
                .objectLockRetainUntilDate(until), RequestBody.fromString("a"));
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals(until, head(s3, target, "a").objectLockRetainUntilDate());

        s3.putObjectTagging(request -> request.bucket(source).key("a").tagging(tagging -> tagging.tagSet(
                Tag.builder().key("later").value("yes").build())));
        s3.putObjectLegalHold(request -> request.bucket(source).key("a")
                .legalHold(hold -> hold.status(ObjectLockLegalHoldStatus.ON)));
        s3.putObjectRetention(request -> request.bucket(source).key("a").retention(retention -> retention
                .mode(ObjectLockRetentionMode.GOVERNANCE).retainUntilDate(until.plusSeconds(1))));

        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        HeadObjectResponse replica = head(s3, target, "a");
        assertEquals("REPLICA", replica.replicationStatusAsString());
        assertEquals("ON", replica.objectLockLegalHoldStatusAsString());
        assertEquals(until.plusSeconds(1), replica.objectLockRetainUntilDate());
        assertEquals(Map.of("later", "yes"), tags(s3, target, "a"));

        s3.putObjectLegalHold(request -> request.bucket(source).key("a")
                .legalHold(hold -> hold.status(ObjectLockLegalHoldStatus.OFF)));
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals("OFF", head(s3, target, "a").objectLockLegalHoldStatusAsString());
        await(() -> Instant.now().isAfter(until.plusSeconds(1)));
    }

    @Test
    void anObjectThatCannotBeReplicatedFailsAndLifecycleLeavesIt() {
        createBucket(s3, ACCOUNT, target);
        replicate(source, rule(1, ALL + OFF, target, ""));
        s3.putBucketVersioning(request -> request.bucket(target)
                .versioningConfiguration(versioning -> versioning.status("Suspended")));
        RestAssured.given().header("Authorization", auth(ACCOUNT, "s3")).contentType("application/xml").body("""
                <LifecycleConfiguration><Rule><ID>past</ID><Status>Enabled</Status><Filter><Prefix></Prefix></Filter>
                <Expiration><Date>2020-01-01T00:00:00Z</Date></Expiration></Rule></LifecycleConfiguration>""")
                .put("/" + source + "?lifecycle").then().statusCode(200);

        put("a", null);

        assertEquals("FAILED", settled(s3, source, "a").replicationStatusAsString());
        assertThrows(NoSuchKeyException.class, () -> head(s3, target, "a"));
        sweeper.sweep();
        assertEquals("a", text(s3, source, "a"));

        s3.putBucketVersioning(request -> request.bucket(target)
                .versioningConfiguration(versioning -> versioning.status("Enabled")));
        put("a", null);
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        sweeper.sweep();
        assertThrows(NoSuchKeyException.class, () -> head(s3, source, "a"));
        assertEquals("a", text(s3, target, "a"));
    }

    @Test
    void aStartTakesUpWhatWasPending() {
        createBucket(s3, ACCOUNT, target);
        replicate(source, rule(1, ALL + OFF, target, ""));
        String first = put("a", null);
        String second = put("a", null);
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        for (String version : List.of(first, second)) {
            s3.deleteObject(request -> request.bucket(target).key("a").versionId(version));
        }
        S3OwnedBucket bucket = service.replicationDestination(new S3OwnedBucket(ACCOUNT, "us-east-1", null),
                new S3ReplicationConfiguration.Destination("arn:aws:s3:::" + source, null, null, false, null, false))
                .orElseThrow();
        service.setReplicationStatus(bucket, "a", first, S3Replication.PENDING);
        service.setReplicationStatus(bucket, "a", second, S3Replication.PENDING);

        replication.onStartup();

        await(() -> s3.listObjectVersions(request -> request.bucket(target)).versions().size() == 2);
        assertEquals("COMPLETED", settled(s3, source, "a").replicationStatusAsString());
        assertEquals(second, head(s3, target, "a").versionId());
    }

    private CompletedPart part(String upload, int number, byte[] body) {
        return CompletedPart.builder().partNumber(number).eTag(s3.uploadPart(request -> request.bucket(source)
                .key("big").uploadId(upload).partNumber(number), RequestBody.fromBytes(body)).eTag()).build();
    }

    private static S3Client client(String account, Region region) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, region);
    }

    private void createBucket(S3Client client, String account, String bucket) {
        String region = client.serviceClientConfiguration().region().id();
        client.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> EnforcementFixtures.removeBucket(RestAssured.port, auth(account, region, "s3"),
                bucket));
        EnforcementFixtures.enableVersioning(RestAssured.port, auth(account, region, "s3"), bucket);
    }

    private static String rule(int priority, String selection, String bucket, String destination) {
        return "<Rule><ID>rule-" + priority + "</ID><Status>Enabled</Status><Priority>" + priority + "</Priority>"
                + selection + "<Destination><Bucket>arn:aws:s3:::" + bucket + "</Bucket>" + destination
                + "</Destination></Rule>";
    }

    private static void replicate(String bucket, String... rules) {
        RestAssured.given().header("Authorization", auth(ACCOUNT, "s3")).contentType("application/xml")
                .body("<ReplicationConfiguration><Role>arn:aws:iam::" + ACCOUNT + ":role/replication</Role>"
                        + String.join("", rules) + "</ReplicationConfiguration>")
                .put("/" + bucket + "?replication").then().statusCode(200);
    }

    /** Puts an object whose body is its key and returns its version ID. */
    private String put(String key, String tagging) {
        PutObjectRequest.Builder request = PutObjectRequest.builder().bucket(source).key(key);
        if (tagging != null) {
            request.tagging(tagging);
        }
        return s3.putObject(request.build(), RequestBody.fromString(key)).versionId();
    }

    private static HeadObjectResponse head(S3Client client, String bucket, String key) {
        return client.headObject(request -> request.bucket(bucket).key(key));
    }

    private static HeadObjectResponse settled(S3Client client, String bucket, String key) {
        assertNotEquals(null, head(client, bucket, key).replicationStatusAsString());
        await(() -> !"PENDING".equals(head(client, bucket, key).replicationStatusAsString()));
        return head(client, bucket, key);
    }

    private static void await(BooleanSupplier done) {
        Instant deadline = Instant.now().plusSeconds(20);
        while (!done.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("Nothing changed in 20 seconds");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static String text(S3Client client, String bucket, String key) {
        return client.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String();
    }

    private static Map<String, String> tags(S3Client client, String bucket, String key) {
        return client.getObjectTagging(request -> request.bucket(bucket).key(key)).tagSet().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static List<String> markers(S3Client client, String bucket) {
        return client.listObjectVersions(request -> request.bucket(bucket)).deleteMarkers().stream()
                .map(DeleteMarkerEntry::versionId).toList();
    }

    private String owner(String bucket, String key) {
        return other.getObjectAcl(request -> request.bucket(bucket).key(key)).owner().id();
    }
}
