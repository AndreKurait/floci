package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.JsonNodeFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** The trail of one account, with a key of its own, that delivers to the central bucket of another. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class TrailWithAKeyAndABucketElsewhereIntegrationTest {

    private static final String ACCOUNT = "661100000619";
    private static final String CENTRAL = "661100000620";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String trail = "trail-central-" + System.nanoTime();
    private final String arn = "arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + trail;
    private final String logs = trail + "-logs";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aTrailWithAKeyDeliversToTheBucketOfAnotherAccount() {
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(CENTRAL, "s3"), logs);
        CloudTrailRequests.acceptLogFiles(given().port(baseUri.getPort()).header("Authorization", auth(CENTRAL, "s3")),
                logs);
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT, "kms"), "alias/" + trail);

        create("alias/" + trail).statusCode(400).body("__type", endsWith("InsufficientEncryptionPolicyException"));
        admitCloudTrail(key);
        create("alias/" + trail).statusCode(200).body("KmsKeyId", equalTo(key));
        cleanup.register(() -> cloudTrail("DeleteTrail", "{\"Name\":\"" + trail + "\"}").statusCode(200));

        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ACCOUNT, "s3"), trail + "-own");
        writer.flushNow();
        cloudTrail("GetTrailStatus", "{\"Name\":\"" + trail + "\"}").statusCode(200)
                .body("LatestDeliveryError", nullValue());
        given().port(baseUri.getPort()).header("Authorization", auth(CENTRAL, "s3"))
                .when().get("/" + logs + "?list-type=2").then().statusCode(200)
                .body("ListBucketResult.Contents[0].Key", startsWith("AWSLogs/" + ACCOUNT + "/CloudTrail/"));
    }

    private void admitCloudTrail(String key) {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                  {"Effect":"Allow","Principal":{"Service":"cloudtrail.amazonaws.com"},"Action":"kms:GenerateDataKey*",
                   "Resource":"*","Condition":{"StringEquals":{"aws:SourceArn":"%s"}}}]}""".formatted(ACCOUNT, arn);
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "kms"))
                .header("X-Amz-Target", "TrentService.PutKeyPolicy").contentType("application/x-amz-json-1.1")
                .body(JsonNodeFactory.instance.objectNode().put("KeyId", key).put("PolicyName", "default")
                        .put("Policy", policy).toString().getBytes(StandardCharsets.UTF_8))
                .when().post("/").then().statusCode(200);
    }

    private ValidatableResponse create(String keyId) {
        return cloudTrail("CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + logs
                + "\",\"KmsKeyId\":\"" + keyId + "\"}");
    }

    private ValidatableResponse cloudTrail(String action, String body) {
        return CloudTrailRequests.invokeCloudTrail(auth(ACCOUNT, "cloudtrail"), action, body).then();
    }
}
