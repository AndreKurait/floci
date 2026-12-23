package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.model.Tag;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** S3 replicates as the role of the configuration, so what the role may not do is not replicated. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3ReplicationRoleIamIntegrationTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    /** The minimum policy of "Setting up permissions for live replication". */
    private static final List<String> NEEDED = List.of("s3:GetReplicationConfiguration", "s3:ListBucket",
            "s3:GetObjectVersionForReplication", "s3:GetObjectVersionAcl", "s3:GetObjectVersionTagging",
            "s3:ReplicateObject", "s3:ReplicateDelete", "s3:ReplicateTags");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String source = EnforcementFixtures.uniqueName("repl-iam-source");
    private final String target = EnforcementFixtures.uniqueName("repl-iam-target");
    private S3Client s3;
    private S3Client other;

    @BeforeEach
    void setUp() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        other = AwsTestClients.create(S3Client.builder().forcePathStyle(true), OTHER_ACCOUNT, Region.US_EAST_1);
        EnforcementFixtures.createVersionedBucket(cleanup, RestAssured.port, auth(ACCOUNT, "s3"), source);
    }

    @AfterEach
    void closeClients() {
        s3.close();
        other.close();
    }

    @Test
    void aRoleWithTheNeededPermissionsReplicatesObjectsTagsAndDeleteMarkers() {
        createTarget(ACCOUNT);
        replicate(role("s3.amazonaws.com", NEEDED), "");

        assertEquals("COMPLETED", put("a"));
        s3.deleteObject(request -> request.bucket(source).key("a"));
        assertEquals("COMPLETED", put("a"));

        assertEquals(List.of("yes"), tags());
        assertEquals(1, s3.listObjectVersions(request -> request.bucket(target)).deleteMarkers().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:GetReplicationConfiguration", "s3:ListBucket", "s3:GetObjectVersionForReplication",
            "s3:GetObjectVersionAcl", "s3:ReplicateObject"})
    void aRoleWithoutANeededPermissionReplicatesNothing(String missing) {
        createTarget(ACCOUNT);
        replicate(role("s3.amazonaws.com", without(missing)), "");

        assertEquals("FAILED", put("a"));
        assertThrows(NoSuchKeyException.class, () -> s3.headObject(request -> request.bucket(target).key("a")));
    }

    @Test
    void aRoleThatMayNotReadTheTagsReplicatesTheObjectWithoutThem() {
        createTarget(ACCOUNT);
        replicate(role("s3.amazonaws.com", without("s3:GetObjectVersionTagging")), "");

        assertEquals("COMPLETED", put("a"));
        assertEquals(List.of(), tags());
    }

    @Test
    void aRoleThatMayNotReplicateDeletesLeavesTheObjectCurrent() {
        createTarget(ACCOUNT);
        replicate(role("s3.amazonaws.com", without("s3:ReplicateDelete")), "");

        assertEquals("COMPLETED", put("a"));
        s3.deleteObject(request -> request.bucket(source).key("a"));
        assertEquals("COMPLETED", put("a"));

        assertEquals(0, s3.listObjectVersions(request -> request.bucket(target)).deleteMarkers().size());
    }

    @Test
    void aRoleThatDoesNotTrustS3ReplicatesNothing() {
        createTarget(ACCOUNT);
        replicate(role("lambda.amazonaws.com", NEEDED), "");
        assertEquals("FAILED", put("a"));
    }

    @Test
    void aBucketOfAnotherAccountTakesReplicasWhereItsPolicyAllowsTheRole() {
        createTarget(OTHER_ACCOUNT);
        String role = role("s3.amazonaws.com", NEEDED);
        replicate(role, "<Account>" + OTHER_ACCOUNT + "</Account>");
        assertEquals("FAILED", put("a"));

        other.putBucketPolicy(request -> request.bucket(target).policy(policyOf("""
                {"Effect": "Allow", "Principal": {"AWS": "%s"}, "Action": ["s3:ReplicateObject", "s3:ReplicateDelete"],
                 "Resource": "arn:aws:s3:::%s/*"}""".formatted(role, target))));

        assertEquals("COMPLETED", put("a"));
        assertEquals("a", other.getObjectAsBytes(request -> request.bucket(target).key("a")).asUtf8String());
    }

    @Test
    void anObjectUnderAKmsKeyNeedsBothKeys() {
        createTarget(ACCOUNT);
        String sourceKey = EnforcementFixtures.createKmsKeyNamed(RestAssured.port, auth(ACCOUNT, "kms"),
                "alias/" + source);
        String targetKey = EnforcementFixtures.createKmsKeyNamed(RestAssured.port, auth(ACCOUNT, "kms"),
                "alias/" + target);
        String destination = "<EncryptionConfiguration><ReplicaKmsKeyID>" + targetKey
                + "</ReplicaKmsKeyID></EncryptionConfiguration>";
        String decrypt = statement("Allow", "kms:Decrypt", sourceKey);
        String encrypt = statement("Allow", "kms:Encrypt", targetKey);

        for (List<String> grants : List.of(List.<String>of(), List.of(decrypt), List.of(encrypt))) {
            replicate(role("s3.amazonaws.com", NEEDED, grants), destination);
            assertEquals("FAILED", putUnder(sourceKey), grants.toString());
        }
        replicate(role("s3.amazonaws.com", NEEDED, List.of(decrypt, encrypt)), destination);
        assertEquals("COMPLETED", putUnder(sourceKey));
        assertEquals("a", s3.getObjectAsBytes(request -> request.bucket(target).key("a")).asUtf8String());

        // s3:GetObjectVersion stands in for s3:GetObjectVersionForReplication, but not for an object under a KMS key.
        List<String> withRead = new ArrayList<>(without("s3:GetObjectVersionForReplication"));
        withRead.add("s3:GetObjectVersion");
        replicate(role("s3.amazonaws.com", withRead, List.of(decrypt, encrypt)), destination);
        assertEquals("FAILED", putUnder(sourceKey));
        assertEquals("COMPLETED", put("a"));
    }

    private void createTarget(String account) {
        EnforcementFixtures.createVersionedBucket(cleanup, RestAssured.port, auth(account, "s3"), target);
    }

    private static List<String> without(String action) {
        return NEEDED.stream().filter(needed -> !needed.equals(action)).toList();
    }

    private String role(String service, List<String> actions) {
        return role(service, actions, List.of());
    }

    /** A role {@code service} may assume, with each action allowed on the buckets and their objects. */
    private String role(String service, List<String> actions, List<String> statements) {
        String allowed = actions.stream().map(action -> "\"" + action + "\"").collect(Collectors.joining(","));
        List<String> all = new ArrayList<>(statements);
        all.add("""
                {"Effect": "Allow", "Action": [%s], "Resource": ["arn:aws:s3:::%s", "arn:aws:s3:::%s/*",
                 "arn:aws:s3:::%s/*"]}""".formatted(allowed, source, source, target));
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                EnforcementFixtures.uniqueName("replication"), policyOf("""
                        {"Effect": "Allow", "Principal": {"Service": "%s"}, "Action": "sts:AssumeRole"}"""
                        .formatted(service)), policyOf(String.join(",", all)));
    }

    private void replicate(String role, String destination) {
        RestAssured.given().header("Authorization", auth(ACCOUNT, "s3")).contentType("application/xml").body("""
                <ReplicationConfiguration><Role>%s</Role><Rule><ID>all</ID><Status>Enabled</Status>
                <Priority>1</Priority><Filter><Prefix></Prefix></Filter>
                <DeleteMarkerReplication><Status>Enabled</Status></DeleteMarkerReplication>
                <SourceSelectionCriteria>%s</SourceSelectionCriteria>
                <Destination><Bucket>arn:aws:s3:::%s</Bucket>%s</Destination></Rule></ReplicationConfiguration>"""
                .formatted(role, destination.contains("Kms")
                        ? "<SseKmsEncryptedObjects><Status>Enabled</Status></SseKmsEncryptedObjects>" : "", target,
                        destination)).put("/" + source + "?replication").then().statusCode(200);
    }

    /** Puts an object with a tag and returns how its replication ended. */
    private String put(String key) {
        s3.putObject(request -> request.bucket(source).key(key).tagging("keep=yes"), RequestBody.fromString(key));
        return settledStatus(key);
    }

    private String putUnder(String kmsKey) {
        s3.putObject(request -> request.bucket(source).key("a").serverSideEncryption(ServerSideEncryption.AWS_KMS)
                .ssekmsKeyId(kmsKey), RequestBody.fromString("a"));
        return settledStatus("a");
    }

    private String settledStatus(String key) {
        Instant deadline = Instant.now().plusSeconds(20);
        while (true) {
            String status = s3.headObject(request -> request.bucket(source).key(key)).replicationStatusAsString();
            if (!"PENDING".equals(status)) {
                return status;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("The replication did not end in 20 seconds");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private List<String> tags() {
        return s3.getObjectTagging(request -> request.bucket(target).key("a")).tagSet().stream().map(Tag::value)
                .toList();
    }
}
