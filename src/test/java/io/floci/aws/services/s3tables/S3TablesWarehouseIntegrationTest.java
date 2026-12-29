package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.S3TablesRequests.s3tables;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Every S3 Tables table has a warehouse, a bucket of its own that an Iceberg client such as Spark's
 * {@code S3TablesCatalog} writes the table's data and metadata files to before committing with
 * {@code UpdateTableMetadataLocation}.
 */
@QuarkusTest
class S3TablesWarehouseIntegrationTest {

    private static final String JSON = "application/json";

    private String encodedBucketArn;
    private S3Client s3;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTable() {
        String bucketName = "warehouse-" + System.nanoTime();
        String bucketArn = s3tables().contentType(JSON).body("{\"name\": \"" + bucketName + "\"}")
                .when().put("/buckets").then().statusCode(200).extract().path("arn");
        encodedBucketArn = URLEncoder.encode(bucketArn, StandardCharsets.UTF_8);
        s3tables().urlEncodingEnabled(false).contentType(JSON).body("{\"namespace\": [\"analytics\"]}")
                .when().put("/namespaces/" + encodedBucketArn).then().statusCode(200);
        s3tables().urlEncodingEnabled(false).contentType(JSON).body("{\"name\": \"events\", \"format\": \"ICEBERG\"}")
                .when().put("/tables/" + encodedBucketArn + "/analytics").then().statusCode(200);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "000000000000", Region.US_EAST_1);
    }

    @AfterEach
    void closeClient() {
        s3.close();
    }

    private String warehouseLocation() {
        return s3tables().urlEncodingEnabled(false)
                .when().get("/get-table?tableBucketARN=" + encodedBucketArn + "&namespace=analytics&name=events")
                .then().statusCode(200)
                .body("warehouseLocation", matchesPattern("s3://[0-9a-f-]{36}--table-s3"))
                .body("createdBy", equalTo("000000000000"))
                .body("modifiedBy", equalTo("000000000000"))
                .extract().path("warehouseLocation");
    }

    @Test
    void aTablesWarehouseIsABucketItsMetadataLocationAlsoNames() {
        String warehouse = warehouseLocation();
        String bucket = warehouse.substring("s3://".length());

        s3.putObject(r -> r.bucket(bucket).key("metadata/00000-a.metadata.json"), RequestBody.fromString("{}"));

        s3tables().urlEncodingEnabled(false)
                .when().get("/tables/" + encodedBucketArn + "/analytics/events/metadata-location")
                .then().statusCode(200)
                .body("warehouseLocation", equalTo(warehouse));
        assertEquals("{}", s3.getObjectAsBytes(r -> r.bucket(bucket).key("metadata/00000-a.metadata.json"))
                .asUtf8String());
        assertEquals(warehouse, warehouseLocation(), "the warehouse stays the same across reads");
    }

    // Catches: a table's files listed, or one deleted, as in a bucket of the account's own; AWS's evaluation suite
    // records both refusals (table-warehouse-bucket-refuses-listing-and-object-delete).
    @Test
    void aWarehouseRefusesAListingAndADelete() {
        String bucket = warehouseLocation().substring("s3://".length());
        s3.putObject(r -> r.bucket(bucket).key("data/part-0.parquet"), RequestBody.fromString("rows"));

        assertRefused(405, "MethodNotAllowed", "The specified method is not allowed against this resource.",
                () -> s3.listObjectsV2(r -> r.bucket(bucket)));
        assertRefused(405, "MethodNotAllowed", "The specified method is not allowed against this resource.",
                () -> s3.listObjectsV2(r -> r.bucket(bucket).prefix("data/")));
        assertRefused(403, "AccessDenied", "Access Denied",
                () -> s3.deleteObject(r -> r.bucket(bucket).key("data/part-0.parquet")));
        assertEquals("rows", s3.getObjectAsBytes(r -> r.bucket(bucket).key("data/part-0.parquet")).asUtf8String());
    }

    private static void assertRefused(int status, String code, String message, Executable request) {
        S3Exception refused = assertThrows(S3Exception.class, request);
        assertEquals(status, refused.statusCode());
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }

    @Test
    void warehousesAreNotListedAsGeneralPurposeBuckets() {
        String bucket = warehouseLocation().substring("s3://".length());

        assertFalse(s3.listBuckets().buckets().stream().anyMatch(b -> b.name().equals(bucket)));
    }

    @Test
    void deletingATableDeletesEveryVersionInAVersionedWarehouse() {
        String bucket = warehouseLocation().substring("s3://".length());
        s3.putBucketVersioning(r -> r.bucket(bucket).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        s3.putObject(r -> r.bucket(bucket).key("data/part-0.parquet"), RequestBody.fromString("v1"));
        s3.putObject(r -> r.bucket(bucket).key("data/part-0.parquet"), RequestBody.fromString("v2"));
        s3.deleteObjects(r -> r.bucket(bucket).delete(d -> d.objects(o -> o.key("data/part-0.parquet"))));

        s3tables().urlEncodingEnabled(false)
                .when().delete("/tables/" + encodedBucketArn + "/analytics/events")
                .then().statusCode(204);

        assertThrows(NoSuchBucketException.class, () -> s3.headBucket(r -> r.bucket(bucket)));
    }

    @Test
    void deletingATableDeletesItsWarehouse() {
        String bucket = warehouseLocation().substring("s3://".length());
        s3.putObject(r -> r.bucket(bucket).key("data/part-0.parquet"), RequestBody.fromString("x"));

        s3tables().urlEncodingEnabled(false)
                .when().delete("/tables/" + encodedBucketArn + "/analytics/events")
                .then().statusCode(204);

        assertThrows(NoSuchBucketException.class, () -> s3.headBucket(r -> r.bucket(bucket)));
    }
}
