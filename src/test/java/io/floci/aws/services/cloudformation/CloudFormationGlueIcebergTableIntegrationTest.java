package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.Column;
import software.amazon.awssdk.services.glue.model.Table;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::Glue::Table} with an {@code OpenTableFormatInput}, which is an Iceberg table. */
@QuarkusTest
class CloudFormationGlueIcebergTableIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String DATABASE = "cfn_iceberg";
    private static final String BUCKET = "cfn-iceberg-tables";
    private static final String ID_AND_TIME = """
            {"Id": 1, "Name": "id", "Type": "long", "Required": true},
            {"Id": "2", "Name": "at", "Type": "timestamptz", "Required": "false"}""";
    private static final String CREATED = format("\"Version\": \"2\"", ID_AND_TIME, """
            "PartitionSpec": {"SpecId": 7, "Fields": [{"SourceId": 2, "Transform": "day", "Name": "at_day"}]},
            "WriteOrder": {"OrderId": 1, "Fields": [
              {"SourceId": 1, "Transform": "identity", "Direction": "asc", "NullOrder": "nulls-first"}]},
            "Properties": {"write.format.default": "parquet", "owner": "me"}""");
    private static final String UPDATED = format("\"Version\": \"3\"", ID_AND_TIME
            + ", {\"Id\": 3, \"Name\": \"name\", \"Type\": \"string\", \"Required\": false}",
            "\"Properties\": {\"owner\": \"you\"}");
    private static final String OF_COLUMNS = """
            "OpenTableFormatInput": {"IcebergInput": {"MetadataOperation": "CREATE"}}""";
    private static final String COLUMNS = """
            "StorageDescriptor": {"Location": "s3://%s/plain", "Columns": [{"Name": "id", "Type": "int"}]}"""
            .formatted(BUCKET);

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-glue-iceberg");

    private S3Client s3;

    @BeforeEach
    void createBucket() {
        s3 = stack.client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(request -> request.bucket(BUCKET));
    }

    @AfterEach
    void deleteBucket() {
        files().forEach(key -> s3.deleteObject(request -> request.bucket(BUCKET).key(key)));
        s3.deleteBucket(request -> request.bucket(BUCKET));
        s3.close();
    }

    @Test
    void aDescribedTableIsMadeChangedAndKeptAnIcebergTable() {
        try (GlueClient glue = stack.client(GlueClient.builder())) {
            stack.create(template(CREATED, "\"Description\": \"one\""));
            String first = metadataLocation(glue);
            assertEquals(List.of(first), files().stream().map(key -> "s3://" + BUCKET + "/" + key).toList());
            assertEquals("one", table(glue).description());
            metadata().body("metadata.format-version", equalTo(2))
                    .body("metadata.schemas[0].fields.name", contains("id", "at"))
                    .body("metadata.partition-specs[0].fields.name", contains("at_day"))
                    .body("metadata.default-sort-order-id", equalTo(1))
                    .body("metadata.properties", hasEntry("write.format.default", "parquet"));

            stack.update(template(CREATED, "\"Description\": \"two\""), "UPDATE_COMPLETE");
            assertEquals("two", table(glue).description());
            assertEquals(first, metadataLocation(glue));
            assertEquals(List.of("id", "at"), columns(glue));

            stack.update(template(UPDATED, "\"Description\": \"two\"", CfnStackWaits.failingResourceAfter("Table")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(first, metadataLocation(glue));
            assertEquals(List.of("id", "at"), columns(glue));

            stack.update(template(UPDATED, "\"Description\": \"three\""), "UPDATE_COMPLETE");
            assertEquals("three", table(glue).description());
            assertEquals(List.of("id", "at", "name"), columns(glue));
            assertEquals(first, table(glue).parameters().get("previous_metadata_location"));
            metadata().body("metadata.format-version", equalTo(3)).body("metadata.schemas", hasSize(2))
                    .body("metadata.current-schema-id", equalTo(1))
                    .body("metadata.partition-specs[1].fields", hasSize(0))
                    .body("metadata.default-spec-id", equalTo(1)).body("metadata.default-sort-order-id", equalTo(0))
                    .body("metadata.properties", hasEntry("owner", "you"))
                    .body("metadata.properties.'write.format.default'", nullValue());

            String second = metadataLocation(glue);
            stack.update(template(null, "\"Description\": \"four\""), "UPDATE_COMPLETE");
            assertEquals("four", table(glue).description());
            assertEquals(second, metadataLocation(glue));
            assertEquals(List.of("id", "at", "name"), columns(glue));
        }
    }

    @Test
    void aTableOfColumnsIsAnIcebergTableOnlyFromItsStart() {
        try (GlueClient glue = stack.client(GlueClient.builder())) {
            stack.create(template(null, COLUMNS));
            stack.update(template(OF_COLUMNS, COLUMNS), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(), files());
            stack.update(template(null, "\"Description\": \"gone\"").replace("\"events\"", "\"others\""),
                    "UPDATE_COMPLETE");

            stack.update(template(OF_COLUMNS, COLUMNS), "UPDATE_COMPLETE");
            assertEquals(1, files().size());
            assertEquals(List.of("id"), columns(glue));
            metadata().body("metadata-location", containsString("/plain/metadata/00000-"))
                    .body("metadata.schemas[0].fields.type", contains("int"));
        }
    }

    private static String metadataLocation(GlueClient glue) {
        return table(glue).parameters().get("metadata_location");
    }

    private static List<String> columns(GlueClient glue) {
        return table(glue).storageDescriptor().columns().stream().map(Column::name).toList();
    }

    private static Table table(GlueClient glue) {
        return glue.getTable(request -> request.databaseName(DATABASE).name("events")).table();
    }

    private static ValidatableResponse metadata() {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, "glue")).when()
                .get("/iceberg/v1/catalogs/:/namespaces/" + DATABASE + "/tables/events").then().statusCode(200);
    }

    private List<String> files() {
        return s3.listObjectsV2(request -> request.bucket(BUCKET)).contents().stream().map(S3Object::key).toList();
    }

    private static String format(String version, String fields, String more) {
        return """
                "OpenTableFormatInput": {"IcebergInput": {"MetadataOperation": "CREATE", %s, "IcebergTableInput": {
                  "Location": "s3://%s/events", "Schema": {"Type": "struct", "Fields": [%s]}, %s}}}"""
                .formatted(version, BUCKET, fields, more);
    }

    private static String template(String format, String input) {
        return template(format, input, "");
    }

    private static String template(String format, String input, String more) {
        return """
                {"Resources": {"Database": {"Type": "AWS::Glue::Database", "Properties": {
                    "CatalogId": {"Ref": "AWS::AccountId"}, "DatabaseInput": {"Name": "%s"}}},
                  "Table": {"Type": "AWS::Glue::Table", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
                    "DatabaseName": {"Ref": "Database"}, "Name": "events", %s "TableInput": {%s}}}%s}}"""
                .formatted(DATABASE, format == null ? "" : format + ",", input, more);
    }
}
