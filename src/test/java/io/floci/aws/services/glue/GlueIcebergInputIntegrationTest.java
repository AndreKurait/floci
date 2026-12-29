package io.floci.aws.services.glue;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The Iceberg tables Glue's CreateTable makes from its {@code OpenTableFormatInput} and UpdateTable changes. */
@QuarkusTest
class GlueIcebergInputIntegrationTest {

    private static final String ACCOUNT = "555566668166";
    private static final String BUCKET = "iceberg-input-" + ACCOUNT;
    /** The request of the AWS Lake Formation guide's example, with a comment on one column. */
    private static final String FROM_COLUMNS = """
            {"DatabaseName":"lake",
             "OpenTableFormatInput":{"IcebergInput":{"MetadataOperation":"CREATE","Version":"%s"}},
             "TableInput":{"Name":"Demo","TableType":"EXTERNAL_TABLE","Description":"a demo","Owner":"me","Retention":3,
               "Parameters":{"team":"data"},"StorageDescriptor":{"Location":"s3://%s/demo/","Columns":[
                 {"Name":"col1","Type":"int","Comment":"first"},{"Name":"col2","Type":"array<bigint>"}]}}}""";
    private static final String DESCRIBED = """
            {"DatabaseName":"lake","Name":"events","OpenTableFormatInput":{"IcebergInput":{"MetadataOperation":"CREATE",
              "CreateIcebergTableInput":{"Location":"s3://%s/events",
                "Schema":{"Type":"struct","IdentifierFieldIds":[1],"Fields":[
                  {"Id":1,"Name":"id","Type":"long","Required":true},
                  {"Id":2,"Name":"at","Type":"timestamptz","Required":false,"Doc":"when"},
                  {"Id":3,"Name":"labels","Required":false,"Type":{"type":"list","element-id":4,"element":"string",
                    "element-required":false}}]},
                "PartitionSpec":{"Fields":[{"SourceId":2,"Transform":"day","Name":"at_day"}]},
                "WriteOrder":{"OrderId":1,"Fields":[
                  {"SourceId":1,"Transform":"identity","Direction":"asc","NullOrder":"nulls-first"}]},
                "Properties":{"write.format.default":"parquet"}}}}}""".formatted(BUCKET);

    private S3Client s3;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createDatabase() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        s3.createBucket(request -> request.bucket(BUCKET));
        call("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"lake\"}}").statusCode(200);
    }

    @AfterEach
    void deleteDatabase() {
        call("DeleteDatabase", "{\"Name\":\"lake\"}").statusCode(200);
        files().forEach(key -> s3.deleteObject(request -> request.bucket(BUCKET).key(key)));
        s3.deleteBucket(request -> request.bucket(BUCKET));
        s3.close();
    }

    @ParameterizedTest
    @CsvSource({"1", "2"})
    void aTableOfColumnsGetsItsMetadataFile(int version) {
        call("CreateTable", FROM_COLUMNS.formatted(version, BUCKET)).statusCode(200);

        String metadata = table("demo").body("Table.TableType", equalTo("EXTERNAL_TABLE"))
                .body("Table.Description", equalTo("a demo")).body("Table.Owner", equalTo("me"))
                .body("Table.Retention", equalTo(3)).body("Table.Parameters", hasEntry("team", "data"))
                .body("Table.Parameters", hasEntry("table_type", "ICEBERG"))
                .body("Table.StorageDescriptor.Location", equalTo("s3://" + BUCKET + "/demo"))
                .body("Table.StorageDescriptor.Columns.Name", contains("col1", "col2"))
                .body("Table.StorageDescriptor.Columns.Type", contains("int", "array<bigint>"))
                .body("Table.StorageDescriptor.Columns[0].Comment", equalTo("first"))
                .body("Table.Parameters.metadata_location", startsWith("s3://" + BUCKET + "/demo/metadata/00000-"))
                .extract().path("Table.Parameters.metadata_location");
        assertEquals(List.of(metadata), files().stream().map(key -> "s3://" + BUCKET + "/" + key).toList());
        // The table is there for any client of the Iceberg REST catalog.
        rest("demo").body("metadata-location", equalTo(metadata)).body("metadata.format-version", equalTo(version))
                .body("metadata.schemas[0].fields.name", contains("col1", "col2"))
                .body("metadata.schemas[0].fields[1].type.element", equalTo("long"));
        call("CreateTable", FROM_COLUMNS.formatted(version, BUCKET)).statusCode(400)
                .body("__type", containsString("AlreadyExistsException"));
        assertEquals(1, files().size());
    }

    @Test
    void aDescribedTableHasItsSchemaPartitionsOrderAndPropertiesAndIsUpdated() {
        call("CreateTable", DESCRIBED).statusCode(200);
        rest("events").body("metadata.location", equalTo("s3://" + BUCKET + "/events"))
                .body("metadata.format-version", equalTo(2)).body("metadata.last-column-id", equalTo(4))
                .body("metadata.schemas[0].identifier-field-ids", contains(1))
                .body("metadata.schemas[0].fields[0].required", equalTo(true))
                .body("metadata.schemas[0].fields[1].doc", equalTo("when"))
                .body("metadata.schemas[0].fields[2].type.element-id", equalTo(4))
                .body("metadata.partition-specs[0].fields[0].source-id", equalTo(2))
                .body("metadata.partition-specs[0].fields[0].field-id", equalTo(1000))
                .body("metadata.sort-orders[0].order-id", equalTo(1)).body("metadata.default-sort-order-id", equalTo(1))
                .body("metadata.sort-orders[0].fields[0].null-order", equalTo("nulls-first"))
                .body("metadata.properties", hasEntry("write.format.default", "parquet"));
        table("events").body("Table.StorageDescriptor.Columns.Type", contains("bigint", "timestamp", "array<string>"));

        String schema = """
                "Location":"s3://%s/events","Schema":{"Fields":[{"Id":1,"Name":"id","Type":"long","Required":true},
                  {"Id":2,"Name":"at","Type":"timestamptz","Required":false},
                  {"Id":5,"Name":"name","Type":"string","Required":false}]}""".formatted(BUCKET);
        String update = """
                {"DatabaseName":"lake","Name":"events","VersionId":"%1$s",
                 "UpdateOpenTableFormatInput":{"UpdateIcebergInput":{"UpdateIcebergTableInput":{"Updates":[
                    {"Action":"add-schema",%2$s},{"Action":"set-current-schema",%2$s},
                    {"Action":"add-spec","PartitionSpec":{"Fields":[
                      {"SourceId":2,"Transform":"day","Name":"at_day"},
                      {"SourceId":1,"Transform":"bucket[4]","Name":"id_bucket"}]},%2$s},
                    {"Action":"set-default-spec",%2$s},
                    {"Action":"set-properties","Properties":{"owner":"me","format-version":"3"},%2$s},
                    {"Action":"remove-properties","Properties":{"write.format.default":""},%2$s}]}}}}""";
        call("UpdateTable", update.formatted("7", schema)).statusCode(400)
                .body("__type", containsString("ConcurrentModificationException"));
        assertEquals(1, files().size());
        call("UpdateTable", update.formatted("0", schema)).statusCode(200);
        rest("events").body("metadata-location", containsString("/metadata/00001-"))
                .body("metadata.current-schema-id", equalTo(1)).body("metadata.default-spec-id", equalTo(1))
                .body("metadata.partition-specs[1].fields.field-id", contains(1000, 1001))
                .body("metadata.format-version", equalTo(3))
                .body("metadata.properties", hasEntry("owner", "me"))
                .body("metadata.properties.'write.format.default'", nullValue())
                .body("metadata.metadata-log", hasSize(1));
        table("events").body("Table.VersionId", equalTo("1"))
                .body("Table.StorageDescriptor.Columns.Name", contains("id", "at", "name"))
                .body("Table.Parameters.previous_metadata_location", notNullValue());
    }

    @Test
    void whatIsNoIcebergTableIsRefusedAndLeavesNothing() {
        refused(DESCRIBED.replace("\"long\"", "\"longs\""), "InvalidInputException", "longs");
        refused(DESCRIBED.replace("\"Id\":2", "\"Id\":1"), "InvalidInputException", "id 1");
        refused(DESCRIBED.replace("\"SourceId\":2", "\"SourceId\":9"), "InvalidInputException", "source column 9");
        refused(DESCRIBED.replace("\"CREATE\"", "\"UPDATE\""), "ValidationException",
                "openTableFormatInput.icebergInput.metadataOperation");
        refused(DESCRIBED.replace("\"Location\"", "\"Place\""), "ValidationException", "location");
        refused(DESCRIBED.replace("\"lake\"", "\"none\""), "EntityNotFoundException", "none");
        refused(DESCRIBED.replace(BUCKET, "no-such-bucket-" + ACCOUNT), "InvalidInputException", "bucket");
        refused(FROM_COLUMNS.formatted(9, BUCKET), "InvalidInputException", "version");
        refused(FROM_COLUMNS.formatted(2, BUCKET).replace("\"Owner\":\"me\"",
                "\"PartitionKeys\":[{\"Name\":\"day\",\"Type\":\"string\"}]"), "InvalidInputException", "partitions");
        call("GetTables", "{\"DatabaseName\":\"lake\"}").body("TableList", hasSize(0));
        assertEquals(List.of(), files());

        call("CreateTable", "{\"DatabaseName\":\"lake\",\"TableInput\":{\"Name\":\"plain\"}}").statusCode(200);
        call("UpdateTable", """
                {"DatabaseName":"lake","Name":"plain","UpdateOpenTableFormatInput":{"UpdateIcebergInput":{
                  "UpdateIcebergTableInput":{"Updates":[]}}}}""").statusCode(400)
                .body("__type", containsString("InvalidInputException"));
    }

    private static void refused(String request, String type, String message) {
        call("CreateTable", request).statusCode(400).body("__type", containsString(type))
                .body("ValidationException".equals(type) ? "message" : "Message", containsString(message));
    }

    private List<String> files() {
        return s3.listObjectsV2(request -> request.bucket(BUCKET)).contents().stream().map(S3Object::key).toList();
    }

    private static ValidatableResponse table(String name) {
        return call("GetTable", "{\"DatabaseName\":\"lake\",\"Name\":\"" + name + "\"}").statusCode(200);
    }

    private static ValidatableResponse rest(String table) {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, "glue")).when()
                .get("/iceberg/v1/catalogs/:/namespaces/lake/tables/" + table).then().statusCode(200);
    }

    private static ValidatableResponse call(String action, String request) {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, "glue"))
                .header("X-Amz-Target", "AWSGlue." + action).contentType("application/x-amz-json-1.1").body(request)
                .when().post("/").then();
    }
}
