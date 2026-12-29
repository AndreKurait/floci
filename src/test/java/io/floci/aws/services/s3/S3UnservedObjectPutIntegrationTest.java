package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** A PUT on an object's sub-resource that Floci doesn't serve is refused, and never stored as the object itself. */
@QuarkusTest
class S3UnservedObjectPutIntegrationTest {

    private static final Set<String> SERVED = Set.of("acl", "annotation", "legal-hold", "retention", "tagging");
    private static final String KEY = "kept.txt";
    private static final String CONTENT = "hello";
    private static final String E_TAG = "\"5d41402abc4b2a76b9719d911017c592\"";

    private String bucket;

    @BeforeEach
    void anObject() {
        bucket = "unserved-puts-" + UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/" + bucket).then().statusCode(200);
        given().body(CONTENT).when().put("/" + bucket + "/" + KEY).then().statusCode(200).header("ETag", E_TAG);
    }

    static Stream<String> unserved() {
        return S3BucketSubresources.ofObjects().names().stream().filter(name -> !SERVED.contains(name));
    }

    @ParameterizedTest
    @MethodSource("unserved")
    void anUnservedSubresourceStoresNothing(String subresource) {
        boolean defined = !S3BucketSubresources.ofObjects().operations("PUT", subresource).isEmpty();
        assertRefused(given().body("other"), subresource, defined ? 501 : 405,
                defined ? "NotImplemented" : "MethodNotAllowed", defined
                        ? "A query parameter you provided implies functionality that is not implemented"
                        : "The specified method is not allowed against this resource.",
                defined ? "QueryParameter" : "Method", defined ? subresource : "PUT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"encryption", "encryption&versionId=null", "encryption&x-id=UpdateObjectEncryption"})
    void anUpdateOfTheEncryptionKeepsTheObject(String query) {
        assertRefused(given().contentType("application/xml").body("""
                        <ObjectEncryption><SSE-KMS><KMSKeyArn>arn:aws:kms:us-east-1:111122223333:key/\
                        5c1d2e3f-4a5b-4c6d-8e7f-90a1b2c3d4e5</KMSKeyArn></SSE-KMS></ObjectEncryption>"""),
                query, 501, "NotImplemented",
                "A query parameter you provided implies functionality that is not implemented",
                "QueryParameter", "encryption");
    }

    @Test
    void aRenameKeepsBothObjects() {
        given().body("source").when().put("/" + bucket + "/source.txt").then().statusCode(200);
        assertRefused(given().header("x-amz-rename-source", "source.txt"), "renameObject", 501, "NotImplemented",
                "A header you provided implies functionality that is not implemented",
                "Header", "x-amz-rename-source");
        given().when().get("/" + bucket + "/source.txt").then().statusCode(200).body(equalTo("source"));
    }

    @Test
    void aGetOfAPartIsNotAnsweredWithTheListOfTheParts() {
        given().when().get("/" + bucket + "/" + KEY + "?part&partNumber=1&uploadId=u1").then().statusCode(501)
                .body("Error.Code", equalTo("NotImplemented"))
                .body("Error.QueryParameter", equalTo("part"));
    }

    /** As recorded in subresource-deletes-torrents-and-delete-markers of the AWS emulator evaluation suite. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "torrent|405|MethodNotAllowed|The specified method is not allowed against this resource."
                    + "|ResourceType|TORRENT",
            "torrent&versionId=null|400|InvalidArgument|This operation does not accept a version-id."
                    + "|ArgumentValue|null",
            "torrent&versionId=null&partNumber=1|400|InvalidArgument"
                    + "|Conflicting query string parameters: partNumber, torrent|ArgumentValue|partNumber"})
    void aTorrentIsRefused(String query, int status, String code, String message, String member, String value) {
        for (String key : List.of(KEY, "missing.txt")) {
            given().when().get("/" + bucket + "/" + key + "?" + query).then().statusCode(status)
                    .body("Error.Code", equalTo(code))
                    .body("Error.Message", equalTo(message))
                    .body("Error." + member, equalTo(value));
        }
        given().when().get("/no-" + bucket + "/" + KEY + "?" + query).then().statusCode(status == 405 ? 404 : status)
                .body("Error.Code", equalTo(status == 405 ? "NoSuchBucket" : code));
    }

    /** As recorded there and in get-object-two-subresources, whatever the order the request names the two in. */
    @ParameterizedTest
    @CsvSource({"acl&tagging,acl,tagging", "tagging&acl,acl,tagging", "tagging&partNumber=1,partNumber,tagging",
            "torrent&partNumber=abc,partNumber,torrent"})
    void parametersThatConflictAreRefusedBeforeTheBucketIsLookedUp(String query, String first, String second) {
        for (String path : List.of(bucket + "/" + KEY, bucket + "/missing.txt", "no-" + bucket + "/" + KEY)) {
            given().when().get("/" + path + "?" + query).then().statusCode(400)
                    .body("Error.Code", equalTo("InvalidArgument"))
                    .body("Error.Message", equalTo("Conflicting query string parameters: " + first + ", " + second))
                    .body("Error.ArgumentName", equalTo("ResourceType"))
                    .body("Error.ArgumentValue", equalTo(first));
        }
    }

    /** Asserts the refusal for a key that is there, which keeps its object, and for one that isn't, which gets none. */
    private void assertRefused(RequestSpecification request, String query, int status, String code, String message,
                               String member, String value) {
        for (String key : new String[] {KEY, "missing.txt"}) {
            given().spec(request).when().put("/" + bucket + "/" + key + "?" + query)
                    .then().statusCode(status)
                    .body("Error.Code", equalTo(code))
                    .body("Error.Message", equalTo(message))
                    .body("Error." + member, equalTo(value));
        }
        given().when().get("/" + bucket + "/" + KEY).then().statusCode(200).header("ETag", E_TAG)
                .body(equalTo(CONTENT));
        given().when().head("/" + bucket + "/missing.txt").then().statusCode(404);
    }
}
