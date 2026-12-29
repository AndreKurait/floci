package io.floci.aws.services.glue;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.lakeformation.LakeFormationService;
import io.floci.aws.services.lakeformation.model.DeregisterResourceRequest;
import io.floci.aws.services.lakeformation.model.RegisterResourceRequest;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.GlueRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.GetTableResponse;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.services.s3tables.model.TableSummary;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Base36Nanos.unique;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request signed for Glue on a table bucket's catalog needs the caller's permissions of S3 Tables beside Glue's: "you
 * need IAM permissions on both S3 Tables resources and Data Catalog objects to access resources"
 * (<a href="https://docs.aws.amazon.com/glue/latest/dg/glue-federation-s3tables.html">Glue Developer Guide</a>). Which
 * of them, the Amazon S3 user guide says of the same requests to S3 Tables' own endpoint
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html">user
 * guide</a>). Where Lake Formation vends the credentials, lakeformation:GetDataAccess is needed instead
 * (<a href="https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-glue-endpoint.html">user
 * guide</a>).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class GlueS3TablesCatalogIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String FILE = "data/part-0.parquet";
    private static final String LAKE_FORMATION = "lakeformation.amazonaws.com";
    private static final String GLUE = statement("Allow", "glue:*", "*");
    /** The settings of AWS's guide for a catalog under Lake Formation's access control. */
    private static final String LAKE_FORMATION_CONTROL = "{\"CreateDatabaseDefaultPermissions\":[],"
            + "\"CreateTableDefaultPermissions\":[],\"AllowFullTableExternalDataAccess\":\"True\"}";
    private static final String SET_PROPERTY =
            "{\"requirements\":[],\"updates\":[{\"action\":\"set-properties\",\"updates\":{\"owner\":\"me\"}}]}";
    private static final String CREATE = """
            {"name":"returns","schema":{"type":"struct","schema-id":0,
             "fields":[{"id":1,"name":"id","required":false,"type":"long"}]}}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    GlueCatalogService catalogs;

    @Inject
    LakeFormationService lakeFormation;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(740000000000L, 749999999999L));
    private final String user = unique("analyst-");
    private final String bucket = unique("lake-");
    private final String catalogId = "s3tablescatalog/" + bucket;
    private final S3TablesClient root = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final S3Client files = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
            Region.US_EAST_1);
    private String bucketArn;
    private GetTableResponse table;
    private String accessKey;

    @BeforeEach
    void createATableItsCatalogAndAUser() {
        bucketArn = root.createTableBucket(create -> create.name(bucket)).arn();
        root.createNamespace(create -> create.tableBucketARN(bucketArn).namespace("sales"));
        root.createTable(create -> create.tableBucketARN(bucketArn).namespace("sales").name("orders")
                .format(OpenTableFormat.ICEBERG).metadata(with -> with.iceberg(iceberg -> iceberg.schema(schema ->
                        schema.fields(field -> field.name("id").type("long"))))));
        table = root.getTable(get -> get.tableBucketARN(bucketArn).namespace("sales").name("orders"));
        files.putObject(put -> put.bucket(warehouse()).key(FILE), RequestBody.fromString("rows"));
        RequestScopes.runAs(account, REGION, () -> catalogs.createCatalog("s3tablescatalog",
                JacksonConfig.jsonMapper().readTree("{\"FederatedCatalog\":{\"Identifier\":\"" + bucketArn
                        + "\",\"ConnectionName\":\"aws:s3tables\"}}"), Map.of(), REGION));
        cleanup.register(() -> RequestScopes.runAs(account, REGION,
                () -> catalogs.deleteCatalog("s3tablescatalog", REGION)));
        accessKey = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId();
    }

    // Catches: a table made, changed or dropped with its data through Glue's Iceberg endpoint on an action of Glue alone.
    @Test
    void aRequestToGluesIcebergEndpointNeedsThePermissionsOfS3TablesToo() {
        String tables = "/namespaces/sales/tables";
        userMay(GLUE);
        assertForbidden("s3tables:GetTableBucket", signed().get("/iceberg/v1/config?warehouse=" + account
                + "%3As3tablescatalog%2F" + bucket).then());
        assertForbidden("s3tables:ListNamespaces", get("/namespaces"));
        assertForbidden("s3tables:GetNamespace", get("/namespaces/sales"));
        assertForbidden("s3tables:ListTables", get(tables));
        assertForbidden("s3tables:GetTableMetadataLocation", get(tables + "/orders"));
        signed().head(path(tables + "/orders")).then().statusCode(403);
        assertForbidden("s3tables:CreateNamespace", post("/namespaces", "{\"namespace\":[\"ops\"]}"));
        assertForbidden("s3tables:CreateTable", post(tables, CREATE));
        assertForbidden("s3tables:UpdateTableMetadataLocation", post(tables + "/orders", SET_PROPERTY));
        assertForbidden("s3tables:DeleteTable", signed().delete(path(tables + "/orders")).then());
        assertForbidden("s3tables:DeleteNamespace", signed().delete(path("/namespaces/sales")).then());
        userMay(GLUE, statement("Allow", "s3tables:GetTableMetadataLocation", "*"));
        assertForbidden("s3tables:GetTableData", get(tables + "/orders"));
        userMay(GLUE, statement("Allow", "s3tables:DeleteTable", bucketArn + "/table/another"));
        assertForbidden("s3tables:DeleteTable", signed().delete(path(tables + "/orders")).then());
        userMay(statement("Allow", "s3tables:*", "*"));
        assertForbidden("glue:DeleteTable", signed().delete(path(tables + "/orders")).then());
        assertEquals(List.of("orders"), tables());
        assertEquals("rows", files.getObjectAsBytes(get -> get.bucket(warehouse()).key(FILE)).asUtf8String());

        userMay(GLUE, statement("Allow", List.of("s3tables:GetTableMetadataLocation", "s3tables:GetTableData"),
                table.tableARN()));
        get(tables + "/orders").statusCode(200).body("metadata-location", equalTo(table.metadataLocation()));
        userMay(GLUE, statement("Allow", "s3tables:CreateTable", bucketArn),
                statement("Allow", "s3tables:PutTableData", bucketArn + "/table/*"));
        post(tables, CREATE).statusCode(200);
        userMay(GLUE, statement("Allow", "s3tables:DeleteTable", table.tableARN()));
        signed().delete(path(tables + "/orders")).then().statusCode(204);
        assertEquals(List.of("returns"), tables());
    }

    // Catches: a table bucket's namespaces and tables read through Glue's own API on an action of Glue alone, or the
    // default catalog held to a permission of S3 Tables.
    @Test
    void aReadOfTheCatalogThroughGluesApiNeedsThePermissionsOfS3TablesToo() {
        String catalog = "{\"CatalogId\":\"" + catalogId + "\"";
        Map<String, List<String>> reads = Map.of(
                "s3tables:GetTableBucket", List.of("GetCatalog", "}"),
                "s3tables:ListNamespaces", List.of("GetDatabases", "}"),
                "s3tables:GetNamespace", List.of("GetDatabase", ",\"Name\":\"sales\"}"),
                "s3tables:GetTable", List.of("GetTable", ",\"DatabaseName\":\"sales\",\"Name\":\"orders\"}"),
                "s3tables:ListTables", List.of("GetTables", ",\"DatabaseName\":\"sales\"}"));
        reads.forEach((action, read) -> {
            String body = catalog + read.getLast();
            userMay(GLUE);
            glue(read.getFirst(), body).statusCode(400).body("__type", containsString("AccessDeniedException"))
                    .body("message", containsString("is not authorized to perform: " + action + " on resource: "));
            userMay(GLUE, statement("Allow", action, "s3tables:GetTable".equals(action) ? table.tableARN()
                    : bucketArn));
            glue(read.getFirst(), body).statusCode(200);
        });
        userMay(GLUE);
        glue("SearchTables", catalog + "}").statusCode(400)
                .body("message", containsString("is not authorized to perform: s3tables:ListTables"));
        glue("GetDatabases", "{}").statusCode(200);
        glue("GetCatalog", "{\"CatalogId\":\"s3tablescatalog\"}").statusCode(200);
    }

    // Catches: a client with the policy AWS's guide has for Lake Formation's access control refused, one without
    // lakeformation:GetDataAccess let through, or the registered role doing what its own policy doesn't permit.
    @Test
    void whereLakeFormationVendsTheCredentialsItsPermissionIsNeededInstead() {
        String orders = "/namespaces/sales/tables/orders";
        String all = "arn:aws:s3tables:" + REGION + ":" + account + ":bucket/*";
        String role = role(LAKE_FORMATION, statement("Allow", "s3tables:*", all));
        String access = statement("Allow", "lakeformation:GetDataAccess", "*");
        setCatalog(LAKE_FORMATION_CONTROL);
        for (String registered : List.of(bucketArn, all)) {
            Runnable deregister = register(registered, role, true, null);
            userMay(GLUE);
            assertForbidden("lakeformation:GetDataAccess", get(orders));
            assertForbidden("lakeformation:GetDataAccess", signed().delete(path(orders)).then());
            userMay(GLUE, access);
            get(orders).statusCode(200);
            glue("GetTable", "{\"CatalogId\":\"" + catalogId + "\",\"DatabaseName\":\"sales\",\"Name\":\"orders\"}")
                    .statusCode(200);
            deregister.run();
            assertForbidden("s3tables:GetTableMetadataLocation", get(orders));
        }
        Runnable reads = register(all, role(LAKE_FORMATION, statement("Allow", "s3tables:Get*", all)), true, null);
        get(orders).statusCode(200);
        assertForbidden("s3tables:DeleteTable", signed().delete(path(orders)).then());
        assertEquals(List.of("orders"), tables());
        reads.run();
        register(all, role, true, null);
        signed().delete(path(orders)).then().statusCode(204);
        assertEquals(List.of(), tables());
    }

    // Catches: a caller spared the permissions of S3 Tables by a registration, a role or a catalog that vends nothing.
    @Test
    void whereLakeFormationVendsNoCredentialsTheCallersPermissionsOfS3TablesAreNeeded() {
        String all = "arn:aws:s3tables:" + REGION + ":" + account + ":bucket/*";
        String may = statement("Allow", "s3tables:*", all);
        String role = role(LAKE_FORMATION, may);
        userMay(GLUE, statement("Allow", "lakeformation:GetDataAccess", "*"));
        Runnable registered = register(all, role, true, null);
        assertCallersPermissionsNeeded("a catalog that says nothing of its access control");
        String iamControl = "[{\"Principal\":{\"DataLakePrincipalIdentifier\":\"IAM_ALLOWED_PRINCIPALS\"},"
                + "\"Permissions\":[\"ALL\"]}]";
        for (String kind : List.of("Database", "Table")) {
            setCatalog(LAKE_FORMATION_CONTROL);
            setCatalog("{\"Create" + kind + "DefaultPermissions\":" + iamControl + "}");
            assertCallersPermissionsNeeded(kind + " permissions left to IAM");
        }
        setCatalog(LAKE_FORMATION_CONTROL);
        setCatalog("{\"AllowFullTableExternalDataAccess\":\"False\"}");
        assertCallersPermissionsNeeded("a catalog that lets no engine have vended credentials");
        setCatalog(LAKE_FORMATION_CONTROL);
        registered.run();
        assertCallersPermissionsNeeded("no registration");
        Map<String, Supplier<Runnable>> registrations = Map.of(
                "another bucket", () -> register(bucketArn + "-2", role, true, null),
                "the service-linked role", () -> register(all, null, true, null),
                "no federated resource", () -> register(all, role, null, null),
                "hybrid access", () -> register(all, role, true, true),
                "a role that isn't there", () -> register(all, role + "-2", true, null),
                "a role for another service", () -> register(all, role("glue.amazonaws.com", may), true, null),
                "a role without permissions", () -> register(all, role(LAKE_FORMATION, GLUE), true, null));
        registrations.forEach((what, register) -> {
            Runnable deregister = register.get();
            assertCallersPermissionsNeeded(what);
            deregister.run();
        });
        register(all, role, true, null);
        register(bucketArn, role, true, true);
        assertCallersPermissionsNeeded("hybrid access to the bucket, whatever holds for every bucket");
        assertEquals(List.of("orders"), tables());
    }

    private void assertCallersPermissionsNeeded(String what) {
        String orders = "/namespaces/sales/tables/orders";
        assertEquals(403, signed().get(path(orders)).statusCode(), what);
        assertForbidden("s3tables:DeleteTable", signed().delete(path(orders)).then());
    }

    private void setCatalog(String input) {
        RequestScopes.runAs(account, REGION, () -> catalogs.updateCatalog("s3tablescatalog",
                JacksonConfig.jsonMapper().readTree(input), REGION));
    }

    /** A role {@code service} may assume for this account alone, as AWS's guide has its trust policy. */
    private String role(String service, String may) {
        String trust = policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"" + service
                + "\"},\"Action\":[\"sts:AssumeRole\",\"sts:SetContext\",\"sts:SetSourceIdentity\"],"
                + "\"Condition\":{\"StringEquals\":{\"aws:SourceAccount\":\"" + account + "\"}}}");
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", unique("vends-"), trust,
                policyOf(may));
    }

    /** Registers {@code arn} with Lake Formation, and answers what takes it out again. */
    private Runnable register(String arn, String role, Boolean federated, Boolean hybrid) {
        RequestScopes.runAs(account, REGION, () -> {
            RegisterResourceRequest request = new RegisterResourceRequest();
            request.setResourceArn(arn);
            request.setRoleArn(role);
            request.setUseServiceLinkedRole(role == null);
            request.setWithFederation(federated);
            request.setHybridAccessEnabled(hybrid);
            lakeFormation.registerResource(REGION, request);
        });
        return () -> RequestScopes.runAs(account, REGION, () -> {
            DeregisterResourceRequest request = new DeregisterResourceRequest();
            request.setResourceArn(arn);
            lakeFormation.deregisterResource(REGION, request);
        });
    }

    private void userMay(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "catalog",
                policyOf(String.join(",", statements)));
    }

    private String warehouse() {
        return table.warehouseLocation().substring("s3://".length());
    }

    private List<String> tables() {
        return root.listTables(list -> list.tableBucketARN(bucketArn)).tables().stream().map(TableSummary::name)
                .sorted().toList();
    }

    private String path(String below) {
        return "/iceberg/v1/catalogs/s3tablescatalog:" + bucket + below;
    }

    private RequestSpecification signed() {
        return given().urlEncodingEnabled(false).header("Authorization", auth(accessKey, "glue")).when();
    }

    private ValidatableResponse get(String below) {
        return signed().get(path(below)).then();
    }

    private ValidatableResponse post(String below, String body) {
        return signed().contentType(ContentType.JSON).body(body).post(path(below)).then();
    }

    private ValidatableResponse glue(String operation, String body) {
        return GlueRequests.call(operation, accessKey, REGION, body);
    }

    private static void assertForbidden(String action, ValidatableResponse response) {
        response.statusCode(403).body("error.type", equalTo("AccessDeniedException"))
                .body("error.message", containsString("is not authorized to perform: " + action + " on resource: "));
    }
}
