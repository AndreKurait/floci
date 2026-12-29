package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LogsAuthorizationFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * KmsKeyId and CloudWatch Logs delivery round-trip through CreateTrail, DescribeTrails and
 * UpdateTrail. Terraform's aws_cloudtrail reads them back on every refresh, so a dropped value is
 * a perpetual diff.
 */
@QuarkusTest
class CloudTrailEncryptionAndLogsIntegrationTest {

    private static final String CT_TARGET = "CloudTrail_20131101.";
    private static final String JSON11 = "application/x-amz-json-1.1";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/0f1e2d3c-4b5a-6978-8091-a2b3c4d5e6f7";
    private static final String GROUP = "arn:aws:logs:us-east-1:000000000000:log-group:/trail:*";
    private static final String ROLE = "arn:aws:iam::000000000000:role/trail-to-logs";
    private static final String KEY2 = "arn:aws:kms:us-east-1:000000000000:key/9a8b7c6d-5e4f-3a2b-1c0d-e9f8a7b6c5d4";
    private static final String GROUP2 = "arn:aws:logs:us-east-1:000000000000:log-group:/trail-2:*";
    private static final String ROLE2 = "arn:aws:iam::000000000000:role/trail-to-logs-2";

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** With IAM enforcement off no policy is asked, but a key AWS KMS does not hold encrypts nothing. */
    @Test
    void logFilesAreEncryptedWithTheKeyTheTrailNames() {
        String account = "661100000619";
        String s3 = EnforcementFixtures.auth(account, "s3");
        String cloudTrail = EnforcementFixtures.auth(account, "cloudtrail");
        String name = "enc-files-" + System.nanoTime();
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, s3, name);
        String key = EnforcementFixtures.createKmsKeyNamed(RestAssured.port, EnforcementFixtures.auth(account, "kms"),
                "alias/" + name);

        CloudTrailRequests.invokeCloudTrail(cloudTrail, "CreateTrail", "{\"Name\":\"" + name
                        + "\",\"S3BucketName\":\"" + name + "\",\"KmsKeyId\":\"alias/" + name + "-none\"}")
                .then().statusCode(200).body("KmsKeyId", equalTo("alias/" + name + "-none"));
        String trail = "{\"Name\":\"" + name + "\"}";
        cleanup.register(() -> CloudTrailRequests.invokeCloudTrail(cloudTrail, "DeleteTrail", trail)
                .then().statusCode(200));
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "StartLogging", trail).then().statusCode(200);
        given().header("Authorization", s3).queryParam("tagging", "")
                .body("<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>")
                .put("/" + name).then().statusCode(204);
        writer.flushNow();
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "GetTrailStatus", trail)
                .then().statusCode(200).body("LatestDeliveryError", startsWith("KMS.NotFoundException"));

        CloudTrailRequests.invokeCloudTrail(cloudTrail, "UpdateTrail", "{\"Name\":\"" + name
                        + "\",\"KmsKeyId\":\"alias/" + name + "\"}")
                .then().statusCode(200).body("KmsKeyId", equalTo(key));
        writer.flushNow();
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "GetTrailStatus", trail)
                .then().statusCode(200).body("LatestDeliveryError", nullValue());
        String file = given().header("Authorization", s3).get("/" + name + "?list-type=2").xmlPath()
                .getString("ListBucketResult.Contents[0].Key");
        given().header("Authorization", s3).get("/" + name + "/" + file).then().statusCode(200)
                .header("x-amz-server-side-encryption", equalTo("aws:kms"))
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(key));
    }

    /** With IAM enforcement off no role is asked, but a log group that is not there takes no events. */
    @Test
    void eventsOfAnotherRegionAreInTheStreamOfTheTrailsRegionOnceTheLogGroupIsThere() {
        String account = "661100000633";
        String region = "eu-west-1";
        String s3 = EnforcementFixtures.auth(account, "s3");
        String cloudTrail = EnforcementFixtures.auth(account, region, "cloudtrail");
        String name = "cwl-files-" + System.nanoTime();
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, s3, name);
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "CreateTrail", "{\"Name\":\"" + name
                        + "\",\"S3BucketName\":\"" + name + "\",\"IsMultiRegionTrail\":true,"
                        + "\"CloudWatchLogsLogGroupArn\":\"arn:aws:logs:" + region + ":" + account + ":log-group:"
                        + name + ":*\",\"CloudWatchLogsRoleArn\":\"arn:aws:iam::" + account + ":role/" + name + "\"}")
                .then().statusCode(200);
        String trail = "{\"Name\":\"" + name + "\"}";
        cleanup.register(() -> CloudTrailRequests.invokeCloudTrail(cloudTrail, "DeleteTrail", trail)
                .then().statusCode(200));
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "StartLogging", trail).then().statusCode(200);
        EnforcementFixtures.createUser(cleanup, RestAssured.port, EnforcementFixtures.auth(account, "iam"), name);
        writer.flushNow();
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "GetTrailStatus", trail).then().statusCode(200)
                .body("LatestCloudWatchLogsDeliveryError", startsWith("ResourceNotFoundException"));

        Map<String, String> group = Map.of("logGroupName", name);
        LogsAuthorizationFixtures.call(RestAssured.port, account, region, "CreateLogGroup", group)
                .then().statusCode(200);
        cleanup.register(() -> LogsAuthorizationFixtures.call(RestAssured.port, account, region, "DeleteLogGroup",
                group).then().statusCode(200));
        writer.flushNow();
        CloudTrailRequests.invokeCloudTrail(cloudTrail, "GetTrailStatus", trail).then().statusCode(200)
                .body("LatestCloudWatchLogsDeliveryError", nullValue())
                .body("LatestCloudWatchLogsDeliveryTime", notNullValue());
        Map<String, String> stream = Map.of("logGroupName", name, "logStreamName", account + "_CloudTrail_" + region);
        LogsAuthorizationFixtures.call(RestAssured.port, account, region, "GetLogEvents", stream)
                .then().statusCode(200)
                .body("events.message", hasItem(allOf(containsString("\"eventName\":\"CreateUser\""),
                        containsString("\"awsRegion\":\"us-east-1\""))));
        int delivered = LogsAuthorizationFixtures.call(RestAssured.port, account, region, "GetLogEvents", stream)
                .jsonPath().getList("events").size();

        CloudTrailRequests.invokeCloudTrail(cloudTrail, "UpdateTrail", "{\"Name\":\"" + name
                        + "\",\"CloudWatchLogsLogGroupArn\":\"\",\"CloudWatchLogsRoleArn\":\"\"}")
                .then().statusCode(200);
        EnforcementFixtures.createUser(cleanup, RestAssured.port, EnforcementFixtures.auth(account, "iam"),
                name + "-2");
        writer.flushNow();
        LogsAuthorizationFixtures.call(RestAssured.port, account, region, "GetLogEvents", stream)
                .then().statusCode(200).body("events.size()", equalTo(delivered));
    }

    private static ValidatableResponse call(String action, String body) {
        return given().header("X-Amz-Target", CT_TARGET + action).contentType(JSON11).body(body)
                .when().post("/").then();
    }

    @Test
    void encryptionAndCloudWatchLogsRoundTrip() {
        call("CreateTrail", "{\"Name\":\"enc-trail\",\"S3BucketName\":\"b\",\"KmsKeyId\":\"" + KEY
                + "\",\"CloudWatchLogsLogGroupArn\":\"" + GROUP + "\",\"CloudWatchLogsRoleArn\":\"" + ROLE + "\"}")
                .statusCode(200)
                .body("KmsKeyId", equalTo(KEY))
                .body("CloudWatchLogsLogGroupArn", equalTo(GROUP));

        // Selectors rebuild the stored trail; the settings must survive that.
        call("PutEventSelectors", "{\"TrailName\":\"enc-trail\",\"EventSelectors\":[{\"ReadWriteType\":\"All\","
                + "\"IncludeManagementEvents\":true}]}").statusCode(200);
        call("DescribeTrails", "{\"trailNameList\":[\"enc-trail\"]}")
                .statusCode(200)
                .body("trailList[0].KmsKeyId", equalTo(KEY))
                .body("trailList[0].CloudWatchLogsLogGroupArn", equalTo(GROUP))
                .body("trailList[0].CloudWatchLogsRoleArn", equalTo(ROLE));

        call("UpdateTrail", "{\"Name\":\"enc-trail\",\"KmsKeyId\":\"\"}")
                .statusCode(200)
                .body("KmsKeyId", nullValue())
                .body("CloudWatchLogsRoleArn", equalTo(ROLE));
    }

    @Test
    void cloudWatchLogsNeedsBothTheGroupAndTheRole() {
        call("CreateTrail", "{\"Name\":\"half-trail\",\"S3BucketName\":\"b\",\"CloudWatchLogsLogGroupArn\":\""
                + GROUP + "\"}")
                .statusCode(400)
                .body(containsString("InvalidCloudWatchLogsRoleArnException"));
    }

    private static ValidatableResponse describe(String name) {
        return call("DescribeTrails", "{\"trailNameList\":[\"" + name + "\"]}").statusCode(200);
    }

    private static void createWithEverything(String name) {
        call("CreateTrail", "{\"Name\":\"" + name + "\",\"S3BucketName\":\"b\",\"KmsKeyId\":\"" + KEY
                + "\",\"CloudWatchLogsLogGroupArn\":\"" + GROUP + "\",\"CloudWatchLogsRoleArn\":\"" + ROLE + "\"}")
                .statusCode(200);
    }

    @Test
    void updateTrailSetsThenReplacesTheKmsKey() {
        call("CreateTrail", "{\"Name\":\"kms-upd\",\"S3BucketName\":\"b\"}").statusCode(200);

        call("UpdateTrail", "{\"Name\":\"kms-upd\",\"KmsKeyId\":\"" + KEY + "\"}").statusCode(200);
        describe("kms-upd").body("trailList[0].KmsKeyId", equalTo(KEY));

        call("UpdateTrail", "{\"Name\":\"kms-upd\",\"KmsKeyId\":\"" + KEY2 + "\"}").statusCode(200);
        describe("kms-upd").body("trailList[0].KmsKeyId", equalTo(KEY2));
    }

    @Test
    void updateTrailSetsThenReplacesCloudWatchLogsDelivery() {
        call("CreateTrail", "{\"Name\":\"cwl-upd\",\"S3BucketName\":\"b\"}").statusCode(200);

        call("UpdateTrail", "{\"Name\":\"cwl-upd\",\"CloudWatchLogsLogGroupArn\":\"" + GROUP
                + "\",\"CloudWatchLogsRoleArn\":\"" + ROLE + "\"}").statusCode(200);
        describe("cwl-upd")
                .body("trailList[0].CloudWatchLogsLogGroupArn", equalTo(GROUP))
                .body("trailList[0].CloudWatchLogsRoleArn", equalTo(ROLE));

        call("UpdateTrail", "{\"Name\":\"cwl-upd\",\"CloudWatchLogsLogGroupArn\":\"" + GROUP2
                + "\",\"CloudWatchLogsRoleArn\":\"" + ROLE2 + "\"}").statusCode(200);
        describe("cwl-upd")
                .body("trailList[0].CloudWatchLogsLogGroupArn", equalTo(GROUP2))
                .body("trailList[0].CloudWatchLogsRoleArn", equalTo(ROLE2));
    }

    @Test
    void updateTrailClearsBothCloudWatchLogsSettings() {
        createWithEverything("cwl-clear");

        call("UpdateTrail", "{\"Name\":\"cwl-clear\",\"CloudWatchLogsLogGroupArn\":\"\","
                + "\"CloudWatchLogsRoleArn\":\"\"}").statusCode(200);
        describe("cwl-clear")
                .body("trailList[0].CloudWatchLogsLogGroupArn", nullValue())
                .body("trailList[0].CloudWatchLogsRoleArn", nullValue())
                .body("trailList[0].KmsKeyId", equalTo(KEY));
    }

    @Test
    void updateTrailRefusesAHalfClearedPairAndKeepsTheTrail() {
        createWithEverything("cwl-half");

        call("UpdateTrail", "{\"Name\":\"cwl-half\",\"CloudWatchLogsLogGroupArn\":\"\","
                + "\"CloudWatchLogsRoleArn\":\"" + ROLE2 + "\",\"KmsKeyId\":\"" + KEY2 + "\"}")
                .statusCode(400)
                .body(containsString("InvalidCloudWatchLogsLogGroupArnException"));
        call("UpdateTrail", "{\"Name\":\"cwl-half\",\"CloudWatchLogsLogGroupArn\":\"" + GROUP2
                + "\",\"CloudWatchLogsRoleArn\":\"\",\"KmsKeyId\":\"" + KEY2 + "\"}")
                .statusCode(400)
                .body(containsString("InvalidCloudWatchLogsRoleArnException"));

        describe("cwl-half")
                .body("trailList[0].KmsKeyId", equalTo(KEY))
                .body("trailList[0].CloudWatchLogsLogGroupArn", equalTo(GROUP))
                .body("trailList[0].CloudWatchLogsRoleArn", equalTo(ROLE));
    }
}
