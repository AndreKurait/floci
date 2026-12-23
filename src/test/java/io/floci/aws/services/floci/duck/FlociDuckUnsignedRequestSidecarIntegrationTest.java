package io.floci.aws.services.floci.duck;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * floci-duck holds no S3 credential of its own, so a request naming no key reaches S3 unsigned, through the real
 * sidecar: under IAM enforcement it is the anonymous caller, whom a bucket policy allowing everyone serves and a
 * private bucket refuses. A request signed with a key Floci does not hold is refused even where everyone may read,
 * so the anonymous read is one no credential signed.
 */
@QuarkusTest
@TestProfile(SidecarIamEnforcementProfile.class)
class FlociDuckUnsignedRequestSidecarIntegrationTest {

    @Inject
    FlociDuckClient duck;

    @Inject
    S3Service s3Service;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String publicBucket = "duck-unsigned-public-" + suffix;
    private final String privateBucket = "duck-unsigned-private-" + suffix;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @AfterEach
    void deleteBuckets() {
        for (String bucket : List.of(publicBucket, privateBucket)) {
            try {
                s3Service.deleteObject(bucket, "rows.csv");
                s3Service.deleteBucketPolicy(bucket);
            } catch (RuntimeException ignored) {
                // The private bucket has no policy, or the test failed before the bucket existed.
            }
            try {
                s3Service.deleteBucket(bucket);
            } catch (RuntimeException ignored) {
                // The test failed before the bucket existed; nothing to remove.
            }
        }
    }

    @Test
    @Timeout(120)
    void aRequestNamingNoKeyIsTheAnonymousCallerAtS3() {
        s3Service.createBucket(publicBucket, "us-east-1");
        s3Service.putObject(publicBucket, "rows.csv", "id,name\n1,public\n".getBytes(StandardCharsets.UTF_8),
                "text/csv", null);
        s3Service.deletePublicAccessBlock(publicBucket);
        s3Service.putBucketPolicy(publicBucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}""".formatted(publicBucket));
        s3Service.createBucket(privateBucket, "us-east-1");
        s3Service.putObject(privateBucket, "rows.csv", "id,name\n2,private\n".getBytes(StandardCharsets.UTF_8),
                "text/csv", null);

        assertEquals(List.of(Map.of("name", "public")),
                duck.query("SELECT name FROM read_csv('s3://" + publicBucket + "/rows.csv')", null));

        RuntimeException refused = assertThrows(RuntimeException.class,
                () -> duck.query("SELECT name FROM read_csv('s3://" + privateBucket + "/rows.csv')", null));
        assertTrue(refused.getMessage().contains("403"), refused.getMessage());

        RuntimeException unknownKey = assertThrows(RuntimeException.class,
                () -> duck.query("SELECT name FROM read_csv('s3://" + publicBucket + "/rows.csv')", null,
                        "AKIAEXAMPLEUNKNOWN01", "not-a-secret-floci-holds", null));
        assertTrue(unknownKey.getMessage().contains("403"), unknownKey.getMessage());
    }
}
