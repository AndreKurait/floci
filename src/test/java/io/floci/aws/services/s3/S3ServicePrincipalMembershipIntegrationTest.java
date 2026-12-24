package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ServicePrincipalMembershipsProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A bucket policy that names a service principal, for the accounts that are its members. */
@QuarkusTest
@TestProfile(ServicePrincipalMembershipsProfile.class)
class S3ServicePrincipalMembershipIntegrationTest {

    private static final String MEMBER = "246813579012";
    private static final String OTHER = "135792468013";
    private static final String SOURCE = "source-" + UUID.randomUUID();

    @Inject
    IamService iamService;
    @TestHTTPResource("/")
    URI endpoint;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    // Catches: a copy refused although the caller may read the object it copies.
    @Test
    void aMemberCopiesFromTheBucketAsItReadsIt() {
        bucketForTheService();
        S3Client member = caller(MEMBER);
        String own = bucketOf(member);

        assertEquals("shared", member.getObjectAsBytes(request -> request.bucket(SOURCE).key("key")).asUtf8String());
        member.copyObject(request -> request.sourceBucket(SOURCE).sourceKey("key").destinationBucket(own)
                .destinationKey("copy"));
        assertEquals("shared", member.getObjectAsBytes(request -> request.bucket(own).key("copy")).asUtf8String());
        copyPart(member, own);
    }

    @Test
    void anotherAccountDoesNeither() {
        bucketForTheService();
        S3Client other = caller(OTHER);
        String own = bucketOf(other);

        assertRefused(() -> other.getObjectAsBytes(request -> request.bucket(SOURCE).key("key")));
        assertRefused(() -> other.copyObject(request -> request.sourceBucket(SOURCE).sourceKey("key")
                .destinationBucket(own).destinationKey("copy")));
        assertRefused(() -> copyPart(other, own));
    }

    private static void copyPart(S3Client caller, String own) {
        String upload = caller.createMultipartUpload(request -> request.bucket(own).key("parts")).uploadId();
        try {
            caller.uploadPartCopy(request -> request.sourceBucket(SOURCE).sourceKey("key").destinationBucket(own)
                    .destinationKey("parts").uploadId(upload).partNumber(1));
        } finally {
            caller.abortMultipartUpload(request -> request.bucket(own).key("parts").uploadId(upload));
        }
    }

    private static void assertRefused(Runnable call) {
        assertEquals(403, assertThrows(S3Exception.class, call::run).statusCode());
    }

    /** A bucket of the default account whose policy lets the service read, and nobody else. */
    private void bucketForTheService() {
        S3Client owner = client(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")));
        owner.createBucket(request -> request.bucket(SOURCE));
        cleanup.register(() -> owner.deleteBucket(request -> request.bucket(SOURCE)));
        owner.putObject(request -> request.bucket(SOURCE).key("key"), RequestBody.fromString("shared"));
        cleanup.register(() -> owner.deleteObject(request -> request.bucket(SOURCE).key("key")));
        owner.putBucketPolicy(request -> request.bucket(SOURCE).policy("""
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:GetObject",
                 "Principal": {"Service": "example.aws.internal"}, "Resource": "arn:aws:s3:::%s/*"}]}
                """.formatted(SOURCE)));
    }

    /** A user of {@code account} whose own policy lets it do everything with S3. */
    private S3Client caller(String account) {
        String name = "copier-" + UUID.randomUUID();
        AccessKey key = RequestScopes.callAs(account, Region.US_EAST_1.id(), () -> {
            iamService.createUser(name, "/");
            iamService.putUserPolicy(name, "s3", """
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "s3:*", "Resource": "*"}]}
                    """);
            return iamService.createAccessKey(name);
        });
        cleanup.register(() -> RequestScopes.runAs(account, Region.US_EAST_1.id(), () -> {
            iamService.deleteAccessKey(name, key.getAccessKeyId());
            iamService.deleteUserPolicy(name, "s3");
            iamService.deleteUser(name);
        }));
        return client(StaticCredentialsProvider.create(
                AwsBasicCredentials.create(key.getAccessKeyId(), key.getSecretAccessKey())));
    }

    private String bucketOf(S3Client caller) {
        String bucket = "own-" + UUID.randomUUID();
        caller.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> caller.deleteBucket(request -> request.bucket(bucket)));
        cleanup.register(() -> caller.deleteObject(request -> request.bucket(bucket).key("copy")));
        return bucket;
    }

    private S3Client client(StaticCredentialsProvider credentials) {
        S3Client client = S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(credentials).build();
        cleanup.register(client::close);
        return client;
    }
}
