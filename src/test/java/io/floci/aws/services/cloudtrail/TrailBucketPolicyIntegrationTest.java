package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CloudTrail delivers a trail's log files to its S3 bucket where the bucket's policy lets it, and creates or updates a
 * trail only then: "To deliver log files to an S3 bucket, CloudTrail must have the required permissions" (CloudTrail
 * user guide, "Amazon S3 bucket policy for CloudTrail").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class TrailBucketPolicyIntegrationTest {

    private static final String ACCOUNT = "661100000617";
    private static final String INSUFFICIENT = "InsufficientS3BucketPolicyException";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String trail = "trail-policy-" + System.nanoTime();
    private final String arn = "arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + trail;
    private final String logs = trail + "-logs";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createBucket() {
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ACCOUNT, "s3"), logs);
    }

    @Test
    void aTrailIsCreatedOnlyWhereTheBucketsPolicyLetsCloudTrailWriteForIt() {
        create(logs).statusCode(400).body("__type", endsWith(INSUFFICIENT));

        policy(logs, arn + "-other", "*");
        create(logs).statusCode(400).body("__type", endsWith(INSUFFICIENT));

        policy(logs, arn, "elsewhere/*");
        create(logs).statusCode(400).body("__type", endsWith(INSUFFICIENT));
        cloudTrail("DescribeTrails", "{}").statusCode(200).body("trailList.Name", equalTo(List.of()));

        policy(logs, arn, "AWSLogs/" + ACCOUNT + "/*");
        create(logs).statusCode(200);
        cleanup.register(this::delete);

        create(logs + "-none", trail + "-none").statusCode(400)
                .body("__type", endsWith("S3BucketDoesNotExistException"));
    }

    @Test
    void aTrailIsMovedOnlyWhereTheBucketsPolicyLetsCloudTrailWriteForIt() {
        policy(logs, arn, "AWSLogs/" + ACCOUNT + "/*");
        create(logs).statusCode(200);
        cleanup.register(this::delete);
        String other = logs + "-other";
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ACCOUNT, "s3"), other);

        update("\"S3BucketName\":\"" + other + "\"").statusCode(400).body("__type", endsWith(INSUFFICIENT));
        update("\"S3KeyPrefix\":\"team\"").statusCode(400).body("__type", endsWith(INSUFFICIENT));
        cloudTrail("GetTrail", "{\"Name\":\"" + trail + "\"}").statusCode(200)
                .body("Trail.S3BucketName", equalTo(logs)).body("Trail.S3KeyPrefix", nullValue());

        policy(other, arn, "team/AWSLogs/" + ACCOUNT + "/*");
        update("\"S3BucketName\":\"" + other + "\",\"S3KeyPrefix\":\"team\"").statusCode(200);
    }

    @Test
    void logFilesAreDeliveredOnlyWhileTheBucketsPolicyLetsCloudTrailWriteThem() throws IOException {
        CloudTrailRequests.acceptLogFiles(s3(), logs);
        create(logs).statusCode(200);
        cleanup.register(this::delete);
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);

        s3().delete("/" + logs + "?policy").then().statusCode(204);
        writer.flushNow();
        assertEquals(List.of(), CloudTrailLogFiles.records(logs, auth(ACCOUNT, "s3")));
        status().body("LatestDeliveryError", startsWith("AccessDenied"));

        CloudTrailRequests.acceptLogFiles(s3(), logs);
        writer.flushNow();
        assertTrue(CloudTrailLogFiles.records(logs, auth(ACCOUNT, "s3")).stream()
                .anyMatch(record -> "DeleteBucketPolicy".equals(record.path("eventName").asString())));
        status().body("LatestDeliveryError", nullValue());
    }

    /** A bucket's default key is not the trail's, so its policy need not name CloudTrail. */
    @Test
    void logFilesAreEncryptedWithTheKeysOfS3WhateverTheBucketEncryptsWith() {
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT, "kms"), "alias/" + trail);
        s3().queryParam("encryption", "").body("<ServerSideEncryptionConfiguration><Rule>"
                        + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>"
                        + key + "</KMSMasterKeyID></ApplyServerSideEncryptionByDefault></Rule>"
                        + "</ServerSideEncryptionConfiguration>")
                .put("/" + logs).then().statusCode(200);
        CloudTrailRequests.acceptLogFiles(s3(), logs);
        create(logs).statusCode(200);
        cleanup.register(this::delete);
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);
        // The event the trail delivers.
        CloudTrailRequests.acceptLogFiles(s3(), logs);

        writer.flushNow();

        status().body("LatestDeliveryError", nullValue());
        String file = s3().get("/" + logs + "?list-type=2").xmlPath().getString("ListBucketResult.Contents[0].Key");
        s3().get("/" + logs + "/" + file).then().statusCode(200)
                .header("x-amz-server-side-encryption", equalTo("AES256"));
    }

    private ValidatableResponse create(String bucket) {
        return create(bucket, trail);
    }

    private ValidatableResponse create(String bucket, String name) {
        return cloudTrail("CreateTrail", "{\"Name\":\"" + name + "\",\"S3BucketName\":\"" + bucket + "\"}");
    }

    private ValidatableResponse update(String settings) {
        return cloudTrail("UpdateTrail", "{\"Name\":\"" + trail + "\"," + settings + "}");
    }

    private ValidatableResponse status() {
        return cloudTrail("GetTrailStatus", "{\"Name\":\"" + trail + "\"}").statusCode(200);
    }

    private void delete() {
        cloudTrail("DeleteTrail", "{\"Name\":\"" + trail + "\"}").statusCode(200);
    }

    private ValidatableResponse cloudTrail(String action, String body) {
        return CloudTrailRequests.invokeCloudTrail(auth(ACCOUNT, "cloudtrail"), action, body).then();
    }

    /** The policy AWS documents for the bucket, for {@code sourceArn} and the objects {@code objects} matches. */
    private void policy(String bucket, String sourceArn, String objects) {
        s3().queryParam("policy", "").body("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"Service":"cloudtrail.amazonaws.com"},"Action":"s3:GetBucketAcl",
                   "Resource":"arn:aws:s3:::%1$s","Condition":{"StringEquals":{"aws:SourceArn":"%2$s"}}},
                  {"Effect":"Allow","Principal":{"Service":"cloudtrail.amazonaws.com"},"Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%1$s/%3$s","Condition":{"StringEquals":{
                     "s3:x-amz-acl":"bucket-owner-full-control","aws:SourceArn":"%2$s"}}}]}"""
                .formatted(bucket, sourceArn, objects)).when().put("/" + bucket).then().statusCode(200);
    }

    private RequestSpecification s3() {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"));
    }
}
