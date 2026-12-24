package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An RDB file seeds a cache where the policies of its bucket and of its KMS key let ElastiCache read it, as the
 * ElastiCache user guide's "Tutorial: Seeding a new node-based cluster with an externally created backup" grants
 * the principal of the cache's Region.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SnapshotSeedFilesIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String KEY = "dumps/data.rdb";
    private static final String BUCKET_READS = "\"s3:ListBucket\",\"s3:GetBucketAcl\"";
    private static final byte[] FILE = "REDIS0011 example".getBytes(StandardCharsets.UTF_8);

    @Inject
    SnapshotSeedFiles files;

    @Inject
    S3Service s3;

    @Inject
    KmsService kms;

    private final String bucket = "seed-files-" + System.nanoTime();

    @BeforeEach
    void storeTheFile() {
        s3.createBucket(bucket, REGION);
        s3.putObject(bucket, KEY, FILE, "application/octet-stream", Map.of());
    }

    @Test
    void aFileIsReadOnlyWhereTheBucketsPolicyLetsElastiCacheInTheCachesRegion() {
        assertRefused(KEY);

        allow("us-west-2", "\"s3:GetObject\"," + BUCKET_READS);
        assertRefused(KEY);

        allow(REGION, "\"s3:GetObject\"");
        assertRefused(KEY);

        allow(REGION, BUCKET_READS);
        assertRefused(KEY);
        assertRefused("dumps/gone.rdb");

        allow(REGION, "\"s3:GetObject\"," + BUCKET_READS);
        assertArrayEquals(FILE, files.read(bucket, KEY, REGION));
        assertEquals("NoSuchKey", assertThrows(AwsException.class,
                () -> files.read(bucket, "dumps/gone.rdb", REGION)).getErrorCode());
        assertEquals("NoSuchBucket", assertThrows(AwsException.class,
                () -> files.read(bucket + "-none", KEY, REGION)).getErrorCode());
    }

    @Test
    void anEncryptedFileIsReadOnlyWhereItsKeysPolicyLetsElastiCacheDecryptIt() {
        KmsKey key = kms.createKey(bucket, REGION);
        given().header("Authorization", auth("000000000000", "s3"))
                .header("x-amz-server-side-encryption", "aws:kms")
                .header("x-amz-server-side-encryption-aws-kms-key-id", key.getArn())
                .contentType("application/octet-stream").body(FILE)
                .put("/" + bucket + "/" + KEY).then().statusCode(200);
        allow(REGION, "\"s3:GetObject\"," + BUCKET_READS);
        assertRefused(KEY);

        kms.putKeyPolicy(key.getKeyId(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"kms:*",
                   "Resource":"*"},
                  {"Effect":"Allow","Principal":{"Service":"us-east-1.elasticache-snapshot.amazonaws.com"},
                   "Action":["kms:Decrypt","kms:DescribeKey"],"Resource":"*"}]}""", REGION);
        assertArrayEquals(FILE, files.read(bucket, KEY, REGION));
    }

    @Test
    void aGroupIsNotCreatedFromAFileElastiCacheMayNotRead() {
        given().header("Authorization", auth("000000000000", "elasticache"))
                .formParam("Action", "CreateReplicationGroup")
                .formParam("Version", "2015-02-02")
                .formParam("ReplicationGroupId", "seeded")
                .formParam("ReplicationGroupDescription", "seeded")
                .formParam("Engine", "valkey")
                .formParam("SnapshotArns.SnapshotArn.1", "arn:aws:s3:::" + bucket + "/" + KEY)
                .post("/").then().statusCode(400)
                .body(containsString("InvalidSnapshotState")).body(containsString("Access Denied"));
    }

    private void assertRefused(String key) {
        assertEquals("AccessDenied",
                assertThrows(AwsException.class, () -> files.read(bucket, key, REGION)).getErrorCode());
    }

    private void allow(String region, String actions) {
        s3.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":"%1$s.elasticache-snapshot.amazonaws.com"},"Action":[%2$s],
                 "Resource":["arn:aws:s3:::%3$s","arn:aws:s3:::%3$s/*"]}]}""".formatted(region, actions, bucket));
    }
}
