package io.floci.aws.services.s3vectors;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** The logging configuration of a vector bucket, and what PutVectorBucketLogging asks of the bucket it names. */
@QuarkusTest
class S3VectorsLoggingIntegrationTest {

    private final String name = "logs-" + UUID.randomUUID();
    private final S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test",
            Region.US_EAST_1);

    @BeforeEach
    void createVectorBucket() {
        post("CreateVectorBucket", Map.of("vectorBucketName", name)).statusCode(200);
    }

    @AfterEach
    void deleteVectorBucket() {
        post("DeleteVectorBucket", Map.of("vectorBucketName", name)).statusCode(200);
        s3.close();
    }

    @Test
    void loggingIsReturnedUntilAnEmptyStatusTurnsItOff() {
        s3.createBucket(request -> request.bucket(name));
        String enabled = "vectorBucketLoggingStatus.loggingEnabled";
        get().body(enabled, equalTo(null));

        put(status(name, "EventTime")).statusCode(200);

        get().body(enabled + ".targetBucket", equalTo(name)).body(enabled + ".targetPrefix", equalTo(""))
                .body(enabled + ".targetObjectKeyFormat.partitionedPrefix.partitionDateSource", equalTo("EventTime"));
        put(Map.of()).statusCode(200);
        get().body("vectorBucketLoggingStatus", equalTo(Map.of()));
    }

    @Test
    void aTargetBucketThatCannotTakeTheLogsIsRefused() {
        refused(status(name, "EventTime"), "must exist");

        try (S3Client ireland = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test",
                Region.EU_WEST_1)) {
            ireland.createBucket(request -> request.bucket(name + "-eu")
                    .createBucketConfiguration(where -> where.locationConstraint("eu-west-1")));
        }
        refused(status(name + "-eu", "EventTime"), "same AWS Region");

        s3.createBucket(request -> request.bucket(name + "-lock").objectLockEnabledForBucket(true));
        refused(status(name + "-lock", "EventTime"), "Object Lock");

        s3.createBucket(request -> request.bucket(name));
        for (ServerSideEncryption kms : new ServerSideEncryption[] {ServerSideEncryption.AWS_KMS,
                ServerSideEncryption.AWS_KMS_DSSE}) {
            s3.putBucketEncryption(request -> request.bucket(name).serverSideEncryptionConfiguration(encryption ->
                    encryption.rules(rule -> rule.applyServerSideEncryptionByDefault(by -> by.sseAlgorithm(kms)))));
            refused(status(name, "EventTime"), "SSE-KMS");
        }
        get().body("vectorBucketLoggingStatus", equalTo(Map.of()));
    }

    @Test
    void anIncompleteConfigurationIsRefusedAsTheModelSays() {
        post("PutVectorBucketLogging", Map.of("vectorBucketName", name)).statusCode(400)
                .body("fieldList[0].path", equalTo("/vectorBucketLoggingStatus"));
        put(status(name, "Yesterday")).statusCode(400).body("fieldList[0].path", equalTo("/vectorBucketLoggingStatus"
                + "/loggingEnabled/targetObjectKeyFormat/partitionedPrefix/partitionDateSource"));
        put(Map.of("loggingEnabled", Map.of("targetBucket", name))).statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    private void refused(Map<String, Object> status, String requirement) {
        put(status).statusCode(400).body("__type", equalTo("ValidationException"))
                .body("message", containsString(requirement));
    }

    private ValidatableResponse get() {
        return post("GetVectorBucketLogging", Map.of("vectorBucketName", name)).statusCode(200);
    }

    private ValidatableResponse put(Map<String, Object> status) {
        return post("PutVectorBucketLogging", Map.of("vectorBucketName", name, "vectorBucketLoggingStatus", status));
    }

    private static Map<String, Object> status(String target, String dateSource) {
        return Map.of("loggingEnabled", Map.of("targetBucket", target, "targetPrefix", "", "targetObjectKeyFormat",
                Map.of("partitionedPrefix", Map.of("partitionDateSource", dateSource))));
    }

    private static ValidatableResponse post(String operation, Map<String, Object> body) {
        return given().contentType("application/json").body(body).when().post("/" + operation).then();
    }
}
