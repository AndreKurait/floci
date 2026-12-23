package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.io.IOException;
import java.net.URI;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "To publish a layer version from an object in Amazon S3, Lambda reads the object with the principal's credentials.
 * The principal needs permission for the {@code s3:GetObject} action on the object. If you specify an object version,
 * the principal also needs permission for the {@code s3:GetObjectVersion} action" (Lambda Developer Guide, "Controlling
 * access to Lambda layers"). A caller who may publish layers but not read the object gets neither the layer nor the
 * object's content through it, whichever policy keeps the object from it; a stack is held to the same as whoever runs
 * its operation.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class LambdaLayerS3ReadIamIntegrationTest {

    private static final String ACCOUNT = "741681410041";
    private static final String OTHER_ACCOUNT = "741681410042";
    private static final Region REGION = Region.US_EAST_1;
    private static final String KEY = "layers/code.zip";
    private static final String ALLOW_PUBLISH = "{\"Effect\":\"Allow\",\"Action\":[\"lambda:*\",\"cloudformation:*\","
            + "\"iam:PassRole\"],\"Resource\":\"*\"}";
    private static final String ALLOW_READ = "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}";
    private static final String ALLOW_READ_VERSION =
            "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObjectVersion\",\"Resource\":\"*\"}";
    private static final String ALLOW_KMS = "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\"}";

    /** All S3 tells a caller outside the bucket owner's organization. */
    private static final String OUTSIDE_REFUSAL = "Access Denied";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aCallerThatMayNotReadTheObjectGetsNoLayerFromIt() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);

        assertRefused(user(policy(ALLOW_PUBLISH)), bucket, null, "s3:GetObject on resource");
        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ, deny("s3:GetObject", object(bucket)))), bucket, null,
                "s3:GetObject on resource");

        assertPublished(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, null);
        assertPublished(AwsBasicCredentials.create(ACCOUNT, "test"), bucket, null);
    }

    @Test
    void theBucketPolicyDecidesBesideTheCallersOwn() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));
        AwsCredentials publisher = user(policy(ALLOW_PUBLISH));

        bucketPolicy(ACCOUNT, bucket, statement("Deny", "\"*\"", "s3:GetObject", object(bucket)));
        assertRefused(reader, bucket, null, "s3:GetObject on resource");

        bucketPolicy(ACCOUNT, bucket, statement("Allow", "{\"AWS\":\"" + arn(publisher) + "\"}", "s3:GetObject",
                object(bucket)));
        assertPublished(publisher, bucket, null);
    }

    @Test
    void anotherAccountsObjectNeedsBothItsBucketPolicyAndTheCallersPolicy() throws Exception {
        String bucket = bucketWithPackage(OTHER_ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));

        assertRefused(reader, bucket, null, OUTSIDE_REFUSAL);

        bucketPolicy(OTHER_ACCOUNT, bucket, statement("Allow", "{\"AWS\":\"" + ACCOUNT + "\"}", "s3:GetObject",
                object(bucket)));
        assertPublished(reader, bucket, null);
        assertRefused(user(policy(ALLOW_PUBLISH)), bucket, null, OUTSIDE_REFUSAL);
    }

    @Test
    void aSessionPolicyLimitsTheRead() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);
        String all = policy(ALLOW_PUBLISH, ALLOW_READ);

        assertRefused(session(all, policy(ALLOW_PUBLISH)), bucket, null, "s3:GetObject on resource");
        assertPublished(session(all, all), bucket, null);
    }

    @Test
    void aVersionOfTheObjectNeedsBothActions() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);
        String version = s3(ACCOUNT, s3 -> {
            s3.putBucketVersioning(r -> r.bucket(bucket).versioningConfiguration(
                    v -> v.status(BucketVersioningStatus.ENABLED)));
            return s3.putObject(r -> r.bucket(bucket).key(KEY), body()).versionId();
        });

        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, version, "s3:GetObjectVersion on resource");
        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ_VERSION)), bucket, version, "s3:GetObject on resource");
        assertPublished(user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_READ_VERSION)), bucket, version);

        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_READ_VERSION, deny("s3:GetObjectVersion",
                object(bucket), "{\"StringEquals\":{\"s3:VersionId\":\"" + version + "\"}}"))), bucket, version,
                "s3:GetObjectVersion on resource");
    }

    @Test
    void aDenyOnTheObjectsTagHolds() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ, deny("s3:GetObject", object(bucket),
                "{\"StringEquals\":{\"s3:ExistingObjectTag/secret\":\"yes\"}}")));
        assertPublished(reader, bucket, null);

        s3(ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(KEY).tagging("secret=yes"), body()));
        assertRefused(reader, bucket, null, "s3:GetObject on resource");
    }

    @Test
    void anObjectEncryptedWithAKmsKeyNeedsTheKeyToo() throws Exception {
        String bucket = bucketWithEncryptedPackage();

        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, null, "kms:Decrypt on resource");
        assertPublished(user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS)), bucket, null);
    }

    @Test
    void aStackReadsTheObjectAsTheCallerOfItsOperation() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);

        assertStackRefused(user(policy(ALLOW_PUBLISH)), null, bucket, "s3:GetObject");
        assertStack(user(policy(ALLOW_PUBLISH, ALLOW_READ)), null, bucket, "CREATE_COMPLETE");
    }

    @Test
    void aStackWithARoleReadsTheObjectAsTheRole() throws Exception {
        String bucket = bucketWithPackage(ACCOUNT);

        assertStackRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ)), stackRole(policy(ALLOW_PUBLISH)), bucket,
                "s3:GetObject");
        assertStack(user(policy(ALLOW_PUBLISH)), stackRole(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket,
                "CREATE_COMPLETE");
    }

    @Test
    void aStacksIdentityNeedsTheKeyOfAnEncryptedObject() throws Exception {
        String bucket = bucketWithEncryptedPackage();
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));
        AwsCredentials keyUser = user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS));

        assertStackRefused(reader, null, bucket, "kms:Decrypt");
        assertStack(keyUser, null, bucket, "CREATE_COMPLETE");
        assertStackRefused(keyUser, stackRole(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, "kms:Decrypt");
        assertStack(reader, stackRole(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS)), bucket, "CREATE_COMPLETE");
    }

    private void assertRefused(AwsCredentials caller, String bucket, String version, String message) {
        String name = "s3-layer-" + suffix();
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), caller, REGION, endpoint)) {
            LambdaException refused = assertThrows(LambdaException.class, () -> publish(lambda, name, bucket, version));
            assertEquals(403, refused.statusCode());
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
            assertThat(refused.awsErrorDetails().errorMessage(), containsString(message));
        }
        try (LambdaClient root = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            assertTrue(root.listLayerVersions(r -> r.layerName(name)).layerVersions().isEmpty());
        }
    }

    private void assertPublished(AwsCredentials caller, String bucket, String version) throws IOException {
        String name = "s3-layer-" + suffix();
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), caller, REGION, endpoint)) {
            assertEquals(LambdaLayerFixtures.layerArchive().length,
                    publish(lambda, name, bucket, version).content().codeSize());
        }
    }

    private PublishLayerVersionResponse publish(LambdaClient lambda, String name, String bucket, String version) {
        PublishLayerVersionResponse published = lambda.publishLayerVersion(r -> r.layerName(name)
                .content(content -> content.s3Bucket(bucket).s3Key(KEY).s3ObjectVersion(version)));
        cleanup.register(() -> {
            try (LambdaClient root = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
                root.deleteLayerVersion(r -> r.layerName(name).versionNumber(published.version()));
            }
        });
        return published;
    }

    private void assertStackRefused(AwsCredentials caller, String role, String bucket, String action) {
        String stack = assertStack(caller, role, bucket, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString(action + " on resource"));
    }

    private String assertStack(AwsCredentials caller, String role, String bucket, String status) {
        String stack = "s3-layer-stack-" + suffix();
        String template = """
                {"Resources": {"Layer": {"Type": "AWS::Lambda::LayerVersion", "Properties": {
                  "LayerName": "%s", "Content": {"S3Bucket": "%s", "S3Key": "%s"}}}}}
                """.formatted("s3-layer-" + suffix(), bucket, KEY);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), caller, REGION,
                endpoint)) {
            client.createStack(r -> r.stackName(stack).templateBody(template).roleARN(role));
            CfnStackWaits.awaitStatus(client, stack, status);
        }
        cleanup.register(() -> {
            try (CloudFormationClient root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION,
                    endpoint)) {
                CfnStackWaits.deleteStack(root, stack);
            }
        });
        return stack;
    }

    /** A bucket of {@code account} holding a layer archive under {@link #KEY}. */
    private String bucketWithPackage(String account) {
        String bucket = "layer-code-" + suffix();
        s3(account, s3 -> {
            s3.createBucket(r -> r.bucket(bucket));
            cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), auth(account, "s3"), bucket));
            return s3.putObject(r -> r.bucket(bucket).key(KEY), body());
        });
        return bucket;
    }

    private String bucketWithEncryptedPackage() {
        String bucket = bucketWithPackage(ACCOUNT);
        String key;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            key = kms.createKey(r -> r.description("layer object key")).keyMetadata().arn();
        }
        s3(ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(KEY)
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(key), body()));
        return bucket;
    }

    private void bucketPolicy(String account, String bucket, String statement) {
        s3(account, s3 -> s3.putBucketPolicy(r -> r.bucket(bucket).policy(policy(statement))));
    }

    private <T> T s3(String account, Function<S3Client, T> body) {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, REGION, endpoint)) {
            return body.apply(s3);
        }
    }

    private static RequestBody body() {
        try {
            return RequestBody.fromBytes(LambdaLayerFixtures.layerArchive());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private AwsCredentials user(String policy) {
        String name = "layer-publisher-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy);
        return AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey());
    }

    private String arn(AwsCredentials caller) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), caller, REGION, endpoint)) {
            return sts.getCallerIdentity().arn();
        }
    }

    private AwsCredentials session(String rolePolicy, String sessionPolicy) {
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "layer-session-" + suffix(), rolePolicy);
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, REGION, endpoint)) {
            Credentials session = sts.assumeRole(r -> r.roleArn(role).roleSessionName("publish").policy(sessionPolicy))
                    .credentials();
            return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                    session.sessionToken());
        }
    }

    /** A role CloudFormation assumes for a stack of the account. */
    private String stackRole(String policy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "layer-stack-" + suffix(),
                policy("{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}"), policy);
    }

    private static String object(String bucket) {
        return "arn:aws:s3:::" + bucket + "/" + KEY;
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String deny(String action, String resource) {
        return EnforcementFixtures.statement("Deny", action, resource);
    }

    private static String deny(String action, String resource, String condition) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\",\"Condition\":"
                + condition + "}";
    }

    private static String statement(String effect, String principal, String action, String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"}";
    }
}
