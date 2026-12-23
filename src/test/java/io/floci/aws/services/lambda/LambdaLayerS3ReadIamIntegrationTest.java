package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;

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
class LambdaLayerS3ReadIamIntegrationTest extends LambdaS3ReadIamTestSupport {

    @Test
    void aCallerThatMayNotReadTheObjectGetsNoLayerFromIt() {
        String bucket = bucketWithPackage(ACCOUNT);

        assertRefused(user(policy(ALLOW_PUBLISH)), bucket, null, "s3:GetObject on resource");
        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ, deny("s3:GetObject", object(bucket)))), bucket, null,
                "s3:GetObject on resource");

        assertPublished(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, null);
        assertPublished(AwsBasicCredentials.create(ACCOUNT, "test"), bucket, null);
    }

    @Test
    void theBucketPolicyDecidesBesideTheCallersOwn() {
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
    void anotherAccountsObjectNeedsBothItsBucketPolicyAndTheCallersPolicy() {
        String bucket = bucketWithPackage(OTHER_ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));

        assertRefused(reader, bucket, null, OUTSIDE_REFUSAL);

        bucketPolicy(OTHER_ACCOUNT, bucket, statement("Allow", "{\"AWS\":\"" + ACCOUNT + "\"}", "s3:GetObject",
                object(bucket)));
        assertPublished(reader, bucket, null);
        assertRefused(user(policy(ALLOW_PUBLISH)), bucket, null, OUTSIDE_REFUSAL);
    }

    @Test
    void aSessionPolicyLimitsTheRead() {
        String bucket = bucketWithPackage(ACCOUNT);
        String all = policy(ALLOW_PUBLISH, ALLOW_READ);

        assertRefused(session(all, policy(ALLOW_PUBLISH)), bucket, null, "s3:GetObject on resource");
        assertPublished(session(all, all), bucket, null);
    }

    @Test
    void aVersionOfTheObjectNeedsBothActions() {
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
    void aDenyOnTheObjectsTagHolds() {
        String bucket = bucketWithPackage(ACCOUNT);
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ, deny("s3:GetObject", object(bucket),
                "{\"StringEquals\":{\"s3:ExistingObjectTag/secret\":\"yes\"}}")));
        assertPublished(reader, bucket, null);

        s3(ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(KEY).tagging("secret=yes"), body()));
        assertRefused(reader, bucket, null, "s3:GetObject on resource");
    }

    @Test
    void anObjectEncryptedWithAKmsKeyNeedsTheKeyToo() {
        String bucket = bucketWithEncryptedPackage();

        assertRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ)), bucket, null, "kms:Decrypt on resource");
        assertPublished(user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS)), bucket, null);
    }

    @Test
    void aStackReadsTheObjectAsTheCallerOfItsOperation() {
        String bucket = bucketWithPackage(ACCOUNT);

        assertStackRefused(user(policy(ALLOW_PUBLISH)), null, template(bucket), "s3:GetObject");
        assertStack(user(policy(ALLOW_PUBLISH, ALLOW_READ)), null, template(bucket), "CREATE_COMPLETE");
    }

    @Test
    void aStackWithARoleReadsTheObjectAsTheRole() {
        String bucket = bucketWithPackage(ACCOUNT);

        assertStackRefused(user(policy(ALLOW_PUBLISH, ALLOW_READ)), stackRole(policy(ALLOW_PUBLISH)), template(bucket),
                "s3:GetObject");
        assertStack(user(policy(ALLOW_PUBLISH)), stackRole(policy(ALLOW_PUBLISH, ALLOW_READ)), template(bucket),
                "CREATE_COMPLETE");
    }

    @Test
    void aStacksIdentityNeedsTheKeyOfAnEncryptedObject() {
        String bucket = bucketWithEncryptedPackage();
        AwsCredentials reader = user(policy(ALLOW_PUBLISH, ALLOW_READ));
        AwsCredentials keyUser = user(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS));

        assertStackRefused(reader, null, template(bucket), "kms:Decrypt");
        assertStack(keyUser, null, template(bucket), "CREATE_COMPLETE");
        assertStackRefused(keyUser, stackRole(policy(ALLOW_PUBLISH, ALLOW_READ)), template(bucket), "kms:Decrypt");
        assertStack(reader, stackRole(policy(ALLOW_PUBLISH, ALLOW_READ, ALLOW_KMS)), template(bucket),
                "CREATE_COMPLETE");
    }

    @Test
    void aSamLayersContentUriNeedsWhatItsLocationDoes() {
        String bucket = bucketWithPackage(ACCOUNT);
        String template = """
                {"Transform": "AWS::Serverless-2016-10-31",
                 "Resources": {"Layer": {"Type": "AWS::Serverless::LayerVersion", "Properties": {
                   "LayerName": "%s", "RetentionPolicy": "Delete", "ContentUri": "s3://%s/%s"}}}}
                """.formatted("s3-layer-" + suffix(), bucket, KEY);

        assertStackRefused(user(policy(ALLOW_PUBLISH)), null, template, "s3:GetObject");
        assertStack(user(policy(ALLOW_PUBLISH, ALLOW_READ)), null, template, "CREATE_COMPLETE");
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

    private void assertPublished(AwsCredentials caller, String bucket, String version) {
        String name = "s3-layer-" + suffix();
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), caller, REGION, endpoint)) {
            assertEquals(PACKAGE.length, publish(lambda, name, bucket, version).content().codeSize());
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

    private static String template(String bucket) {
        return """
                {"Resources": {"Layer": {"Type": "AWS::Lambda::LayerVersion", "Properties": {
                  "LayerName": "%s", "Content": {"S3Bucket": "%s", "S3Key": "%s"}}}}}
                """.formatted("s3-layer-" + suffix(), bucket, KEY);
    }
}
