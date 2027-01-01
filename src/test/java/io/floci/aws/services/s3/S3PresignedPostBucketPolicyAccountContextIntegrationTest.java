package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.createKmsKeyNamed;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Regression coverage for a presigned POST bucket-policy-only grant where the bucket and the
 * signer both live in a non-default account, distinct from
 * {@code S3PresignedPostIamOnlyEnforcementIntegrationTest}'s identity-policy coverage of the
 * same account-context gap. {@link IamEnforcementFilter#authorizeAdditionalResource(String,
 * String, String)} must resolve the applicable bucket policy under the signing credential's own
 * account context (pushed onto {@code RequestContext} for the duration of that call), or a bucket
 * owned by a non-default account is invisible to it and the grant is silently dropped.
 *
 * <p>{@code global-bucket-namespace} is enabled so bucket resolution (both here and in the
 * eventual object write) does not itself depend on the ambient account, isolating the assertion
 * to the account used for the identity/resource-policy relationship rather than to bucket lookup
 * scoping.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3PresignedPostBucketPolicyAccountContextIntegrationTest {

    private static final String REGION = "us-east-1";
    /** A non-default account, distinct from the configured {@code 000000000000} default. */
    private static final String NON_DEFAULT_ACCOUNT = "222233334444";
    /** The account another account's form is written to. */
    private static final String OWNER_ACCOUNT = "444455556666";
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @Test
    void presignedPostSucceedsForNonDefaultAccountBucketAndSignerWhenOnlyBucketPolicyAllows() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-bp-xacct-" + suffix;
        String userName = "presigned-post-bp-xacct-user-" + suffix;

        createBucketAsRoot(bucket, NON_DEFAULT_ACCOUNT);
        String accessKeyId = createUser(userName, NON_DEFAULT_ACCOUNT);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow",
                   "Principal":{"AWS":"arn:aws:iam::%1$s:user/%2$s"},
                   "Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%3$s/*"}
                ]}""".formatted(NON_DEFAULT_ACCOUNT, userName, bucket), NON_DEFAULT_ACCOUNT);

        given()
                .multiPart("key", "bp-allowed-xacct.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "bp-allowed-xacct.txt",
                        "uploaded via presigned POST".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    /**
     * A form written to another account's bucket, which every account reaches here, needs its signer's policy and the
     * bucket's to allow it, as the signer's PutObject does, and a Deny of the bucket's refuses it.
     */
    @ParameterizedTest
    @CsvSource({"Allow,Allow,204", "Allow,,403", ",Allow,403", "Allow,Deny,403"})
    void presignedPostToAnotherAccountsBucketNeedsBothPolicies(String signers, String buckets, int status) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-both-" + suffix;
        String accessKeyId = createUser("presigned-post-both-user-" + suffix, NON_DEFAULT_ACCOUNT);
        createBucketAsRoot(bucket, OWNER_ACCOUNT);
        if (signers != null) {
            allowPutObject("presigned-post-both-user-" + suffix, bucket);
        }
        if (buckets != null) {
            putBucketPolicy(bucket, putObjectPolicy(buckets, bucket), OWNER_ACCOUNT);
        }

        form(accessKeyId).post("/" + bucket).then().statusCode(status);
        given().header("Authorization", auth(OWNER_ACCOUNT, "s3")).head("/" + bucket + "/posted.txt")
        .then()
                .statusCode(status == 204 ? 200 : 404);
    }

    /**
     * A form signed by another account than the one whose bucket it writes to asks KMS for the key it names as any
     * form does: the bucket is read where the write reads it.
     */
    @Test
    void presignedPostSignedInAnotherAccountNeedsGenerateDataKeyOnTheKeyItNames() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-other-key-" + suffix;
        String userName = "presigned-post-other-key-user-" + suffix;
        String keyArn = createKmsKeyNamed(RestAssured.port, auth(OWNER_ACCOUNT, "kms"), "alias/post-other-" + suffix);
        createBucketAsRoot(bucket, OWNER_ACCOUNT);
        putBucketPolicy(bucket, putObjectPolicy("Allow", bucket), OWNER_ACCOUNT);
        String accessKeyId = createUser(userName, NON_DEFAULT_ACCOUNT);
        allowPutObject(userName, bucket);

        given()
                .multiPart("x-amz-server-side-encryption", "aws:kms")
                .multiPart("x-amz-server-side-encryption-aws-kms-key-id", keyArn)
                .spec(form(accessKeyId))
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", containsString("kms:GenerateDataKey"));
    }

    /** A bucket policy whose one statement gives the signers' account {@code effect} on writing to {@code bucket}. */
    private static String putObjectPolicy(String effect, String bucket) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"%s","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%s/*"}
                ]}""".formatted(effect, NON_DEFAULT_ACCOUNT, bucket);
    }

    private static void allowPutObject(String userName, String bucket) {
        given()
                .formParam("Action", "PutUserPolicy")
                .formParam("UserName", userName)
                .formParam("PolicyName", "AllowPutObject")
                .formParam("PolicyDocument", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}
                        ]}""".formatted(bucket))
                .header("Authorization", auth(NON_DEFAULT_ACCOUNT, "iam"))
        .when()
                .post("/")
        .then()
                .statusCode(200);
    }

    private static RequestSpecification form(String accessKeyId) {
        return given()
                .multiPart("key", "posted.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    private static String presignedCredential(String accessKeyId) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now());
        String dateStamp = amzDate.substring(0, 8);
        return accessKeyId + "/" + dateStamp + "/" + REGION + "/s3/aws4_request";
    }

    private static void createBucketAsRoot(String bucket, String accountId) {
        given()
                .header("Authorization", auth(accountId, "s3"))
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
    }

    private static void putBucketPolicy(String bucket, String policyDocument, String accountId) {
        given()
                .header("Authorization", auth(accountId, "s3"))
                .contentType("application/json")
                .body(policyDocument)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);
    }

    /** Creates the user (and its access key) as root in {@code accountId}. */
    private static String createUser(String userName, String accountId) {
        String authHeader = auth(accountId, "iam");
        given()
                .formParam("Action", "CreateUser")
                .formParam("UserName", userName)
                .header("Authorization", authHeader)
        .when()
                .post("/")
        .then()
                .statusCode(200);

        return given()
                .formParam("Action", "CreateAccessKey")
                .formParam("UserName", userName)
                .header("Authorization", authHeader)
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract()
                .path("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId");
    }

    private static String auth(String accessKeyId, String service) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now()).substring(0, 8);
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + amzDate + "/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
