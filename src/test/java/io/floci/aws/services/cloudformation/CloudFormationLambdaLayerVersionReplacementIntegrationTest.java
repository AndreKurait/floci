package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.LambdaLayerFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LayerVersionsListItem;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Lambda layer version cannot be changed once published, so an update of AWS::Lambda::LayerVersion publishes a
 * new version and, when the update commits, deletes the version it replaced.
 */
@QuarkusTest
class CloudFormationLambdaLayerVersionReplacementIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String KEY = "layer.zip";
    private static final String TEMPLATE = """
            {"Resources": {
              "Queue": {"Type": "AWS::SQS::Queue"},
              "Layer": {
                "Type": "AWS::Lambda::LayerVersion",
                "Properties": {
                  "LayerName": "%s", "Description": "%s",
                  "Content": {"S3Bucket": "%s", "S3Key": "layer.zip"}
                }
              }%s
            }}
            """;

    private final String suffix = Long.toString(System.nanoTime(), 36);
    private final String stackName = "cfn-layer-replace-" + suffix;
    private final String layerName = "replaced-layer-" + suffix;
    private final String bucket = "layer-source-" + suffix;
    private final List<String> stacks = new ArrayList<>();

    @BeforeEach
    void uploadTheArchive() throws IOException {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1)) {
            s3.createBucket(request -> request.bucket(bucket));
            s3.putObject(request -> request.bucket(bucket).key(KEY),
                    RequestBody.fromBytes(LambdaLayerFixtures.layerArchive()));
        }
    }

    @AfterEach
    void cleanUp() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1)) {
            for (String stack : stacks) {
                CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
                CfnStackWaits.deleteStack(cfn, stack);
            }
            ListObjectsV2Response objects = s3.listObjectsV2(request -> request.bucket(bucket));
            for (S3Object object : objects.contents()) {
                s3.deleteObject(request -> request.bucket(bucket).key(object.key()));
            }
            s3.deleteBucket(request -> request.bucket(bucket));
        }
    }

    @Test
    void aChangedLayerLeavesOnlyItsNewVersionOnceTheUpdateCommits() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, TEMPLATE.formatted(layerName, "one", bucket, ""),
                    "CREATE_COMPLETE");
            assertEquals(List.of(1L), versions(lambda));

            CfnStackWaits.updateStack(cfn, stackName, TEMPLATE.formatted(layerName, "two", bucket, ""),
                    "UPDATE_COMPLETE");

            // Catches: the replaced layer version staying behind after the update committed.
            assertEquals(List.of(2L), versions(lambda));
            assertEquals(versionArn(lambda, 2L), cfn.describeStackResource(request -> request
                    .stackName(stackName).logicalResourceId("Layer")).stackResourceDetail().physicalResourceId());
        }
    }

    @Test
    void aRolledBackUpdateDeletesTheNewVersionAndKeepsTheOldOne() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, TEMPLATE.formatted(layerName, "one", bucket, ""),
                    "CREATE_COMPLETE");

            CfnStackWaits.updateStack(cfn, stackName, TEMPLATE.formatted(layerName, "two", bucket,
                    CfnStackWaits.failingResourceAfter("Layer")), "UPDATE_ROLLBACK_COMPLETE");

            // Catches: the version the failed update published staying behind, or the old version being deleted
            // and the stack ending on a layer that no longer exists.
            assertEquals(List.of(1L), versions(lambda));
            assertEquals(versionArn(lambda, 1L), cfn.describeStackResource(request -> request
                    .stackName(stackName).logicalResourceId("Layer")).stackResourceDetail().physicalResourceId());
        }
    }

    @Test
    void aChangedLayerUnderRetainKeepsItsOldVersion() {
        String retaining = TEMPLATE.replace("\"Type\": \"AWS::Lambda::LayerVersion\",",
                "\"Type\": \"AWS::Lambda::LayerVersion\", \"UpdateReplacePolicy\": \"Retain\",");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            CfnStackWaits.createStack(cfn, stackName, retaining.formatted(layerName, "one", bucket, ""),
                    "CREATE_COMPLETE");

            CfnStackWaits.updateStack(cfn, stackName, retaining.formatted(layerName, "two", bucket, ""),
                    "UPDATE_COMPLETE");

            // Catches: a cleanup that deletes the old version although UpdateReplacePolicy asks to retain what a
            // replacement displaces.
            assertEquals(List.of(1L, 2L), versions(lambda));
            lambda.deleteLayerVersion(request -> request.layerName(layerName).versionNumber(1L));
        }
    }

    private List<Long> versions(LambdaClient lambda) {
        return lambda.listLayerVersions(request -> request.layerName(layerName)).layerVersions().stream()
                .map(LayerVersionsListItem::version).sorted().toList();
    }

    private String versionArn(LambdaClient lambda, long version) {
        return lambda.getLayerVersion(request -> request.layerName(layerName).versionNumber(version))
                .layerVersionArn();
    }
}
