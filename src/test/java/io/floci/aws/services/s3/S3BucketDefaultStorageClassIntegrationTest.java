package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Object;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A bucket's default storage class, which PutBucketDefaultStorageClass sets and GetBucketDefaultStorageClass reads:
 * {@code STANDARD} until set, any value but {@code STANDARD} and {@code INTELLIGENT_TIERING} refused, and the class an
 * object takes when its write names none (PutObject, CopyObject, CreateMultipartUpload), an object that names one or
 * that was stored before keeping its own.
 */
@QuarkusTest
class S3BucketDefaultStorageClassIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MALFORMED =
            "The XML you provided was not well-formed or did not validate against our published schema";

    private final String bucket = "dsc-" + Long.toString(System.nanoTime(), 36);
    private S3Client s3;

    @BeforeEach
    void client() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void deleteBucket() {
        for (S3Object object : s3.listObjectsV2(request -> request.bucket(bucket)).contents()) {
            s3.deleteObject(request -> request.bucket(bucket).key(object.key()));
        }
        s3.deleteBucket(request -> request.bucket(bucket));
        s3.close();
    }

    @Test
    void aBucketsDefaultStorageClassIsStandardUntilSetAndRoundTrips() {
        s3.createBucket(request -> request.bucket(bucket));

        assertEquals("STANDARD", defaultClass());
        setDefaultClass("INTELLIGENT_TIERING");
        assertEquals("INTELLIGENT_TIERING", defaultClass());
        setDefaultClass("STANDARD");
        assertEquals("STANDARD", defaultClass());
    }

    @Test
    void aValueOtherThanStandardOrIntelligentTieringIsRefusedAndTheClassKept() {
        s3.createBucket(request -> request.bucket(bucket));
        setDefaultClass("INTELLIGENT_TIERING");

        for (String body : new String[] {
            document("STANDARD_IA"), document("standard"), document(""), document("GLACIER"),
            "<DefaultStorageClassConfiguration/>", "not xml",
        }) {
            given().queryParam("default-storage-class", "").contentType("application/xml").body(body)
                    .when().put("/" + bucket)
                    .then().statusCode(400)
                    .body("Error.Code", equalTo("MalformedXML"), "Error.Message", equalTo(MALFORMED));
        }
        given().queryParam("default-storage-class", "").contentType("application/xml")
                .when().put("/" + bucket)
                .then().statusCode(400).body("Error.Code", equalTo("MissingRequestBodyError"));
        assertEquals("INTELLIGENT_TIERING", defaultClass());
    }

    @Test
    void anObjectWrittenWithoutAClassTakesTheDefaultAndOneThatNamesAClassKeepsIt() {
        s3.createBucket(request -> request.bucket(bucket));
        put("before", null);
        setDefaultClass("INTELLIGENT_TIERING");

        put("plain", null);
        put("named", "STANDARD_IA");
        put("standard", "STANDARD");

        assertEquals("STANDARD", classOf("before"));
        assertEquals("INTELLIGENT_TIERING", classOf("plain"));
        assertEquals("STANDARD_IA", classOf("named"));
        assertEquals("STANDARD", classOf("standard"));

        setDefaultClass("STANDARD");
        put("after", null);
        assertEquals("STANDARD", classOf("after"));
        assertEquals("INTELLIGENT_TIERING", classOf("plain"));
    }

    @Test
    void aCopyAndAMultipartUploadWithoutAClassTakeTheDefault() {
        s3.createBucket(request -> request.bucket(bucket));
        put("source", "STANDARD_IA");
        setDefaultClass("INTELLIGENT_TIERING");

        s3.copyObject(request -> request.sourceBucket(bucket).sourceKey("source")
                .destinationBucket(bucket).destinationKey("copy"));
        String uploadId = s3.createMultipartUpload(request -> request.bucket(bucket).key("assembled")).uploadId();
        String etag = s3.uploadPart(request -> request.bucket(bucket).key("assembled").uploadId(uploadId).partNumber(1),
                RequestBody.fromString("part")).eTag();
        s3.completeMultipartUpload(request -> request.bucket(bucket).key("assembled").uploadId(uploadId)
                .multipartUpload(CompletedMultipartUpload.builder()
                        .parts(CompletedPart.builder().partNumber(1).eTag(etag).build()).build()));

        assertEquals("STANDARD_IA", classOf("source"));
        assertEquals("INTELLIGENT_TIERING", classOf("copy"));
        assertEquals("INTELLIGENT_TIERING", classOf("assembled"));
    }

    @Test
    void theDefaultStorageClassOfNoBucketIsRefused() {
        given().queryParam("default-storage-class", "")
                .when().get("/" + bucket)
                .then().statusCode(404).body("Error.Code", equalTo("NoSuchBucket"));
        given().queryParam("default-storage-class", "").contentType("application/xml").body(document("STANDARD"))
                .when().put("/" + bucket)
                .then().statusCode(404).body("Error.Code", equalTo("NoSuchBucket"));
        s3.createBucket(request -> request.bucket(bucket));
    }

    private void setDefaultClass(String storageClass) {
        given().queryParam("default-storage-class", "").contentType("application/xml").body(document(storageClass))
                .when().put("/" + bucket)
                .then().statusCode(200);
    }

    private String defaultClass() {
        return given().queryParam("default-storage-class", "")
                .when().get("/" + bucket)
                .then().statusCode(200)
                .extract().xmlPath().getString("DefaultStorageClassConfiguration.DefaultStorageClass");
    }

    private void put(String key, String storageClass) {
        s3.putObject(request -> request.bucket(bucket).key(key).storageClass(storageClass), RequestBody.fromString(key));
    }

    private String classOf(String key) {
        return s3.headObject(request -> request.bucket(bucket).key(key)).storageClassAsString();
    }

    private static String document(String storageClass) {
        return "<DefaultStorageClassConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<DefaultStorageClass>" + storageClass + "</DefaultStorageClass></DefaultStorageClassConfiguration>";
    }
}
