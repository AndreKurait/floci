package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.glue.GlueCatalogService;
import io.floci.aws.services.glue.iceberg.GlueIcebergTokens;
import io.floci.aws.services.glue.iceberg.IcebergRestException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lakeformation.LakeFormationService;
import io.floci.aws.services.lakeformation.model.GrantPermissionsRequest;
import io.floci.aws.services.lakeformation.model.RegisterResourceRequest;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.GetTableResponse;
import software.amazon.awssdk.services.s3tables.model.NamespaceSummary;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.services.s3tables.model.TableSummary;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Base36Nanos.unique;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Athena runs a statement in an S3 Tables catalog with the caller's identity: "your principal needs permissions on both
 * AWS Glue Data Catalog resources and Amazon S3 Tables resources", of which the Athena user guide lists those of S3
 * Tables
 * (<a href="https://docs.aws.amazon.com/athena/latest/ug/gdc-register-s3-table-bucket-cat.html">user guide</a>). The S3
 * user guide says which of them each operation of the catalog needs
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html">user
 * guide</a>), and the Glue Developer Guide which of Glue
 * (<a href="https://docs.aws.amazon.com/glue/latest/dg/iceberg-rest-apis.html">developer guide</a>). What the query
 * engine asks of the catalog and of the tables' files is asked here as the engine does. Under Lake Formation's access
 * control its grants decide beside Glue's permissions, and a table's files are read with credentials it vends
 * (<a href="https://docs.aws.amazon.com/athena/latest/ug/lf-athena-access.html">user guide</a>).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AthenaS3TablesIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String FILE = "data/part-0.parquet";
    private static final String SET_PROPERTY =
            "{\"requirements\":[],\"updates\":[{\"action\":\"set-properties\",\"updates\":{\"owner\":\"me\"}}]}";
    private static final String CREATE = """
            {"requirements":[{"type":"assert-create"}],"updates":[
             {"action":"assign-uuid","uuid":"11111111-2222-3333-4444-555555555555"},
             {"action":"upgrade-format-version","format-version":2},
             {"action":"add-schema","last-column-id":1,"schema":{"type":"struct","schema-id":0,
              "fields":[{"id":1,"name":"id","required":false,"type":"long"}]}},
             {"action":"set-current-schema","schema-id":0},
             {"action":"add-spec","spec":{"spec-id":0,"fields":[]}},{"action":"set-default-spec","spec-id":0},
             {"action":"add-sort-order","sort-order":{"order-id":0,"fields":[]}},
             {"action":"set-default-sort-order","sort-order-id":0}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    GlueCatalogService catalogs;

    @Inject
    LakeFormationService lakeFormation;

    @Inject
    AthenaIcebergStatements statements;

    @Inject
    GlueIcebergTokens tokens;

    @Inject
    IamEnforcementFilter enforcement;

    @Inject
    IamService iam;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(730000000000L, 739999999999L));
    private final String user = unique("analyst-");
    private final String bucket = unique("lake-");
    private final S3TablesClient root = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final S3Client files = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
            Region.US_EAST_1);
    private String bucketArn;
    private String accessKey;

    @BeforeEach
    void createATableBucketItsCatalogAndAUser() {
        bucketArn = root.createTableBucket(create -> create.name(bucket)).arn();
        root.createNamespace(create -> create.tableBucketARN(bucketArn).namespace("sales"));
        RequestScopes.runAs(account, REGION, () -> catalogs.createCatalog("s3tablescatalog",
                JacksonConfig.jsonMapper().readTree("{\"FederatedCatalog\":{\"Identifier\":\"" + bucketArn
                        + "\",\"ConnectionName\":\"aws:s3tables\"}}"), Map.of(), REGION));
        cleanup.register(() -> RequestScopes.runAs(account, REGION,
                () -> catalogs.deleteCatalog("s3tablescatalog", REGION)));
        accessKey = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId();
    }

    // Catches: a namespace made by whoever may start a query, or a refusal IF NOT EXISTS hides.
    @Test
    void createDatabaseNeedsTheRightToCreateANamespace() {
        userMayOnly("s3tables:GetNamespace", bucketArn);
        assertRefused("s3tables:CreateNamespace", bucketArn, run("CREATE DATABASE ops"));
        assertRefused("s3tables:CreateNamespace", bucketArn, run("CREATE DATABASE IF NOT EXISTS sales"));
        assertEquals(List.of("sales"), namespaces());

        userMayOnly("s3tables:CreateNamespace", bucketArn);
        assertSucceeded(run("CREATE DATABASE ops"));
        assertSucceeded(run("CREATE DATABASE IF NOT EXISTS sales"));
        assertEquals(List.of("ops", "sales"), namespaces());
    }

    // Catches: a table made with one of the two rights the S3 guide gives createTable, or under a Deny on its name.
    @Test
    void createTableNeedsTheRightToCreateItAndToWriteItsData() {
        String create = "CREATE TABLE orders (id bigint) TBLPROPERTIES ('table_type'='ICEBERG')";
        String write = statement("Allow", "s3tables:PutTableData", bucketArn + "/table/*");
        userMay(write);
        assertRefused("s3tables:CreateTable", bucketArn, run(create));
        userMayOnly("s3tables:CreateTable", bucketArn);
        assertRefused("s3tables:PutTableData", bucketArn + "/table/", run(create));
        String allowed = statement("Allow", "s3tables:CreateTable", bucketArn) + "," + write;
        userMay(allowed, denied("s3tables:CreateTable", "s3tables:namespace", "sales"));
        assertRefused("s3tables:CreateTable", bucketArn, run(create));
        // The Service Authorization Reference gives the name of the table to PutTableData, not to CreateTable.
        userMay(allowed, denied("s3tables:PutTableData", "s3tables:tableName", "orders"));
        assertRefused("s3tables:PutTableData", bucketArn + "/table/", run(create));
        assertEquals(List.of(), tables());

        userMay(allowed, denied("s3tables:CreateTable", "s3tables:namespace", "ops"),
                denied("s3tables:PutTableData", "s3tables:tableName", "returns"));
        assertSucceeded(run(create));
        assertEquals(List.of("orders"), tables());
    }

    // Catches: a table and its data deleted by whoever may start a query, or a refusal IF EXISTS hides.
    @Test
    void dropTableNeedsTheRightToDeleteIt() {
        GetTableResponse table = table("orders");
        files.putObject(put -> put.bucket(warehouse(table)).key(FILE), RequestBody.fromString("rows"));

        userMayOnly("s3tables:GetTable", "*");
        assertRefused("s3tables:DeleteTable", table.tableARN(), run("DROP TABLE orders"));
        assertRefused("s3tables:DeleteTable", table.tableARN(), run("DROP TABLE IF EXISTS orders"));
        assertRefused("s3tables:DeleteTable", bucketArn + "/table/*", run("DROP TABLE IF EXISTS missing"));
        userMay(statement("Allow", "s3tables:*", "*"), denied("s3tables:DeleteTable", "s3tables:namespace", "sales"));
        assertRefused("s3tables:DeleteTable", table.tableARN(), run("DROP TABLE orders"));
        assertEquals(List.of("orders"), tables());
        assertEquals("rows", files.getObjectAsBytes(get -> get.bucket(warehouse(table)).key(FILE)).asUtf8String());

        userMayOnly("s3tables:DeleteTable", bucketArn + "/table/*");
        assertSucceeded(run("DROP TABLE IF EXISTS missing"));
        userMayOnly("s3tables:DeleteTable", table.tableARN());
        assertSucceeded(run("DROP TABLE orders"));
        assertEquals(List.of(), tables());
    }

    // Catches: a query whose caller may not see the namespace it runs in given to the engine, or a session of the
    // caller's that doesn't reach the tables a query names.
    @Test
    void aQueryNeedsTheRightToSeeTheNamespaceItRunsIn() {
        String orders = table("orders").warehouseLocation();
        String returns = table("returns").warehouseLocation();
        String insert = "INSERT INTO orders SELECT * FROM returns";
        userMayOnly("s3tables:GetTableBucket", bucketArn);
        assertThat(assertThrows(IcebergRestException.class, () -> attachment(insert)).getMessage(),
                containsString("is not authorized to perform: s3tables:GetNamespace on resource: \"" + bucketArn));

        userMayOnly("s3tables:GetNamespace", bucketArn);
        AthenaIcebergStatements.S3TablesAttachment attachment = attachment(insert);
        statements.finished(attachment);
        assertThat(attachment.searchPathSql(), containsString("\"sales\""));
        assertEquals(Set.of(orders, returns), Set.copyOf(attachment.locations()));
        assertEquals(orders, attachment.written());
    }

    private AthenaIcebergStatements.S3TablesAttachment attachment(String query) {
        return RequestScopes.callAs(account, REGION,
                () -> statements.s3TablesAttachment(query, "s3tablescatalog/" + bucket, "sales", accessKey));
    }

    // Catches: the engine told of a table bucket, its namespaces and its tables by a right to something else there.
    @Test
    void theEngineIsToldOnlyWhatTheCallerMaySee() {
        GetTableResponse table = table("orders");
        String warehouse = "config?warehouse=" + account + "%3As3tablescatalog%2F" + bucket;
        String tables = prefix() + "/namespaces/sales/tables";
        userMayOnly("s3tables:CreateNamespace", "*");
        assertForbidden("s3tables:GetTableBucket", get(warehouse));
        assertForbidden("s3tables:ListNamespaces", get(prefix() + "/namespaces"));
        assertForbidden("s3tables:GetNamespace", get(prefix() + "/namespaces/sales"));
        assertForbidden("s3tables:ListTables", get(tables));
        assertForbidden("s3tables:GetTable", get(tables + "/orders"));
        assertForbidden("s3tables:GetTable", get(tables + "/missing"));
        userMayOnly("s3tables:GetTable", "*");
        assertForbidden("s3tables:GetTableData", get(tables + "/orders"));
        userMayOnly("s3tables:GetTableData", "*");
        assertForbidden("s3tables:GetTable", get(tables + "/orders"));

        userMay(statement("Allow", List.of("s3tables:GetTableBucket", "s3tables:ListNamespaces",
                "s3tables:GetNamespace", "s3tables:ListTables"), bucketArn), statement("Allow",
                List.of("s3tables:GetTable", "s3tables:GetTableData"), table.tableARN()));
        get(warehouse).statusCode(200);
        get(prefix() + "/namespaces").statusCode(200).body("namespaces[0][0]", equalTo("sales"));
        get(prefix() + "/namespaces/sales").statusCode(200);
        get(tables).statusCode(200).body("identifiers[0].name", equalTo("orders"));
        get(tables + "/orders").statusCode(200).body("metadata-location", equalTo(table.metadataLocation()));
    }

    // Catches: a table changed or made by the engine for a caller with a part of the rights the S3 guide gives it.
    @Test
    void theEngineCommitsOnlyWhatTheCallerMayWrite() {
        GetTableResponse table = table("orders");
        String tables = prefix() + "/namespaces/sales/tables/";
        List<String> needed = List.of("s3tables:UpdateTableMetadataLocation", "s3tables:PutTableData",
                "s3tables:GetTableData");
        for (String missing : needed) {
            userMay(statement("Allow", needed.stream().filter(action -> !action.equals(missing)).toList(), "*"));
            assertForbidden(missing, post(tables + "orders", SET_PROPERTY));
        }
        userMay(statement("Allow", needed, "*"));
        assertForbidden("s3tables:CreateTable", post(tables + "returns", CREATE));
        assertEquals(List.of("orders"), tables());
        assertEquals(table.metadataLocation(), root.getTable(get -> get.tableBucketARN(bucketArn).namespace("sales")
                .name("orders")).metadataLocation());

        userMay(statement("Allow", needed, table.tableARN()));
        post(tables + "orders", SET_PROPERTY).statusCode(200).body("metadata.properties.owner", equalTo("me"));
        userMay(statement("Allow", needed, "*"), statement("Allow", "s3tables:CreateTable", bucketArn));
        post(tables + "returns", CREATE).statusCode(200);
        assertEquals(List.of("orders", "returns"), tables());
    }

    // Catches: a statement run for a caller without Glue's permissions, or held to another catalog's database or table.
    @Test
    void aStatementNeedsTheRightsOfGlueOnTheCatalogsDatabaseAndTable() {
        String create = "CREATE TABLE orders (id bigint) TBLPROPERTIES ('table_type'='ICEBERG')";
        userMayInGlue(statement("Allow", "glue:Create*", "arn:aws:glue:" + REGION + ":" + account + ":database/ops"),
                statement("Allow", "s3tables:*", "*"));
        assertRefused("glue:CreateDatabase", glue("database/ops").getFirst(), run("CREATE DATABASE ops"));
        userMayOnlyInGlue("glue:CreateDatabase", "database/ops");
        assertSucceeded(run("CREATE DATABASE ops"));

        userMayOnlyInGlue("glue:CreateTable", "table/sales/orders");
        assertRefused("glue:CreateTable", glue("database/sales").getFirst(), run(create));
        userMayOnlyInGlue("glue:CreateTable", "database/sales", "table/sales/returns");
        assertRefused("glue:CreateTable", glue("table/sales/orders").getFirst(), run(create));
        assertEquals(List.of(), tables());
        userMayOnlyInGlue("glue:CreateTable", "database/sales", "table/sales/orders");
        assertSucceeded(run(create));

        userMayOnlyInGlue("glue:DeleteTable", "database/sales", "table/sales/returns");
        assertRefused("glue:DeleteTable", glue("table/sales/orders").getFirst(), run("DROP TABLE orders"));
        assertRefused("glue:DeleteTable", glue("table/sales/missing").getFirst(),
                run("DROP TABLE IF EXISTS missing"));
        assertEquals(List.of("orders"), tables());
        userMayOnlyInGlue("glue:DeleteTable", "database/sales", "table/sales/orders");
        assertSucceeded(run("DROP TABLE orders"));
        assertEquals(List.of(), tables());
    }

    // Catches: a table shown to the engine, or changed by it, for a caller without Glue's permissions, and AWS's
    // minimum policy, which names no catalog but s3tablescatalog, refused.
    @Test
    void theEngineIsServedOnlyWhatTheCallerMayDoInGlue() {
        table("orders");
        String warehouse = "config?warehouse=" + account + "%3As3tablescatalog%2F" + bucket;
        String tables = prefix() + "/namespaces/sales/tables";
        userMayOnlyInGlue("glue:GetTables", "database/ops");
        assertForbidden("glue:GetDatabase", get(prefix() + "/namespaces/sales"));
        assertForbidden("glue:GetTables", get(tables));
        assertForbidden("glue:GetTable", get(tables + "/orders"));
        assertForbidden("glue:UpdateTable", post(tables + "/orders", SET_PROPERTY));

        String glue = "arn:aws:glue:" + REGION + ":" + account + ":";
        userMayInGlue(allowed(List.of("glue:GetCatalog", "glue:GetDatabase", "glue:GetTable"), List.of(
                glue + "catalog/s3tablescatalog", glue + "database/s3tablescatalog/*/*",
                glue + "table/s3tablescatalog/*/*/*")), statement("Allow", "s3tables:*", "*"));
        get(warehouse).statusCode(200);
        get(prefix() + "/namespaces").statusCode(200);
        get(prefix() + "/namespaces/sales").statusCode(200);
        get(tables + "/orders").statusCode(200);
        assertForbidden("glue:UpdateTable", post(tables + "/orders", SET_PROPERTY));

        userMayOnlyInGlue("glue:UpdateTable", "database/sales", "table/sales/orders");
        post(tables + "/orders", SET_PROPERTY).statusCode(200);
        userMayOnlyInGlue("glue:GetTables", "database/sales");
        get(tables).statusCode(200).body("identifiers[0].name", equalTo("orders"));
    }

    // Catches: a table's files read or written by the engine with a session of a caller who may not.
    @Test
    void theEngineReadsAndWritesATablesFilesAsTheCallerMay() {
        String warehouse = warehouse(table("orders"));
        S3Client engine = files(List.of(warehouse + "/"), List.of(warehouse + "/"), Map.of());

        userMay(statement("Allow", "s3:*", "*"));
        assertEquals(403, assertThrows(S3Exception.class, () -> write(engine, warehouse)).statusCode());
        userMay(through("s3tables:PutTableData"));
        write(engine, warehouse);
        assertEquals(403, assertThrows(S3Exception.class, () -> read(engine, warehouse)).statusCode());
        userMay(through("s3tables:GetTableData"));
        assertEquals("rows", read(engine, warehouse));
    }

    // Catches: a query of whom Lake Formation grants nothing on a table's data given its files, one of whom it does
    // refused for want of the permissions of S3 Tables, or the files read without those of the registered role.
    @Test
    void underLakeFormationsAccessControlTheRegisteredRoleReadsWhatTheCallerIsGranted() {
        String location = table("orders").warehouseLocation();
        String returns = table("returns").warehouseLocation();
        String role = lakeFormationControls();
        String select = "SELECT * FROM orders";
        userMayInLakeFormation();
        assertThat(assertThrows(IcebergRestException.class, () -> attachment(select)).getMessage(),
                containsString("Insufficient Lake Formation permission(s): DESCRIBE on the database sales"));
        grant("{\"Table\":{\"DatabaseName\":\"sales\",\"Name\":\"orders\"}}", "DESCRIBE");
        AthenaIcebergStatements.S3TablesAttachment described = ended(attachment(select));
        assertEquals(List.of(), described.locations());
        assertEquals(Map.of(), described.vended());

        grant("{\"Table\":{\"DatabaseName\":\"sales\",\"Name\":\"orders\"}}", "SELECT");
        userMayInGlue(statement("Allow", "glue:*", "*"));
        assertThat(assertThrows(IcebergRestException.class, () -> attachment(select)).getMessage(),
                containsString("is not authorized to perform: lakeformation:GetDataAccess"));
        userMayInLakeFormation();
        AthenaIcebergStatements.S3TablesAttachment read = ended(attachment(select));
        assertEquals(List.of(location), read.locations());
        assertEquals(Map.of(location, role), read.vended());
        AthenaIcebergStatements.S3TablesAttachment write =
                ended(attachment("INSERT INTO returns SELECT * FROM orders"));
        assertEquals(Set.of(location, returns), Set.copyOf(write.locations()));
        assertEquals(Map.of(location, role), write.vended());

        String warehouse = location.substring("s3://".length());
        write(files, warehouse);
        S3Client engine = files(List.of(warehouse + "/"), List.of(), Map.of(warehouse + "/", role));
        assertEquals("rows", read(engine, warehouse));
        assertEquals(403, assertThrows(S3Exception.class, () -> write(engine, warehouse)).statusCode());
        S3Client callers = files(List.of(warehouse + "/"), List.of(), Map.of());
        assertEquals(403, assertThrows(S3Exception.class, () -> read(callers, warehouse)).statusCode());
        rolesPolicy(role, statement("Allow", "s3tables:GetTableMetadataLocation", "*"));
        assertEquals(403, assertThrows(S3Exception.class, () -> read(engine, warehouse)).statusCode());

        // A table left to IAM is read as its caller.
        rolesPolicy(role, statement("Allow", "s3tables:*", "*"));
        grant("IAM_ALLOWED_PRINCIPALS", "{\"Table\":{\"DatabaseName\":\"sales\",\"Name\":\"orders\"}}", "ALL");
        AthenaIcebergStatements.S3TablesAttachment left = ended(attachment(select));
        assertEquals(List.of(location), left.locations());
        assertEquals(Map.of(), left.vended());
    }

    // Catches: the key of a table asked of the caller where the registered role reads its files, or of nobody.
    @Test
    void underLakeFormationsAccessControlTheRegisteredRoleNeedsTheKeyOfTheTable() {
        KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        // S3 Tables' maintenance has to be able to use the key.
        String key = kms.createKey(create -> create.policy(policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                + "\"arn:aws:iam::" + account + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"},{\"Effect\":"
                + "\"Allow\",\"Principal\":{\"Service\":\"maintenance.s3tables.amazonaws.com\"},\"Action\":"
                + "[\"kms:GenerateDataKey\",\"kms:Decrypt\"],\"Resource\":\"*\"}"))).keyMetadata().arn();
        root.createTable(create -> create.tableBucketARN(bucketArn).namespace("sales").name("sealed")
                .format(OpenTableFormat.ICEBERG)
                .encryptionConfiguration(with -> with.sseAlgorithm("aws:kms").kmsKeyArn(key)));
        String warehouse = warehouse(root.getTable(get -> get.tableBucketARN(bucketArn).namespace("sales")
                .name("sealed")));
        write(files, warehouse);
        String role = lakeFormationControls();
        S3Client engine = files(List.of(warehouse + "/"), List.of(), Map.of(warehouse + "/", role));

        userMay(statement("Allow", "kms:*", "*"));
        assertEquals(403, assertThrows(S3Exception.class, () -> read(engine, warehouse)).statusCode());
        rolesPolicy(role, statement("Allow", "s3tables:*", "*"), statement("Allow", "kms:Decrypt", key));
        userMayInLakeFormation();
        assertEquals("rows", read(engine, warehouse));
    }

    // Catches: a table made, changed or dropped with its data by a grant alone, or by the permissions of S3 Tables
    // alone, or a namespace made without one of what Lake Formation and Glue ask for.
    @Test
    void underLakeFormationsAccessControlAChangeOfATableNeedsItsGrantAndTheCallersPermissions() {
        String create = "CREATE TABLE returns (id bigint) TBLPROPERTIES ('table_type'='ICEBERG')";
        String sales = "{\"Database\":{\"Name\":\"sales\"}}";
        String orders = "{\"Table\":{\"DatabaseName\":\"sales\",\"Name\":\"orders\"}}";
        String commit = prefix() + "/namespaces/sales/tables/orders";
        String arn = table("orders").tableARN();
        lakeFormationControls();
        String tablesRights = statement("Allow", "s3tables:*", "*");

        userMayInLakeFormation(tablesRights);
        assertNotGranted("CREATE_DATABASE on the catalog", run("CREATE DATABASE ops"));
        assertNotGranted("CREATE_TABLE on the database sales", run(create));
        assertNotGranted("DROP on the table sales.orders", run("DROP TABLE orders"));
        assertNotGranted("DROP on the table sales.orders", run("DROP TABLE IF EXISTS orders"));
        post(commit, SET_PROPERTY).statusCode(403)
                .body("error.message", containsString("DESCRIBE on the table sales.orders"));
        grant("{\"Catalog\":{}}", "CREATE_DATABASE");
        grant(sales, "CREATE_TABLE");
        grant(orders, "DROP");
        userMayInLakeFormation();
        assertRefused("s3tables:CreateTable", bucketArn, run(create));
        assertRefused("s3tables:DeleteTable", arn, run("DROP TABLE orders"));
        assertForbidden("s3tables:UpdateTableMetadataLocation", post(commit, SET_PROPERTY));
        assertEquals(List.of("orders"), tables());

        assertSucceeded(run("CREATE DATABASE ops"));
        assertEquals(List.of("ops", "sales"), namespaces());
        userMayInLakeFormation(tablesRights);
        post(commit, SET_PROPERTY).statusCode(200).body("metadata.properties.owner", equalTo("me"));
        assertSucceeded(run("DROP TABLE orders"));
        assertSucceeded(run(create));
        // Whoever made the table has every permission on it.
        assertSucceeded(run("DROP TABLE returns"));
        assertEquals(List.of(), tables());
    }

    private AthenaIcebergStatements.S3TablesAttachment ended(AthenaIcebergStatements.S3TablesAttachment attachment) {
        statements.finished(attachment);
        return attachment;
    }

    /** The engine's client of a session of the user's, which reads the paths of {@code asRole} as the role of each. */
    private S3Client files(List<String> read, List<String> written, Map<String, String> asRole) {
        IamService.ForwardAccessCredentials session = RequestScopes.callAs(account, REGION,
                () -> enforcement.forwardAccessSession(account, accessKey, AthenaService.ATHENA_PRINCIPAL, read,
                        written, asRole, Duration.ofMinutes(5)));
        cleanup.register(() -> enforcement.endForwardAccessSession(account, session.accessKeyId()));
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true),
                AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(), session.sessionToken()),
                Region.US_EAST_1, baseUri);
    }

    /** Puts the catalog under Lake Formation's access control as AWS's guide does, and answers the registered role. */
    private String lakeFormationControls() {
        String everyBucket = "arn:aws:s3tables:" + REGION + ":" + account + ":bucket/*";
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", unique("vends-"),
                EnforcementFixtures.serviceTrust("lakeformation.amazonaws.com"),
                policyOf(statement("Allow", "s3tables:*", everyBucket)));
        RegisterResourceRequest registration = new RegisterResourceRequest();
        registration.setResourceArn(everyBucket);
        registration.setRoleArn(role);
        registration.setUseServiceLinkedRole(false);
        registration.setWithFederation(true);
        RequestScopes.runAs(account, REGION, () -> {
            catalogs.updateCatalog("s3tablescatalog", JacksonConfig.jsonMapper().readTree(
                    "{\"CreateDatabaseDefaultPermissions\":[],\"CreateTableDefaultPermissions\":[],"
                            + "\"AllowFullTableExternalDataAccess\":\"True\"}"), REGION);
            lakeFormation.registerResource(REGION, registration);
        });
        return role;
    }

    private void grant(String resource, String permission) {
        grant("arn:aws:iam::" + account + ":user/" + user, resource, permission);
    }

    private void grant(String principal, String resource, String permission) {
        GrantPermissionsRequest request = JacksonConfig.jsonMapper().readValue("{\"CatalogId\":\"" + account
                + ":s3tablescatalog/" + bucket + "\",\"Principal\":{\"DataLakePrincipalIdentifier\":\"" + principal
                + "\"},\"Resource\":" + resource + ",\"Permissions\":[\"" + permission + "\"]}",
                GrantPermissionsRequest.class);
        RequestScopes.runAs(account, REGION, () -> lakeFormation.grantPermissions(REGION, request));
    }

    /** Lets the user query with Athena, in Glue, have credentials of Lake Formation's, and what the statements say. */
    private void userMayInLakeFormation(String... statements) {
        userMayInGlue(String.join(",", statement("Allow", "glue:*", "*"),
                statement("Allow", "lakeformation:GetDataAccess", "*")), statements);
    }

    private void rolesPolicy(String role, String... statements) {
        RequestScopes.runAs(account, REGION, () -> iam.putRolePolicy(AwsArnUtils.afterLastSlash(role),
                "p", policyOf(String.join(",", statements))));
    }

    private void assertNotGranted(String permission, JsonPath execution) {
        assertEquals("FAILED", state(execution));
        assertThat(reason(execution), containsString("Insufficient Lake Formation permission(s): " + permission));
    }

    private static void write(S3Client client, String warehouse) {
        client.putObject(put -> put.bucket(warehouse).key(FILE), RequestBody.fromString("rows"));
    }

    private static String read(S3Client client, String warehouse) {
        return client.getObjectAsBytes(get -> get.bucket(warehouse).key(FILE)).asUtf8String();
    }

    /** A table of the namespace {@code sales}, made with a schema. */
    private GetTableResponse table(String name) {
        root.createTable(create -> create.tableBucketARN(bucketArn).namespace("sales").name(name)
                .format(OpenTableFormat.ICEBERG).metadata(with -> with.iceberg(iceberg -> iceberg.schema(schema ->
                        schema.fields(field -> field.name("id").type("long"))))));
        return root.getTable(get -> get.tableBucketARN(bucketArn).namespace("sales").name(name));
    }

    private static String warehouse(GetTableResponse table) {
        return table.warehouseLocation().substring("s3://".length());
    }

    private List<String> namespaces() {
        return root.listNamespaces(list -> list.tableBucketARN(bucketArn)).namespaces().stream()
                .map(NamespaceSummary::namespace).map(List::getFirst).sorted().toList();
    }

    private List<String> tables() {
        return root.listTables(list -> list.tableBucketARN(bucketArn)).tables().stream().map(TableSummary::name)
                .sorted().toList();
    }

    /** Lets the user query with Athena and take {@code action} on {@code resource}, and nothing else. */
    private void userMayOnly(String action, String resource) {
        userMay(statement("Allow", action, resource));
    }

    private void userMay(String... statements) {
        userMayInGlue(statement("Allow", "glue:*", "*"), statements);
    }

    /** Lets the user query with Athena, and in Glue and S3 Tables what the statements say. */
    private void userMayInGlue(String glue, String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "tables",
                policyOf(String.join(",", Stream.concat(Stream.of(statement("Allow", "athena:*", "*"), glue),
                        Arrays.stream(statements)).toList())));
    }

    /** Lets the user query with Athena, take every action of S3 Tables and {@code action} of Glue on {@code names}. */
    private void userMayOnlyInGlue(String action, String... names) {
        userMayInGlue(allowed(List.of(action), glue(names)), statement("Allow", "s3tables:*", "*"));
    }

    private static String allowed(List<String> actions, List<String> resources) {
        return String.join(",", resources.stream().map(resource -> statement("Allow", actions, resource)).toList());
    }

    /** The ARNs of Glue's {@code names} ({@code database/ops}), the catalog's path before each as AWS's guide has it. */
    private List<String> glue(String... names) {
        return Arrays.stream(names).map(name -> "arn:aws:glue:" + REGION + ":" + account + ":"
                + name.replaceFirst("/", "/s3tablescatalog/" + bucket + "/")).toList();
    }

    private static String denied(String action, String key, String value) {
        return conditional("Deny", action, "StringEquals", key, value);
    }

    /** {@code action} for what Athena asks for the user alone. */
    private static String through(String action) {
        return conditional("Allow", action, "ForAnyValue:StringEquals", "aws:CalledVia",
                AthenaService.ATHENA_PRINCIPAL);
    }

    private static String conditional(String effect, String action, String operator, String key, String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{\""
                + operator + "\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    /** The user's {@code query} in the namespace {@code sales} of the S3 Tables catalog, once it has ended. */
    private JsonPath run(String query) {
        String id = athena("StartQueryExecution", "{\"QueryString\":\"" + query + "\",\"QueryExecutionContext\":{"
                + "\"Catalog\":\"s3tablescatalog/" + bucket + "\",\"Database\":\"sales\"}}").statusCode(200)
                .extract().path("QueryExecutionId");
        return await().atMost(30, TimeUnit.SECONDS).until(() -> athena("GetQueryExecution",
                "{\"QueryExecutionId\":\"" + id + "\"}").statusCode(200).extract().jsonPath(),
                execution -> List.of("SUCCEEDED", "FAILED").contains(state(execution)));
    }

    private ValidatableResponse athena(String operation, String body) {
        return AthenaRequests.json(auth(accessKey, "athena"), operation, body);
    }

    private static String state(JsonPath execution) {
        return execution.getString("QueryExecution.Status.State");
    }

    private static String reason(JsonPath execution) {
        return execution.getString("QueryExecution.Status.StateChangeReason");
    }

    private static void assertSucceeded(JsonPath execution) {
        assertEquals("SUCCEEDED", state(execution), reason(execution));
    }

    private void assertRefused(String action, String resource, JsonPath execution) {
        assertEquals("FAILED", state(execution));
        assertThat(reason(execution), containsString("arn:aws:iam::" + account + ":user/" + user
                + " is not authorized to perform: " + action + " on resource: "));
        assertThat(reason(execution), containsString(resource));
    }

    private String prefix() {
        return "catalogs/" + account + ":s3tablescatalog:" + bucket;
    }

    /** A request of the engine's, with a token Athena gives it for the user's query. */
    private RequestSpecification engine() {
        String token = tokens.mint(account, REGION, Duration.ofMinutes(5), accessKey);
        cleanup.register(() -> tokens.revoke(token));
        return given().urlEncodingEnabled(false).header("Authorization", "Bearer " + token);
    }

    private ValidatableResponse get(String path) {
        return engine().when().get("/iceberg/v1/" + path).then();
    }

    private ValidatableResponse post(String path, String body) {
        return engine().contentType(ContentType.JSON).body(body).when().post("/iceberg/v1/" + path).then();
    }

    private static void assertForbidden(String action, ValidatableResponse response) {
        response.statusCode(403).body("error.type", equalTo("AccessDeniedException"))
                .body("error.message", containsString("is not authorized to perform: " + action));
    }
}
