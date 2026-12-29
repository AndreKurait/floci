package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.VectorBucketSummary;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The key of a stack's vector bucket or index is used as who the stack acts as: its service role, or the caller of the
 * operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationS3VectorsKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String VECTORS = allow("s3vectors:*");

    // Catches: a stack that makes a vector bucket or an index under a key neither its role nor its caller may use.
    @ParameterizedTest
    @CsvSource({"true, kms:GenerateDataKey", "false, kms:GenerateDataKey", "false, kms:Decrypt"})
    void aStacksResourceThatNamesAKeyNeedsTheRightToUseTheKey(boolean onBucket, String missing) {
        String key = key(true);
        List<String> needed = onBucket ? List.of("kms:GenerateDataKey") : List.of("kms:GenerateDataKey", "kms:Decrypt");
        String template = template(onBucket ? key : null, onBucket ? null : key);
        List<String> left = needed.stream().filter(action -> !action.equals(missing)).toList();
        createAs(caller(STACKS_ONLY, VECTORS, statement("Allow",
                left.isEmpty() ? List.of("kms:DescribeKey") : left, key)), template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(missing));
        deleteStack(root);
        assertEquals(List.of(), buckets());

        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("vectors"),
                String.join(",", VECTORS, statement("Allow", needed, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(List.of("vectors-" + suffix), buckets());
        deleteStack(root);
    }

    // Catches: a stack's index that takes its bucket's key and that S3 Vectors itself may not maintain.
    @Test
    void aStacksIndexUnderItsBucketsKeyNeedsTheServicePrincipalToHaveTheKey() {
        String role = serviceRole(EnforcementFixtures.uniqueName("vectors"),
                String.join(",", VECTORS, allow("kms:GenerateDataKey")));
        createAs(root, template(key(false), null), role);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Insufficient access to perform asynchronous indexing."));
        deleteStack(root);

        createAs(root, template(key(true), null), role);
        assertEquals("CREATE_COMPLETE", terminal());
        deleteStack(root);
    }

    private String template(String bucketKey, String indexKey) {
        return """
                {"Resources": {
                 "Vectors": {"Type": "AWS::S3Vectors::VectorBucket", "Properties": {
                  "VectorBucketName": "vectors-%s"%s}},
                 "Index": {"Type": "AWS::S3Vectors::Index", "Properties": {
                  "VectorBucketArn": {"Ref": "Vectors"}, "IndexName": "index", "DataType": "float32", "Dimension": 2,
                  "DistanceMetric": "cosine"%s}}}}""".formatted(suffix, encryption(bucketKey), encryption(indexKey));
    }

    private static String encryption(String key) {
        return key == null ? "" : """
                , "EncryptionConfiguration": {"SseType": "aws:kms", "KmsKeyArn": "%s"}""".formatted(key);
    }

    /** A new key of the account, one S3 Vectors may {@code maintain} an index under or not. */
    private String key(boolean maintain) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            String key = kms.createKey().keyMetadata().arn();
            String own = """
                    {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                    .formatted(account);
            String indexing = """
                    {"Effect":"Allow","Principal":{"Service":"indexing.s3vectors.amazonaws.com"},
                     "Action":"kms:Decrypt","Resource":"*","Condition":{"StringEquals":{"aws:SourceAccount":"%s"}}}"""
                    .formatted(account);
            kms.putKeyPolicy(request -> request.keyId(key).policyName("default")
                    .policy(policyOf(maintain ? own + "," + indexing : own)));
            return key;
        }
    }

    private List<String> buckets() {
        try (S3VectorsClient vectors = AwsTestClients.create(S3VectorsClient.builder(), account, Region.US_EAST_1)) {
            return vectors.listVectorBuckets(request -> { }).vectorBuckets().stream()
                    .map(VectorBucketSummary::vectorBucketName).toList();
        }
    }
}
