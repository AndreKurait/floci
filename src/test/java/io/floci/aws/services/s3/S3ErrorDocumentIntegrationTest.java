package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3control.S3ControlClient;

import java.util.function.Function;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each error of S3 ends with the request's ID and the {@code HostId}, S3's extended request ID, and each of S3 Control
 * with the two behind its {@code <Error>}, whichever part of the service refuses the request. They are the IDs the
 * response's headers carry.
 */
@QuarkusTest
class S3ErrorDocumentIntegrationTest {

    private static final String BUCKET = "error-document-bucket";
    private static final String ACCOUNT = "000000000000";
    private static final String EU_WEST_1_AUTH = "AWS4-HMAC-SHA256 Credential=test/20260215/eu-west-1/s3/aws4_request";

    @BeforeEach
    void createBucket() {
        given().put("/" + BUCKET).then().statusCode(200);
        given().body("data").put("/" + BUCKET + "/key").then().statusCode(200);
    }

    @AfterEach
    void deleteBucket() {
        given().delete("/" + BUCKET + "/key").then().statusCode(204);
        given().delete("/" + BUCKET).then().statusCode(204);
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
                refusal("a missing bucket", 404, "NoSuchBucket", request -> request.get("/error-document-missing")),
                refusal("a missing object", 404, "NoSuchKey", request -> request.get("/" + BUCKET + "/missing")),
                refusal("a range past the object", 416, "InvalidRange",
                        request -> request.header("Range", "bytes=10-20").get("/" + BUCKET + "/key")),
                refusal("a part the object lacks", 416, "InvalidPartNumber",
                        request -> request.get("/" + BUCKET + "/key?partNumber=2")),
                refusal("a preflight no rule allows", 403, "CORSResponse",
                        request -> request.header("Origin", "http://localhost:3000")
                                .header("Access-Control-Request-Method", "GET").options("/" + BUCKET + "/key")),
                refusal("a presigned URL without its other parameters", 400, "AuthorizationQueryParametersError",
                        request -> request.get("/" + BUCKET + "/key?X-Amz-Algorithm=AWS4-HMAC-SHA256")),
                refusal("a bucket of another Region", 301, "PermanentRedirect",
                        request -> request.redirects().follow(false).header("Authorization", EU_WEST_1_AUTH)
                                .get("/" + BUCKET)),
                refusal("an access point that does not exist", 404, "NoSuchAccessPoint",
                        request -> request.header("Host", accessPointHost("error-document-none")).get("/key")),
                refusal("a path no bucket can have", 400, "InvalidBucketName",
                        request -> request.get("/_dlm/policies")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void anErrorEndsWithTheRequestsTwoIds(String reason, int status, String code,
                                          Function<RequestSpecification, Response> call) {
        assertEndsWithBothIds(call.apply(given().urlEncodingEnabled(false)), status, code, "</Error>");
    }

    @Test
    void anOperationAnAccessPointDoesNotServeEndsWithTheRequestsTwoIds() {
        String accessPoint = "error-document-point";
        given().contentType("application/xml").header("x-amz-account-id", ACCOUNT)
                .body("<CreateAccessPointRequest xmlns=\"http://awss3control.amazonaws.com/doc/2018-08-20/\"><Bucket>"
                        + BUCKET + "</Bucket></CreateAccessPointRequest>")
                .put("/v20180820/accesspoint/" + accessPoint).then().statusCode(200);
        try {
            assertEndsWithBothIds(given().header("Host", accessPointHost(accessPoint)).get("/?abac"), 400,
                    "InvalidRequest", "</Error>");
            assertEndsWithBothIds(given().header("Host", accessPointHost(accessPoint)).delete("/"), 405,
                    "MethodNotAllowed", "</Error>");
        } finally {
            given().header("x-amz-account-id", ACCOUNT).delete("/v20180820/accesspoint/" + accessPoint)
                    .then().statusCode(200);
        }
    }

    @Test
    void anErrorOfS3ControlHasTheTwoIdsBehindItsError() {
        Response response = given().header("x-amz-account-id", ACCOUNT)
                .get("/v20180820/accesspoint/error-document-none");

        assertEndsWithBothIds(response, 404, "NoSuchAccessPoint", "</ErrorResponse>");
        assertTrue(response.asString().contains("</Error><RequestId>"), response.asString());
        assertEquals(1, response.asString().split("<RequestId>", -1).length - 1, response.asString());
    }

    @Test
    void aHeadOfAMissingBucketHasTheErrorsContentTypeAndNoBody() {
        given().head("/error-document-missing").then().statusCode(404).contentType("application/xml")
                .body(emptyString());
    }

    @Test
    void theSdkReadsAnErrorOfS3AndOneOfS3Control() {
        try (S3Client s3 = S3TestClients.pathStyle();
             S3ControlClient control = AwsTestClients.create(S3ControlClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            AwsServiceException missingBucket = AwsSdkErrors.assertAwsError("NoSuchBucket", 404,
                    "The specified bucket does not exist",
                    () -> s3.getBucketTagging(request -> request.bucket("error-document-missing")));
            assertEquals(missingBucket.requestId(), missingBucket.extendedRequestId());

            AwsServiceException missingAccessPoint = AwsSdkErrors.assertAwsError("NoSuchAccessPoint", 404,
                    "The specified accesspoint does not exist",
                    () -> control.getAccessPoint(request -> request.accountId(ACCOUNT).name("error-document-none")));
            assertEquals(missingAccessPoint.requestId(), missingAccessPoint.extendedRequestId());
        }
    }

    /** The error {@code code} with {@code status}, whose body closes with the IDs of the response's headers. */
    static void assertEndsWithBothIds(Response response, int status, String code, String end) {
        String body = response.asString();
        assertEquals(status, response.statusCode(), body);
        assertTrue(body.contains("<Error><Code>" + code + "</Code><Message>"), body);
        assertTrue(body.endsWith("<RequestId>" + response.header("x-amz-request-id") + "</RequestId><HostId>"
                + response.header("x-amz-id-2") + "</HostId>" + end), body);
    }

    private static Arguments refusal(String reason, int status, String code,
                                     Function<RequestSpecification, Response> call) {
        return Arguments.of(reason, status, code, call);
    }

    private static String accessPointHost(String accessPoint) {
        return accessPoint + "-" + ACCOUNT + ".s3-accesspoint.us-east-1.localhost";
    }
}
