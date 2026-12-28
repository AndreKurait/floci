package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.presignedQuery;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * The bucket owner condition covers every object operation and most bucket operations, not only PutObject:
 * a request whose {@code x-amz-expected-bucket-owner} is not the bucket's owner is refused with 403 AccessDenied.
 * Requests here are unsigned, or presigned with a key of the default account, so the bucket's owner is the default
 * account.
 */
@QuarkusTest
class S3ExpectedBucketOwnerIntegrationTest {
    private static final String OWNER = "000000000000";
    private static final String OTHER = "111111111111";
    private static final String EXPECTED = "x-amz-expected-bucket-owner";
    private static final String SOURCE_EXPECTED = "x-amz-source-expected-bucket-owner";

    @Test
    void getObject_otherOwner_403AndRightOwnerServes() {
        String bucket = createBucket("owner-get");
        putObject(bucket, "k.txt", "body");

        given().header(EXPECTED, OTHER).when().get("/" + bucket + "/k.txt")
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().header(EXPECTED, OWNER).when().get("/" + bucket + "/k.txt")
        .then().statusCode(200).body(equalTo("body"));
    }

    @Test
    void headObject_otherOwner_403() {
        String bucket = createBucket("owner-head");
        putObject(bucket, "k.txt", "body");

        given().header(EXPECTED, OTHER).when().head("/" + bucket + "/k.txt").then().statusCode(403);
        given().header(EXPECTED, OWNER).when().head("/" + bucket + "/k.txt").then().statusCode(200);
    }

    @Test
    void deleteObject_otherOwner_403AndTheObjectStays() {
        String bucket = createBucket("owner-delete");
        putObject(bucket, "k.txt", "body");

        given().header(EXPECTED, OTHER).when().delete("/" + bucket + "/k.txt")
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        assertObjectBody(bucket, "k.txt", "body");
    }

    @Test
    void listObjectsV2_otherOwner_403() {
        String bucket = createBucket("owner-list");

        given().header(EXPECTED, OTHER).queryParam("list-type", "2").when().get("/" + bucket)
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().header(EXPECTED, OWNER).queryParam("list-type", "2").when().get("/" + bucket)
        .then().statusCode(200);
    }

    @Test
    void headBucket_otherOwner_403() {
        String bucket = createBucket("owner-headbucket");

        given().header(EXPECTED, OTHER).when().head("/" + bucket).then().statusCode(403);
        given().header(EXPECTED, OWNER).when().head("/" + bucket).then().statusCode(200);
    }

    @Test
    void bucketSubresource_otherOwner_403() {
        String bucket = createBucket("owner-tagging");

        given().header(EXPECTED, OTHER).queryParam("tagging").when().get("/" + bucket)
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void deleteBucket_otherOwner_403AndTheBucketStays() {
        String bucket = createBucket("owner-deletebucket");

        given().header(EXPECTED, OTHER).when().delete("/" + bucket)
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().when().head("/" + bucket).then().statusCode(200);
    }

    @Test
    void createBucketAndListBuckets_ignoreTheExpectedOwner() {
        String bucket = "owner-create-" + UUID.randomUUID().toString().substring(0, 8);

        given().header(EXPECTED, OTHER).when().put("/" + bucket).then().statusCode(200);
        given().header(EXPECTED, OTHER).when().get("/").then().statusCode(200);
    }

    @Test
    void missingBucket_otherOwner_stillNoSuchBucket() {
        String bucket = "owner-missing-" + UUID.randomUUID().toString().substring(0, 8);

        given().header(EXPECTED, OTHER).when().get("/" + bucket + "/k.txt")
        .then().statusCode(404).body("Error.Code", equalTo("NoSuchBucket"));
    }

    /**
     * AWS answers 400 InvalidBucketOwnerAWSAccountID for a value that is no 12-digit account ID, with this message
     * (aws-emulator-evaluation-suite, wire/s3/oc-expected-bucket-owner-guard.json and
     * request-header-refusals-across-operations.json). They send no empty value, which is no account ID either.
     */
    @ParameterizedTest
    @ValueSource(strings = {"not-an-account", "12345678901", ""})
    void ownerThatIsNoAccountId_400InvalidBucketOwnerAWSAccountID(String owner) {
        String bucket = createBucket("owner-malformed");
        putObject(bucket, "k.txt", "body");
        String message = "The value of the expected bucket owner parameter must be an AWS Account ID... ["
                + owner + "]";

        given().header(EXPECTED, owner).when().get("/" + bucket + "/k.txt")
        .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"))
                .body("Error.Message", equalTo(message));
        given().header(EXPECTED, owner).queryParam("ownershipControls").when().get("/" + bucket)
        .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));
        given().header(EXPECTED, owner).body("changed").when().put("/" + bucket + "/k.txt")
        .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));
        assertObjectBody(bucket, "k.txt", "body");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-account", ""})
    void copyObject_sourceOwnerThatIsNoAccountId_400AndNothingCopied(String owner) {
        String bucket = createBucket("owner-copy-malformed");
        putObject(bucket, "src.txt", "source");

        copy(bucket, "src.txt").header(SOURCE_EXPECTED, owner)
        .when().put("/" + bucket + "/dst.txt")
        .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);
    }

    @Test
    void copyObject_otherDestinationOwner_403AndNothingCopied() {
        String bucket = createBucket("owner-copy-dest");
        putObject(bucket, "src.txt", "source");

        copy(bucket, "src.txt").header(EXPECTED, OTHER)
        .when().put("/" + bucket + "/dst.txt")
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);
    }

    @Test
    void copyObject_otherSourceOwner_403AndRightSourceOwnerCopies() {
        String bucket = createBucket("owner-copy-source");
        putObject(bucket, "src.txt", "source");

        copy(bucket, "src.txt").header(SOURCE_EXPECTED, OTHER)
        .when().put("/" + bucket + "/dst.txt")
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);

        copy(bucket, "src.txt").header(SOURCE_EXPECTED, OWNER).header(EXPECTED, OWNER)
        .when().put("/" + bucket + "/dst.txt")
        .then().statusCode(200);
        assertObjectBody(bucket, "dst.txt", "source");
    }

    @Test
    void uploadPartCopy_otherSourceOwner_403AndRightSourceOwnerCopies() {
        String bucket = createBucket("owner-part-copy");
        putObject(bucket, "src.txt", "source");
        String uploadId = given().when().post("/" + bucket + "/big.bin?uploads")
                .then().statusCode(200).extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");

        copy(bucket, "src.txt").header(SOURCE_EXPECTED, OTHER)
        .queryParam("partNumber", 1).queryParam("uploadId", uploadId)
        .when().put("/" + bucket + "/big.bin")
        .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));

        copy(bucket, "src.txt").header(SOURCE_EXPECTED, OWNER)
        .queryParam("partNumber", 1).queryParam("uploadId", uploadId)
        .when().put("/" + bucket + "/big.bin")
        .then().statusCode(200);
    }

    /** The Go and JavaScript SDKs' presigners move the header into the URL's query. */
    @ParameterizedTest
    @CsvSource({"GET,/k.txt", "HEAD,/k.txt", "PUT,/k.txt", "DELETE,/k.txt", "GET,''", "PUT,?tagging", "DELETE,''"})
    void aPresignedUrlThatExpectsAnotherOwnerIsRefusedAndChangesNothing(String method, String path) {
        String bucket = createBucket("owner-presigned");
        putObject(bucket, "k.txt", "body");

        given().urlEncodingEnabled(false).when()
                .request(method, presigned("/" + bucket + path, EXPECTED, OTHER)).then().statusCode(403);
        given().urlEncodingEnabled(false).when().get(presigned("/" + bucket + "/k.txt", EXPECTED, "not-an-account"))
                .then().statusCode(400).body("Error.Code", equalTo("InvalidBucketOwnerAWSAccountID"));

        given().urlEncodingEnabled(false).when().get(presigned("/" + bucket + "/k.txt", EXPECTED, OWNER))
                .then().statusCode(200).body(equalTo("body"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPresignedCopyChecksTheOwnerOfItsSourceBucketToo(boolean part) {
        String bucket = createBucket("owner-presigned-copy");
        putObject(bucket, "src.txt", "source");
        String copy = "/" + bucket + "/dst.txt";
        if (part) {
            copy += "?partNumber=1&uploadId=" + startUpload(copy);
        }

        given().urlEncodingEnabled(false).header("x-amz-copy-source", "/" + bucket + "/src.txt")
                .when().put(presigned(copy, SOURCE_EXPECTED, OTHER)).then().statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Resource", equalTo("/" + bucket + "/src.txt"));
        given().when().head("/" + bucket + "/dst.txt").then().statusCode(404);
        given().urlEncodingEnabled(false).header("x-amz-copy-source", "/" + bucket + "/src.txt")
                .when().put(presigned(copy, SOURCE_EXPECTED, OWNER)).then().statusCode(200);
    }

    /**
     * The signature's own parameters name no sub-resource, whether the owner is sent as a header or beside them. In
     * us-east-1 the owner may create the bucket again.
     */
    @Test
    void aPresignedCreateBucketIgnoresTheExpectedOwner() {
        String bucket = createBucket("owner-presigned-create");

        given().urlEncodingEnabled(false).when().put(presigned("/" + bucket, EXPECTED, OTHER))
                .then().statusCode(200);
        given().urlEncodingEnabled(false).header(EXPECTED, OTHER)
                .when().put("/" + bucket + "?" + presignedQuery("test", "s3")).then().statusCode(200);
    }

    private static String presigned(String path, String name, String value) {
        return path + (path.contains("?") ? "&" : "?") + presignedQuery("test", "s3") + "&" + name + "=" + value;
    }

    private static String startUpload(String object) {
        return given().when().post(object + "?uploads").then().statusCode(200)
                .extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
    }

    @Test
    void refusal_namesTheObjectOrBucketAsItsResource() {
        String bucket = createBucket("owner-resource");
        putObject(bucket, "k.txt", "body");

        given().header(EXPECTED, OTHER).body("new").when().put("/" + bucket + "/new.txt")
        .then().statusCode(403).body("Error.Message", equalTo("Access Denied"))
                .body("Error.Resource", equalTo("/" + bucket + "/new.txt"));
        given().header(EXPECTED, OTHER).when().get("/" + bucket + "/k.txt")
        .then().statusCode(403).body("Error.Resource", equalTo("/" + bucket + "/k.txt"));
        given().header(EXPECTED, OTHER).queryParam("tagging").when().get("/" + bucket)
        .then().statusCode(403).body("Error.Resource", equalTo("/" + bucket));
        copy(bucket, "k.txt").header(SOURCE_EXPECTED, OTHER).when().put("/" + bucket + "/dst.txt")
        .then().statusCode(403).body("Error.Resource", equalTo("/" + bucket + "/k.txt"));
    }

    private static RequestSpecification copy(String bucket, String sourceKey) {
        return given().header("x-amz-copy-source", "/" + bucket + "/" + sourceKey);
    }

    private static String createBucket(String label) {
        String bucket = label + "-" + UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/" + bucket).then().statusCode(200);
        return bucket;
    }

    private static void putObject(String bucket, String key, String body) {
        given().body(body).when().put("/" + bucket + "/" + key).then().statusCode(200);
    }

    private static void assertObjectBody(String bucket, String key, String body) {
        given().when().get("/" + bucket + "/" + key).then().statusCode(200).body(equalTo(body));
    }
}
