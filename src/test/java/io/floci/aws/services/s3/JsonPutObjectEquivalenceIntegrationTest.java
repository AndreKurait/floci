package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.model.ChecksumAlgorithm;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a state machine's {@code s3:putObject} task stores for its members is what the S3 endpoint stores for the same
 * request sent as headers, and what the task refuses the endpoint refuses with the same error.
 */
@QuarkusTest
class JsonPutObjectEquivalenceIntegrationTest {

    private static final byte[] BODY = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

    @Inject
    S3Service s3Service;

    @Inject
    KmsService kms;

    private String bucket;
    private String kmsKeyArn;

    @BeforeEach
    void createBucket() {
        bucket = newBucket();
        s3Service.deletePublicAccessBlock(bucket);
        kmsKeyArn = kms.createKey("json put equivalence", "us-east-1").getArn();
    }

    /** A bucket with Object Lock that takes ACLs and, as a new bucket does, blocks public ones. */
    private static String newBucket() {
        String name = "json-put-" + UUID.randomUUID().toString().substring(0, 8);
        given()
                .header("x-amz-bucket-object-lock-enabled", "true")
                .header("x-amz-object-ownership", "ObjectWriter")
        .when()
                .put("/" + name)
        .then()
                .statusCode(200);
        return name;
    }

    /** Sends its Content-Type as written: RestAssured would add a charset to it, which the object then keeps. */
    private RequestSpecification direct() {
        return given()
                .config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .body(BODY);
    }

    private S3Object taskPut(String key, ObjectNode members) {
        return JsonPutObject.put(s3Service, SentRequest.json(members), bucket, key, BODY, null);
    }

    private static ObjectNode members() {
        return JacksonConfig.jsonMapper().createObjectNode();
    }

    /** What an object keeps of the request that wrote it: everything but its key, time and version. */
    private static String stored(S3Object object) {
        return String.join("\n",
                "type=" + object.getContentType(),
                "encoding=" + object.getContentEncoding(),
                "disposition=" + object.getContentDisposition(),
                "cache=" + object.getCacheControl(),
                "redirect=" + object.getWebsiteRedirectLocation(),
                "class=" + object.getStorageClass(),
                "sse=" + object.getServerSideEncryption(),
                "kms=" + object.getSseKmsKeyId(),
                "bucketKey=" + object.isBucketKeyEnabled(),
                "context=" + object.getSseKmsEncryptionContext(),
                "acl=" + object.getAcl(),
                "tags=" + object.getTags(),
                "lock=" + object.getObjectLockMode() + " " + object.getRetainUntilDate() + " "
                        + object.getLegalHoldStatus(),
                "metadata=" + object.getMetadata(),
                "size=" + object.getSize(),
                "etag=" + object.getETag(),
                "sha256=" + object.getChecksum().getChecksumSHA256(),
                "checksumType=" + object.getChecksum().getChecksumType());
    }

    @Test
    void aTaskPutStoresWhatTheSameHeadersStore() throws NoSuchAlgorithmException {
        String sha256 = ChecksumAlgorithm.SHA256.compute(BODY);
        String md5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(BODY));
        String context = Base64.getEncoder().encodeToString("{\"purpose\":\"test\"}".getBytes(StandardCharsets.UTF_8));
        String until = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
        String everyone = "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\"";

        direct()
                .header("Content-Type", "application/json")
                .header("Content-Encoding", "identity")
                .header("Content-Disposition", "inline")
                .header("Cache-Control", "max-age=60")
                .header("Content-MD5", md5)
                .header("x-amz-website-redirect-location", "/other.json")
                .header("x-amz-storage-class", "STANDARD_IA")
                .header("x-amz-server-side-encryption", "aws:kms")
                .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyArn)
                .header("x-amz-server-side-encryption-bucket-key-enabled", "true")
                .header("x-amz-server-side-encryption-context", context)
                .header("x-amz-grant-read", everyone)
                .header("x-amz-grant-read-acp", everyone)
                .header("x-amz-tagging", "team=data&env=dev")
                .header("x-amz-object-lock-mode", "GOVERNANCE")
                .header("x-amz-object-lock-retain-until-date", until)
                .header("x-amz-object-lock-legal-hold", "ON")
                .header("x-amz-meta-team", "data")
                .header("x-amz-meta-run-id", "42")
                .header("x-amz-sdk-checksum-algorithm", "SHA256")
                .header("x-amz-checksum-sha256", sha256)
        .when()
                .put("/" + bucket + "/by-headers")
        .then()
                .statusCode(200);

        ObjectNode task = members();
        task.put("ContentType", "application/json");
        task.put("ContentEncoding", "identity");
        task.put("ContentDisposition", "inline");
        task.put("CacheControl", "max-age=60");
        task.put("ContentMD5", md5);
        task.put("WebsiteRedirectLocation", "/other.json");
        task.put("StorageClass", "STANDARD_IA");
        task.put("ServerSideEncryption", "aws:kms");
        task.put("SSEKMSKeyId", kmsKeyArn);
        task.put("BucketKeyEnabled", true);
        task.put("SSEKMSEncryptionContext", context);
        task.put("GrantRead", everyone);
        task.put("GrantReadACP", everyone);
        task.put("Tagging", "team=data&env=dev");
        task.put("ObjectLockMode", "GOVERNANCE");
        task.put("ObjectLockRetainUntilDate", until);
        task.put("ObjectLockLegalHoldStatus", "ON");
        task.putObject("Metadata").put("team", "data").put("Run-Id", "42");
        task.put("ChecksumAlgorithm", "SHA256");
        task.put("ChecksumSHA256", sha256);
        taskPut("by-task", task);

        S3Object byHeaders = s3Service.getObject(bucket, "by-headers");
        S3Object byTask = s3Service.getObject(bucket, "by-task");
        assertNotNull(byTask.getAcl());
        assertEquals(stored(byHeaders), stored(byTask));
    }

    @Test
    void aPublicAclIsRefusedByTheTaskWhereBlockPublicAclsRefusesItFromTheHeader() {
        String blocking = newBucket();
        Response refusedByHeader = direct().header("x-amz-acl", "public-read").when()
                .put("/" + blocking + "/by-headers");
        assertEquals(403, refusedByHeader.statusCode());

        ObjectNode task = members();
        task.put("ACL", "public-read");
        AwsException refusedByTask = assertThrows(AwsException.class,
                () -> JsonPutObject.put(s3Service, SentRequest.json(task), blocking, "by-task", BODY, null));

        assertEquals(refusedByHeader.xmlPath().getString("Error.Code"), refusedByTask.getErrorCode());
        assertEquals(403, refusedByTask.getHttpStatus());
        assertThrows(AwsException.class, () -> s3Service.getObject(blocking, "by-task"));
    }

    @Test
    void anExpectedBucketOwnerThatOwnsTheBucketStoresTheObjectFromTheHeaderAndTheTask() {
        direct().header("x-amz-expected-bucket-owner", "000000000000").when()
                .put("/" + bucket + "/by-headers")
        .then()
                .statusCode(200);

        ObjectNode task = members();
        task.put("ExpectedBucketOwner", "000000000000");
        taskPut("by-task", task);

        assertEquals(stored(s3Service.getObject(bucket, "by-headers")), stored(s3Service.getObject(bucket, "by-task")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "x-amz-object-lock-mode|GOVERNANCE|ObjectLockMode",
            "x-amz-object-lock-retain-until-date|2099-01-01T00:00:00Z|ObjectLockRetainUntilDate",
            "x-amz-object-lock-legal-hold|on|ObjectLockLegalHoldStatus",
            "If-None-Match|\"0123456789abcdef0123456789abcdef\"|IfNoneMatch",
            "If-Match|*|IfMatch",
            "x-amz-sdk-checksum-algorithm|SHA512|ChecksumAlgorithm",
            "x-amz-server-side-encryption-aws-kms-key-id|1234abcd-12ab-34cd-56ef-1234567890ab|SSEKMSKeyId",
            "x-amz-server-side-encryption-customer-algorithm|AES256|SSECustomerAlgorithm",
            "x-amz-tagging|a=1&a=2|Tagging",
            "x-amz-website-redirect-location|elsewhere|WebsiteRedirectLocation",
            "x-amz-expected-bucket-owner|111122223333|ExpectedBucketOwner",
            "Content-MD5|AAAA|ContentMD5"})
    void aTaskPutRefusesWhatTheSameHeaderIsRefusedWith(String header, String value, String member) {
        Response refusedByHeader = direct().header(header, value).when().put("/" + bucket + "/by-headers");
        int status = refusedByHeader.statusCode();
        assertTrue(status >= 400, header + " " + value + " was not refused by the endpoint: " + status);
        String code = refusedByHeader.xmlPath().getString("Error.Code");

        ObjectNode task = members();
        task.put(member, value);
        AwsException refusedByTask = assertThrows(AwsException.class, () -> taskPut("by-task", task));

        assertEquals(code, refusedByTask.getErrorCode());
        assertEquals(status, refusedByTask.getHttpStatus());
        AwsException neither = assertThrows(AwsException.class, () -> s3Service.getObject(bucket, "by-task"));
        assertEquals("NoSuchKey", neither.getErrorCode());
    }
}
