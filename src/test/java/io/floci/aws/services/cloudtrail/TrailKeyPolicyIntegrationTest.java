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
import tools.jackson.databind.node.JsonNodeFactory;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * CloudTrail encrypts a trail's log files with the trail's AWS KMS key where the key's policy lets it, and creates or
 * updates a trail with a key only then: "If encryption is enabled on a trail, and the KMS key is disabled, or the KMS
 * key policy is not correctly configured for CloudTrail, CloudTrail cannot deliver logs" (CloudTrail user guide,
 * "Configure AWS KMS key policies for CloudTrail").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class TrailKeyPolicyIntegrationTest {

    private static final String ACCOUNT = "661100000618";
    private static final String INSUFFICIENT = "InsufficientEncryptionPolicyException";
    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String GENERATE = "kms:GenerateDataKey*";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String trail = "trail-key-" + System.nanoTime();
    private final String arn = "arn:aws:cloudtrail:us-east-1:" + ACCOUNT + ":trail/" + trail;
    private final String logs = trail + "-logs";
    private final String alias = "alias/" + trail;
    private String key;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createBucketAndKey() {
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ACCOUNT, "s3"), logs);
        CloudTrailRequests.acceptLogFiles(s3(ACCOUNT), logs);
        key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT, "kms"), alias);
    }

    @Test
    void aTrailIsCreatedWithAKeyOnlyWhereTheKeysPolicyLetsCloudTrailUseItForTheTrail() {
        create(alias).statusCode(400).body("__type", endsWith(INSUFFICIENT));

        admit(arn + "-other", DESCRIBE, GENERATE);
        create(alias).statusCode(400).body("__type", endsWith(INSUFFICIENT));
        admit(arn, DESCRIBE);
        create(alias).statusCode(400).body("__type", endsWith(INSUFFICIENT));
        admit(arn, GENERATE);
        create(alias).statusCode(400).body("__type", endsWith(INSUFFICIENT));
        cloudTrail("DescribeTrails", "{}").statusCode(200).body("trailList.Name", equalTo(List.of()));

        admit(arn, DESCRIBE, GENERATE);
        create(alias).statusCode(200).body("KmsKeyId", equalTo(key));
    }

    @Test
    void aTrailIsCreatedOnlyWithAnEnabledKeyOfTheBucketsRegion() {
        create(alias + "-none").statusCode(400).body("__type", endsWith("KmsKeyNotFoundException"));
        String elsewhere = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(),
                auth(ACCOUNT, "eu-west-1", "kms"), alias + "-elsewhere");
        create(elsewhere).statusCode(400).body("__type", endsWith("KmsKeyNotFoundException"));

        admit(arn, DESCRIBE, GENERATE);
        kms("DisableKey", "{\"KeyId\":\"" + key + "\"}");
        create(key).statusCode(400).body("__type", endsWith("KmsException"));

        kms("EnableKey", "{\"KeyId\":\"" + key + "\"}");
        create(key.substring(key.lastIndexOf('/') + 1)).statusCode(200).body("KmsKeyId", equalTo(key));
    }

    @Test
    void aBucketWithAnS3BucketKeyAsksForPermissionToDecryptToo() {
        s3(ACCOUNT).queryParam("encryption", "").body("<ServerSideEncryptionConfiguration><Rule>"
                        + "<ApplyServerSideEncryptionByDefault><SSEAlgorithm>aws:kms</SSEAlgorithm>"
                        + "</ApplyServerSideEncryptionByDefault><BucketKeyEnabled>true</BucketKeyEnabled></Rule>"
                        + "</ServerSideEncryptionConfiguration>")
                .put("/" + logs).then().statusCode(200);

        admit(arn, DESCRIBE, GENERATE);
        create(alias).statusCode(400).body("__type", endsWith(INSUFFICIENT));
        admit(arn, DESCRIBE, GENERATE, "kms:Decrypt");
        create(alias).statusCode(200);
    }

    @Test
    void aTrailIsGivenAKeyOnlyWhereTheKeysPolicyLetsCloudTrailUseIt() {
        create(null).statusCode(200).body("KmsKeyId", nullValue());

        update(alias).statusCode(400).body("__type", endsWith(INSUFFICIENT));
        cloudTrail("GetTrail", "{\"Name\":\"" + trail + "\"}").statusCode(200).body("Trail.KmsKeyId", nullValue());

        admit(arn, DESCRIBE, GENERATE);
        update(alias).statusCode(200).body("KmsKeyId", equalTo(key));
        update("").statusCode(200).body("KmsKeyId", nullValue());
    }

    @Test
    void logFilesAreEncryptedWithTheTrailsKeyWhileItsPolicyLetsCloudTrailUseIt() throws IOException {
        admit(arn, DESCRIBE, GENERATE);
        create(alias).statusCode(200);
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);

        admit(arn + "-other", DESCRIBE, GENERATE);
        tagBucket();
        writer.flushNow();
        status().body("LatestDeliveryError", startsWith("AccessDenied"));
        assertEquals(List.of(), CloudTrailLogFiles.records(logs, auth(ACCOUNT, "s3")));

        admit(arn, DESCRIBE, GENERATE);
        kms("DisableKey", "{\"KeyId\":\"" + key + "\"}");
        writer.flushNow();
        status().body("LatestDeliveryError", startsWith("KMS.DisabledException"));

        kms("EnableKey", "{\"KeyId\":\"" + key + "\"}");
        writer.flushNow();
        status().body("LatestDeliveryError", nullValue());
        s3(ACCOUNT).get("/" + logs + "/" + logFile()).then().statusCode(200)
                .header("x-amz-server-side-encryption", equalTo("aws:kms"))
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(key));
        assertFalse(CloudTrailLogFiles.records(logs, auth(ACCOUNT, "s3")).isEmpty());
    }

    /** "Users who have encrypt permissions but no decrypt permissions cannot read encrypted logs" (the same page). */
    @Test
    void aLogFileIsReadOnlyWithPermissionToDecryptItForTheTrail() {
        admit(arn, DESCRIBE, GENERATE);
        create(alias).statusCode(200);
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);
        tagBucket();
        writer.flushNow();
        String file = logFile();
        String reader = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), trail)
                .accessKeyId();
        String read = statement("Allow", "s3:GetObject", "arn:aws:s3:::" + logs + "/*");

        allow(read);
        s3(reader).get("/" + logs + "/" + file).then().statusCode(403);

        allow(read + "," + decrypt(arn + "-other"));
        s3(reader).get("/" + logs + "/" + file).then().statusCode(403);

        allow(read + "," + decrypt(arn));
        s3(reader).get("/" + logs + "/" + file).then().statusCode(200);
    }

    /** What a bucket's policy asks of the encryption is asked of the log files as they are sent. */
    @Test
    void aBucketTakingObjectsUnderOneKeyTakesTheLogFilesOfATrailWithThatKey() {
        admit(arn, DESCRIBE, GENERATE);
        s3(ACCOUNT).queryParam("policy", "").body(policyOf("""
                {"Effect":"Allow","Principal":{"Service":"cloudtrail.amazonaws.com"},"Action":"s3:GetBucketAcl",
                 "Resource":"arn:aws:s3:::%1$s"},
                {"Effect":"Allow","Principal":{"Service":"cloudtrail.amazonaws.com"},"Action":"s3:PutObject",
                 "Resource":"arn:aws:s3:::%1$s/*","Condition":{"StringEquals":{
                   "s3:x-amz-server-side-encryption":"aws:kms",
                   "s3:x-amz-server-side-encryption-aws-kms-key-id":"%2$s"}}}""".formatted(logs, key)))
                .put("/" + logs).then().statusCode(200);

        create(null).statusCode(400).body("__type", endsWith("InsufficientS3BucketPolicyException"));
        create(alias).statusCode(200);
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}").statusCode(200);
        tagBucket();
        writer.flushNow();

        status().body("LatestDeliveryError", nullValue());
        s3(ACCOUNT).get("/" + logs + "/" + logFile()).then().statusCode(200);
    }

    private ValidatableResponse create(String keyId) {
        ValidatableResponse created = cloudTrail("CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + logs
                + "\"" + (keyId == null ? "" : ",\"KmsKeyId\":\"" + keyId + "\"") + "}");
        if (created.extract().statusCode() == 200) {
            cleanup.register(() -> cloudTrail("DeleteTrail", "{\"Name\":\"" + trail + "\"}").statusCode(200));
        }
        return created;
    }

    private ValidatableResponse update(String keyId) {
        return cloudTrail("UpdateTrail", "{\"Name\":\"" + trail + "\",\"KmsKeyId\":\"" + keyId + "\"}");
    }

    private ValidatableResponse status() {
        return cloudTrail("GetTrailStatus", "{\"Name\":\"" + trail + "\"}").statusCode(200);
    }

    private ValidatableResponse cloudTrail(String action, String body) {
        return CloudTrailRequests.invokeCloudTrail(auth(ACCOUNT, "cloudtrail"), action, body).then();
    }

    /** A management event for the trail's next log file. */
    private void tagBucket() {
        s3(ACCOUNT).queryParam("tagging", "")
                .body("<Tagging><TagSet><Tag><Key>a</Key><Value>b</Value></Tag></TagSet></Tagging>")
                .put("/" + logs).then().statusCode(204);
    }

    private String logFile() {
        String file = s3(ACCOUNT).get("/" + logs + "?list-type=2").then().statusCode(200).extract().xmlPath()
                .getString("ListBucketResult.Contents[0].Key");
        assertFalse(file.isEmpty());
        return file;
    }

    /** Gives the key the statements AWS documents, for the use {@code sourceArn} makes of it, beside its account's. */
    private void admit(String sourceArn, String... actions) {
        StringBuilder statements = new StringBuilder("""
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                .formatted(ACCOUNT));
        for (String action : actions) {
            statements.append("""
                    ,{"Effect":"Allow","Principal":{"Service":"cloudtrail.amazonaws.com"},"Action":"%s","Resource":"*",
                      "Condition":{"StringEquals":{"aws:SourceArn":"%s"}%s}}""".formatted(action, sourceArn,
                    GENERATE.equals(action) ? """
                            ,"StringLike":{"kms:EncryptionContext:aws:cloudtrail:arn":
                              "arn:aws:cloudtrail:*:%s:trail/*"}""".formatted(ACCOUNT) : ""));
        }
        kms("PutKeyPolicy", JsonNodeFactory.instance.objectNode().put("KeyId", key).put("PolicyName", "default")
                .put("Policy", policyOf(statements.toString())).toString());
    }

    private String decrypt(String trailArn) {
        return """
                {"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s","Condition":{"StringEquals":{
                  "kms:EncryptionContext:aws:cloudtrail:arn":"%s"}}}""".formatted(key, trailArn);
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), trail, "own", policyOf(statements));
    }

    private void kms(String action, String body) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "kms"))
                .header("X-Amz-Target", "TrentService." + action).contentType("application/x-amz-json-1.1")
                .body(body.getBytes(StandardCharsets.UTF_8)).when().post("/").then().statusCode(200);
    }

    private RequestSpecification s3(String accessKeyId) {
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKeyId, "s3"));
    }
}
