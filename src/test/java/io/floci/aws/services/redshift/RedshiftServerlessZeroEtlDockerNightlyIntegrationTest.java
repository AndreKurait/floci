package io.floci.aws.services.redshift;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DynamoDB zero-ETL integration in the form AWS takes it, a table ARN as {@code SourceArn} and a
 * Redshift Serverless namespace ARN as {@code TargetArn}, replicating into the namespace's workgroup.
 * Needs Docker.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftServerlessZeroEtlDockerNightlyIntegrationTest {

    private static final String TABLE = "zetl-serverless-orders";
    private static final String NAMESPACE = "zetl-serverless-ns";
    private static final String WORKGROUP = "zetl-serverless-wg";
    private static final String ADMIN_PASSWORD = "Secret123";
    // Not "dev", to show the landing table goes to the namespace's own database.
    private static final String DATABASE = "warehouse";
    private static final String REGION = "us-east-1";

    @Inject
    RedshiftServerlessService serverless;

    private String tableArn;
    private String namespaceArn;
    private int endpointPort;
    private boolean created;

    /** Creates the resources once, after Quarkus has pointed RestAssured at the test server. */
    @BeforeEach
    void ensureResources() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for Redshift Serverless zero-ETL tests");
        RestAssuredJsonUtils.configureAwsContentTypes();
        if (created) {
            return;
        }
        tableArn = createTable(TABLE);
        putItem(TABLE, "before-integration");
        namespaceArn = RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateNamespace", """
                {"namespaceName":"%s","adminUsername":"admin","adminUserPassword":"%s","dbName":"%s"}
                """.formatted(NAMESPACE, ADMIN_PASSWORD, DATABASE)).then().statusCode(200)
                .extract().path("namespace.namespaceArn");
        created = true;
        endpointPort = RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateWorkgroup", """
                {"workgroupName":"%s","namespaceName":"%s"}
                """.formatted(WORKGROUP, NAMESPACE)).then().statusCode(200)
                .extract().path("workgroup.endpoint.port");
    }

    /** Through the service: Quarkus has already pointed RestAssured away from the test server by now. */
    @AfterAll
    void deleteResources() {
        if (created) {
            serverless.deleteWorkgroup(WORKGROUP, REGION);
            serverless.deleteNamespace(NAMESPACE, REGION);
        }
    }

    @Test
    void aTableReplicatesIntoTheNamespaceWorkgroup() throws SQLException {
        String integrationArn = createIntegration("zetl-serverless", tableArn);
        String landingTable = "floci_zetl_" + integrationId(integrationArn).replace('-', '_');
        try {
            awaitLanded(landingTable, "before-integration", true);
            Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                    .untilAsserted(() -> redshift("DescribeIntegrations", "IntegrationArn", integrationArn)
                            .then().statusCode(200)
                            .body(containsString("<Status>active</Status>"))
                            .body(containsString("<SourceArn>" + tableArn + "</SourceArn>"))
                            .body(containsString("<TargetArn>" + namespaceArn + "</TargetArn>")));

            putItem(TABLE, "after-integration");
            awaitLanded(landingTable, "after-integration", false);
        } finally {
            redshift("DeleteIntegration", "IntegrationArn", integrationArn).then().statusCode(200);
        }
    }

    /** The mark of the integration on a table that a user made does not make it the integration's. */
    @Test
    void aTableOfAUserIsLeftAloneWhateverMarkItCarries() throws SQLException {
        String table = "zetl-owned-orders";
        String sourceArn = createTable(table);
        String owned = "public.\"" + table + "\"";
        executeTarget("CREATE ROLE app", "CREATE TABLE " + owned + " (id text PRIMARY KEY, value jsonb NOT NULL)",
                "ALTER TABLE " + owned + " OWNER TO app");
        String integrationArn = createIntegration("zetl-owned", sourceArn);
        String integrationId = integrationId(integrationArn);
        String landingTable = "floci_zetl_" + integrationId.replace('-', '_');
        try {
            executeTarget("COMMENT ON TABLE " + owned + " IS 'floci-zetl-integration:" + integrationId + "'");
            // A batch is projected as soon as it has landed, so the first is by the time the second lands.
            for (String item : List.of("first", "second")) {
                putItem(table, item);
                awaitLanded(landingTable, item);
            }
            assertTarget("NOT EXISTS (SELECT FROM " + owned + ")");

            // Nothing lands in the integration's own table while it has a trigger.
            executeTarget("CREATE TABLE fired (id text)", "CREATE FUNCTION fire() RETURNS trigger LANGUAGE plpgsql AS "
                    + "$$ BEGIN INSERT INTO public.fired VALUES (NEW.event_id); RETURN NEW; END $$",
                    "CREATE TRIGGER fire BEFORE INSERT ON " + landingTable + " FOR EACH ROW EXECUTE FUNCTION fire()");
            putItem(table, "third");
            Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500))
                    .untilAsserted(() -> redshift("DescribeIntegrations", "IntegrationArn", integrationArn)
                            .then().statusCode(200).body(containsString("<Status>failed</Status>")));
            assertEquals(List.of(), landedEventIds(landingTable, "third"));
            executeTarget("DROP TRIGGER fire ON " + landingTable);
            awaitLanded(landingTable, "third");
            assertTarget("NOT EXISTS (SELECT FROM fired)");
        } finally {
            redshift("DeleteIntegration", "IntegrationArn", integrationArn).then().statusCode(200);
        }
    }

    /** Redshift enforces no foreign key, so a deleted item changes no row that refers to its own. */
    @Test
    void aDeletedItemActsOnNoTableThatRefersToItsRow() throws SQLException {
        String table = "zetl-referred-orders";
        String orders = "public.\"" + table + "\"";
        String integrationArn = createIntegration("zetl-referred", createTable(table));
        try {
            putItem(table, "first");
            awaitTarget("EXISTS (SELECT FROM " + orders + " WHERE id = 'first')");
            executeTarget("CREATE TABLE acted (who name)",
                    "CREATE FUNCTION act() RETURNS trigger LANGUAGE plpgsql AS "
                            + "$$ BEGIN INSERT INTO public.acted VALUES (current_user); RETURN NULL; END $$",
                    "CREATE TABLE cascaded (id text REFERENCES " + orders + " ON DELETE CASCADE)",
                    "CREATE TABLE emptied (id text REFERENCES " + orders + " ON DELETE SET NULL ON UPDATE SET NULL)");
            for (String referring : List.of("cascaded", "emptied")) {
                executeTarget("INSERT INTO " + referring + " VALUES ('first')", "CREATE TRIGGER act AFTER UPDATE OR "
                        + "DELETE ON " + referring + " FOR EACH ROW EXECUTE FUNCTION act()");
            }

            dynamoDb("DeleteItem", """
                    {"TableName": "%s", "Key": {"id": {"S": "first"}}}
                    """.formatted(table));
            awaitTarget("NOT EXISTS (SELECT FROM " + orders + ")");
            assertTarget("NOT EXISTS (SELECT FROM acted)");
            assertTarget("(SELECT id FROM cascaded) = 'first' AND (SELECT id FROM emptied) = 'first'");
        } finally {
            redshift("DeleteIntegration", "IntegrationArn", integrationArn).then().statusCode(200);
        }
    }

    @Test
    void aTableThatDoesNotExistIsIntegrationSourceNotFound() {
        redshift("CreateIntegration", "IntegrationName", "zetl-no-source",
                "SourceArn", tableArn.replace(TABLE, "no-such-table"), "TargetArn", namespaceArn)
                .then().statusCode(404)
                .body(containsString("IntegrationSourceNotFoundFault"));
    }

    @Test
    void aNamespaceThatDoesNotExistIsIntegrationTargetNotFound() {
        String otherNamespace = namespaceArn.substring(0, namespaceArn.lastIndexOf('/') + 1)
                + "00000000-0000-0000-0000-000000000000";
        redshift("CreateIntegration", "IntegrationName", "zetl-no-target",
                "SourceArn", tableArn, "TargetArn", otherNamespace)
                .then().statusCode(404)
                .body(containsString("IntegrationTargetNotFoundFault"));
    }

    private static String createTable(String name) {
        return dynamoDb("CreateTable", """
                {
                  "TableName": "%s",
                  "KeySchema": [{"AttributeName":"id","KeyType":"HASH"}],
                  "AttributeDefinitions": [{"AttributeName":"id","AttributeType":"S"}],
                  "BillingMode": "PAY_PER_REQUEST",
                  "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"}
                }
                """.formatted(name)).path("TableDescription.TableArn");
    }

    private String createIntegration(String name, String sourceArn) {
        String response = redshift("CreateIntegration", "IntegrationName", name,
                "SourceArn", sourceArn, "TargetArn", namespaceArn)
                .then().statusCode(200)
                .body(containsString("<SourceArn>" + sourceArn + "</SourceArn>"))
                .body(containsString("<TargetArn>" + namespaceArn + "</TargetArn>"))
                .extract().body().asString();
        return response.substring(response.indexOf("<IntegrationArn>") + "<IntegrationArn>".length(),
                response.indexOf("</IntegrationArn>"));
    }

    private static String integrationId(String integrationArn) {
        return integrationArn.substring(integrationArn.lastIndexOf(':') + 1);
    }

    private void awaitLanded(String landingTable, String itemId) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).ignoreExceptions()
                .until(() -> !landedEventIds(landingTable, itemId).isEmpty());
    }

    private void awaitLanded(String landingTable, String itemId, boolean backfilled) {
        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(500))
                .ignoreExceptions()
                .untilAsserted(() -> assertTrue(landedEventIds(landingTable, itemId).stream()
                        .anyMatch(eventId -> eventId.startsWith("backfill#") == backfilled)));
    }

    /** Event ids of the landed records whose new image is the item with this id. */
    private List<String> landedEventIds(String landingTable, String itemId) throws SQLException {
        List<String> eventIds = new ArrayList<>();
        try (Connection connection = connectToTarget();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT event_id, new_image_json FROM " + landingTable)) {
            while (rows.next()) {
                if (rows.getString(2) != null && rows.getString(2).contains("\"" + itemId + "\"")) {
                    eventIds.add(rows.getString(1));
                }
            }
        }
        return eventIds;
    }

    private Connection connectToTarget() throws SQLException {
        // 127.0.0.1 rather than the advertised address: CI sets floci.emulator.hostname to a name
        // that does not resolve from the test JVM.
        return JdbcConnections.open("jdbc:postgresql://127.0.0.1:" + endpointPort + "/" + DATABASE, "admin",
                ADMIN_PASSWORD);
    }

    private void executeTarget(String... statements) throws SQLException {
        try (Connection connection = connectToTarget(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private void assertTarget(String condition) throws SQLException {
        executeTarget("DO $$ BEGIN ASSERT " + condition + "; END $$");
    }

    private void awaitTarget(String condition) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).ignoreExceptions()
                .untilAsserted(() -> assertTarget(condition));
    }

    private static void putItem(String table, String id) {
        dynamoDb("PutItem", """
                {"TableName": "%s", "Item": {"id": {"S": "%s"}}}
                """.formatted(table, id));
    }

    private static ExtractableResponse<Response> dynamoDb(String action, String body) {
        return given()
                .header("X-Amz-Target", "DynamoDB_20120810." + action)
                .contentType("application/x-amz-json-1.0")
                .body(body)
                .when().post("/")
                .then().statusCode(200).extract();
    }

    private static Response redshift(String action, String... params) {
        return QueryRequests.request("test", "redshift", action, params)
                .formParam("Version", "2012-12-01")
                .when().post("/");
    }
}
