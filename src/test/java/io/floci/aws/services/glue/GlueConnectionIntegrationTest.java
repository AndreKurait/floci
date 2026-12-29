package io.floci.aws.services.glue;

import io.floci.aws.testing.GlueRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The Data Catalog connection lifecycle over the JSON 1.1 protocol, in the order Terraform's
 * aws_glue_connection drives it: create with tags, read on every refresh, update by full
 * redefinition, delete. Each test uses its own names so the suite can run in any order.
 */
@QuarkusTest
class GlueConnectionIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static void createJdbcConnection(String name, String tagsJson) {
        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.CreateConnection")
                .body("""
                        {
                          "ConnectionInput": {
                            "Name": "%s",
                            "Description": "orders database",
                            "ConnectionType": "JDBC",
                            "MatchCriteria": ["orders"],
                            "ConnectionProperties": {
                              "JDBC_CONNECTION_URL": "jdbc:postgresql://db.internal:5432/orders",
                              "USERNAME": "app",
                              "PASSWORD": "s3cret"
                            },
                            "PhysicalConnectionRequirements": {
                              "SubnetId": "subnet-0123456789abcdef0",
                              "SecurityGroupIdList": ["sg-0123456789abcdef0"],
                              "AvailabilityZone": "us-east-1a"
                            }
                          }%s
                        }
                        """.formatted(name, tagsJson))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("CreateConnectionStatus", equalTo("READY"));
    }

    @Test
    void createConnection_thenGetConnection_returnsTheDefinitionWithServiceOwnedFields() {
        String name = GlueRequests.unique("orders");
        createJdbcConnection(name, "");

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.GetConnection")
                .body("{\"Name\": \"%s\"}".formatted(name))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("Connection.Name", equalTo(name))
                .body("Connection.ConnectionType", equalTo("JDBC"))
                .body("Connection.Description", equalTo("orders database"))
                .body("Connection.ConnectionProperties.PASSWORD", equalTo("s3cret"))
                .body("Connection.PhysicalConnectionRequirements.SubnetId", equalTo("subnet-0123456789abcdef0"))
                .body("Connection.Status", equalTo("READY"))
                .body("Connection.ConnectionSchemaVersion", equalTo(1))
                .body("Connection.CreationTime", notNullValue())
                .body("Connection.LastUpdatedTime", notNullValue());
    }

    @Test
    void getConnection_hidePassword_omitsThePasswordAndKeepsTheRest() {
        String name = GlueRequests.unique("hidden");
        createJdbcConnection(name, "");

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.GetConnection")
                .body("{\"Name\": \"%s\", \"HidePassword\": true}".formatted(name))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("Connection.ConnectionProperties", not(hasKey("PASSWORD")))
                .body("Connection.ConnectionProperties.USERNAME", equalTo("app"));
    }

    @Test
    void getConnections_filterByType_returnsOnlyMatchingConnections() {
        String jdbc = GlueRequests.unique("jdbc");
        createJdbcConnection(jdbc, "");
        String kafka = GlueRequests.unique("kafka");
        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.CreateConnection")
                .body("""
                        {
                          "ConnectionInput": {
                            "Name": "%s",
                            "ConnectionType": "KAFKA",
                            "ConnectionProperties": {"KAFKA_BOOTSTRAP_SERVERS": "broker:9092"}
                          }
                        }
                        """.formatted(kafka))
        .when().post("/")
        .then().statusCode(200);

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.GetConnections")
                .body("{\"Filter\": {\"ConnectionType\": \"KAFKA\"}, \"MaxResults\": 100}")
        .when().post("/")
        .then()
                .statusCode(200)
                .body("ConnectionList.findAll { it.ConnectionType == 'KAFKA' }.Name", hasItem(kafka))
                .body("ConnectionList.findAll { it.ConnectionType != 'KAFKA' }.size()", equalTo(0))
                .body("NextToken", nullValue());
    }

    @Test
    void updateConnection_redefinesTheConnection_droppingMembersLeftOut() {
        String name = GlueRequests.unique("redefined");
        createJdbcConnection(name, "");

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.UpdateConnection")
                .body("""
                        {
                          "Name": "%s",
                          "ConnectionInput": {
                            "Name": "%s",
                            "ConnectionType": "JDBC",
                            "ConnectionProperties": {
                              "JDBC_CONNECTION_URL": "jdbc:postgresql://db2.internal:5432/orders",
                              "SECRET_ID": "prod/orders"
                            }
                          }
                        }
                        """.formatted(name, name))
        .when().post("/")
        .then().statusCode(200);

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.GetConnection")
                .body("{\"Name\": \"%s\"}".formatted(name))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("Connection.ConnectionProperties.JDBC_CONNECTION_URL", equalTo("jdbc:postgresql://db2.internal:5432/orders"))
                .body("Connection.ConnectionProperties.SECRET_ID", equalTo("prod/orders"))
                .body("Connection.ConnectionProperties", not(hasKey("PASSWORD")))
                .body("Connection", not(hasKey("Description")))
                .body("Connection", not(hasKey("PhysicalConnectionRequirements")));
    }

    @Test
    void createConnectionWithTags_tagsReadableThroughGlueAndResourceGroupsTagging() {
        String name = GlueRequests.unique("tagged");
        String arn = "arn:aws:glue:us-east-1:000000000000:connection/" + name;
        createJdbcConnection(name, ",\n  \"Tags\": {\"env\": \"dev\"}");

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.GetTags")
                .body("{\"ResourceArn\": \"%s\"}".formatted(arn))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("Tags.env", equalTo("dev"));

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126.GetResources")
                .body("{\"ResourceARNList\": [\"%s\"]}".formatted(arn))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("ResourceTagMappingList.size()", equalTo(1))
                .body("ResourceTagMappingList[0].ResourceARN", equalTo(arn))
                .body("ResourceTagMappingList[0].Tags[0].Key", equalTo("env"))
                .body("ResourceTagMappingList[0].Tags[0].Value", equalTo("dev"));
    }

    @Test
    void deleteConnection_removesIt_andASecondDeleteIsEntityNotFound() {
        String name = GlueRequests.unique("deleted");
        createJdbcConnection(name, "");

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.DeleteConnection")
                .body("{\"ConnectionName\": \"%s\"}".formatted(name))
        .when().post("/")
        .then().statusCode(200);

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.DeleteConnection")
                .body("{\"ConnectionName\": \"%s\"}".formatted(name))
        .when().post("/")
        .then()
                .statusCode(400)
                .body("__type", equalTo("EntityNotFoundException"));
    }

    @Test
    void batchDeleteConnection_reportsMissingNamesInErrors() {
        String name = GlueRequests.unique("batch");
        createJdbcConnection(name, "");

        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.BatchDeleteConnection")
                .body("{\"ConnectionNameList\": [\"%s\", \"%s-absent\"]}".formatted(name, name))
        .when().post("/")
        .then()
                .statusCode(200)
                .body("Succeeded[0]", equalTo(name))
                .body("Errors.'%s-absent'.ErrorCode".formatted(name), equalTo("InternalException"));
    }

    @Test
    void deletingAConnectionFromAnotherCatalogDoesNotDeleteTheDefaultConnection() {
        String name = GlueRequests.unique("catalog");
        createJdbcConnection(name, "");
        try {
            Response deletion = given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.DeleteConnection")
                    .body("{\"CatalogId\":\"missing-catalog\",\"ConnectionName\":\"%s\"}".formatted(name))
                    .post("/");
            Response defaultConnection = given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.GetConnection")
                    .body("{\"Name\":\"%s\"}".formatted(name))
                    .post("/");
            assertAll(
                    () -> assertEquals(400, deletion.statusCode()),
                    () -> assertEquals("EntityNotFoundException", deletion.jsonPath().getString("__type")),
                    () -> assertEquals(200, defaultConnection.statusCode(), "default connection must survive"));
        } finally {
            given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.DeleteConnection")
                    .body("{\"ConnectionName\":\"%s\"}".formatted(name))
                    .post("/");
        }
    }

    @Test
    void readingAConnectionFromAnotherCatalogDoesNotReturnDefaultCredentials() {
        String name = GlueRequests.unique("read-catalog");
        createJdbcConnection(name, "");
        try {
            Response otherCatalog = given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.GetConnection")
                    .body("{\"CatalogId\":\"missing-catalog\",\"Name\":\"%s\"}".formatted(name))
                    .post("/");
            assertAll(
                    () -> assertEquals(400, otherCatalog.statusCode()),
                    () -> assertNull(otherCatalog.jsonPath().get("Connection")),
                    () -> assertFalse(otherCatalog.asString().contains("s3cret")));
        } finally {
            given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.DeleteConnection")
                    .body("{\"ConnectionName\":\"%s\"}".formatted(name))
                    .post("/");
        }
    }

    @Test
    void batchDeletingConnectionsFromAnotherCatalogDoesNotDeleteDefaultConnections() {
        String name = GlueRequests.unique("batch-catalog");
        createJdbcConnection(name, "");
        try {
            Response deletion = given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.BatchDeleteConnection")
                    .body("{\"CatalogId\":\"missing-catalog\",\"ConnectionNameList\":[\"%s\"]}".formatted(name))
                    .post("/");
            Response defaultConnection = given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.GetConnection")
                    .body("{\"Name\":\"%s\"}".formatted(name))
                    .post("/");
            assertAll(
                    () -> assertEquals(200, deletion.statusCode()),
                    () -> assertEquals(0, deletion.jsonPath().getList("Succeeded").size()),
                    () -> assertEquals("EntityNotFoundException",
                            deletion.jsonPath().getString("Errors.'%s'.ErrorCode".formatted(name))),
                    () -> assertEquals(200, defaultConnection.statusCode(), "default connection must survive"));
        } finally {
            given().contentType(CONTENT_TYPE)
                    .header("X-Amz-Target", "AWSGlue.DeleteConnection")
                    .body("{\"ConnectionName\":\"%s\"}".formatted(name))
                    .post("/");
        }
    }

    @Test
    void createConnection_unknownPropertyKey_isInvalidInput() {
        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.CreateConnection")
                .body("""
                        {
                          "ConnectionInput": {
                            "Name": "%s",
                            "ConnectionType": "JDBC",
                            "ConnectionProperties": {"HOSTNAME": "db"}
                          }
                        }
                        """.formatted(GlueRequests.unique("bad")))
        .when().post("/")
        .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidInputException"));
    }

    @ParameterizedTest
    @CsvSource({
            "DATABRICKS, INSTANCE_URL, WAREHOUSE_ID",
            "DATABRICKSICEBERGRESTCATALOG, INSTANCE_URL, ROLE_ARN",
            "SNOWFLAKE, WAREHOUSE, TABLE_DEPTH",
            "SNOWFLAKEICEBERGRESTCATALOG, INSTANCE_URL, CATALOG_CASING_FILTER",
            "WORKDAYICEBERGRESTCATALOG, INSTANCE_URL, CATALOG_CASING_FILTER",
            "WORKDAYLDQ, HOST, ROLE_ARN",
            "SALESFORCE, INSTANCE_URL, ROLE_ARN"})
    void aConnectorHasPropertiesOfItsOwn(String type, String first, String second) {
        String name = GlueRequests.unique("connector");
        String properties = "{\"" + first + "\": \"one\", \"" + second
                + "\": \"two\", \"CREDENTIAL_VENDING_MODE\": \"SOURCE_VENDED\"}";
        connection("CreateConnection", name, type, properties).then().statusCode(200);

        given().contentType(CONTENT_TYPE).header("X-Amz-Target", "AWSGlue.GetConnection")
                .body("{\"Name\": \"" + name + "\"}")
        .when().post("/")
        .then().statusCode(200)
                .body("Connection.ConnectionType", equalTo(type))
                .body("Connection.ConnectionProperties." + first, equalTo("one"))
                .body("Connection.ConnectionProperties." + second, equalTo("two"))
                .body("Connection.ConnectionProperties.CREDENTIAL_VENDING_MODE", equalTo("SOURCE_VENDED"));
    }

    @ParameterizedTest
    @CsvSource({
            "JDBC, INSTANCE_URL, https://lake.example",
            "DATABRICKS, instance_url, https://lake.example",
            "DATABRICKS, CREDENTIAL_VENDING_MODE, source_vended",
            "DATALAKE, INSTANCE_URL, https://lake.example"})
    void aConnectionWithATypeAPropertyOrAVendingModeThatAwsDoesNotNameIsInvalidInput(String type, String key,
                                                                                     String value) {
        connection("CreateConnection", GlueRequests.unique("bad"), type, "{\"" + key + "\": \"" + value + "\"}").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidInputException"));
    }

    private static Response connection(String operation, String name, String type, String properties) {
        return given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue." + operation)
                .body("""
                        {"ConnectionInput": {"Name": "%s", "ConnectionType": "%s", "ConnectionProperties": %s}}
                        """.formatted(name, type, properties))
        .when().post("/");
    }

    @Test
    void testConnection_acceptsAnInlineDefinitionWithAnEmptyBody() {
        given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.TestConnection")
                .body("""
                        {
                          "TestConnectionInput": {
                            "ConnectionType": "JDBC",
                            "ConnectionProperties": {"JDBC_CONNECTION_URL": "jdbc:mysql://h:3306/d"}
                          }
                        }
                        """)
        .when().post("/")
        .then().statusCode(200);
    }
}
