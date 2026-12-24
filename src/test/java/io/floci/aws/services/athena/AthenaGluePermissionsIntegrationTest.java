package io.floci.aws.services.athena;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Base36Nanos.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Athena runs a DDL statement against the Glue Data Catalog with the caller's identity, so under IAM enforcement the
 * statement needs the Glue permissions Athena's user guide gives it. A caller without them still starts the query,
 * which fails with AWS's reason, "Insufficient permissions to execute the query." and the denial of the first Glue
 * request refused. The policies granted here are the guide's examples for each statement, with this test's names.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AthenaGluePermissionsIntegrationTest {

    private static final String ADMIN = "test";
    private static final String GLUE = "arn:aws:glue:us-east-1:000000000000:";
    private static final String ATHENA = "{\"Effect\":\"Allow\",\"Action\":\"athena:*\",\"Resource\":\"*\"}";

    @TestHTTPResource("/")
    static URI baseUri;

    @Inject
    IamEnforcementFilter enforcement;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createDatabaseWithoutGluePermissionsFailsTheQueryAndCreatesNothing() {
        String database = "perm_db_" + suffix();
        User user = user("athena-perm-db");
        user.policy(ATHENA);

        JsonPath failed = user.run("CREATE DATABASE " + database);
        assertEquals("FAILED", failed.getString("QueryExecution.Status.State"));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: glue:GetDatabase on resource: " + GLUE
                + "catalog because no identity-based policy allows the glue:GetDatabase action ",
                failed.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400)
                .body("__type", equalTo("EntityNotFoundException"));

        user.policy(ATHENA + "," + allow(new String[]{"glue:GetDatabase", "glue:CreateDatabase"},
                GLUE + "catalog", GLUE + "database/" + database));
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        assertEquals("SUCCEEDED", user.run("CREATE DATABASE " + database).getString("QueryExecution.Status.State"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(200);
    }

    @Test
    void createTableNeedsEveryActionOfTheGuidesPolicyOnTheCatalogDatabaseAndTable() {
        String database = database();
        String table = "orders";
        String create = "CREATE EXTERNAL TABLE " + database + "." + table
                + " (id string) LOCATION 's3://athena-perm-" + suffix() + "/orders/'";
        String databaseStatement = allow(new String[]{"glue:GetDatabase", "glue:GetDatabases"}, GLUE + "catalog",
                GLUE + "database/" + database);
        String[] tableResources = {GLUE + "catalog", GLUE + "database/" + database,
                GLUE + "table/" + database + "/" + table};
        User user = user("athena-perm-table");
        user.policy(ATHENA + "," + databaseStatement + ","
                + allow(new String[]{"glue:GetTables", "glue:GetTable", "glue:CreateTable"}, tableResources));

        JsonPath failed = user.run(create);
        assertEquals("FAILED", failed.getString("QueryExecution.Status.State"));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: glue:GetPartitions on resource: " + GLUE
                + "catalog because no identity-based policy allows the glue:GetPartitions action ",
                failed.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetTable", "{\"DatabaseName\":\"" + database + "\",\"Name\":\"" + table + "\"}").statusCode(400);

        user.policy(ATHENA + "," + databaseStatement + "," + allow(new String[]{"glue:GetTables", "glue:GetTable",
                "glue:GetPartitions", "glue:CreateTable"}, tableResources));
        assertEquals("SUCCEEDED", user.run(create).getString("QueryExecution.Status.State"));
        glue("GetTable", "{\"DatabaseName\":\"" + database + "\",\"Name\":\"" + table + "\"}").statusCode(200);
    }

    /**
     * Athena writes an Iceberg table's first metadata file with its caller's S3 permissions: "their permissions pass
     * through Athena to determine what Athena can access" (Athena user guide, Control access to Amazon S3 from Athena).
     */
    @Test
    void createIcebergTableNeedsTheCallersPutObjectOnTheTablesMetadata() {
        String database = database();
        String bucket = bucket("athena-perm-iceberg");
        String create = "CREATE TABLE " + database + ".events (id bigint) LOCATION 's3://" + bucket
                + "/events/' TBLPROPERTIES ('table_type'='ICEBERG')";
        String lookup = "{\"DatabaseName\":\"" + database + "\",\"Name\":\"events\"}";
        String metadata = "arn:aws:s3:::" + bucket + "/events/metadata/*";
        String allowed = ATHENA + "," + allow(new String[]{"glue:*"}, "*");
        User user = user("athena-perm-iceberg");
        user.policy(allowed);

        JsonPath failed = user.run(create);

        assertEquals("FAILED", failed.getString("QueryExecution.Status.State"));
        String reason = failed.getString("QueryExecution.Status.StateChangeReason");
        assertTrue(reason.contains(user.name() + " is not authorized to perform: s3:PutObject on resource: "
                + "\"arn:aws:s3:::" + bucket + "/events/metadata/00000-"), reason);
        glue("GetTable", lookup).statusCode(400).body("__type", equalTo("EntityNotFoundException"));

        user.policy(allowed + ",{\"Effect\":\"Allow\",\"Action\":\"s3:PutObject\",\"Resource\":\"" + metadata + "\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"athena.amazonaws.com\"}}}");
        JsonPath created = user.run(create);
        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"),
                created.getString("QueryExecution.Status.StateChangeReason"));
        String written = glue("GetTable", lookup).statusCode(200).extract()
                .path("Table.Parameters.metadata_location");
        cleanup.register(() -> glue("DeleteTable", "{\"DatabaseName\":\"" + database + "\",\"Name\":\"events\"}"));
        cleanup.register(() -> s3().when().delete(written.substring("s3:/".length())).then().statusCode(204));
    }

    /**
     * The guide's DROP TABLE policy is for a partitioned table, "If your table does not have partitions, do not
     * include partition actions", so a table without them drops without those; a deny on the table holds.
     */
    @Test
    void dropTableOfATableWithoutPartitionsNeedsNoPartitionActionAndADenyOnTheTableHolds() {
        String database = database();
        String table = "events";
        glue("CreateTable", "{\"DatabaseName\":\"" + database + "\",\"TableInput\":{\"Name\":\"" + table + "\"}}")
                .statusCode(200);
        String tableArn = GLUE + "table/" + database + "/" + table;
        String withoutPartitions = allow(new String[]{"glue:GetDatabase", "glue:GetTable", "glue:DeleteTable"},
                GLUE + "catalog", GLUE + "database/" + database, tableArn);
        User user = user("athena-perm-drop");
        user.policy(ATHENA + "," + withoutPartitions + ",{\"Effect\":\"Deny\",\"Action\":\"glue:DeleteTable\","
                + "\"Resource\":\"" + tableArn + "\"}");

        JsonPath denied = user.run("DROP TABLE " + database + "." + table);
        assertEquals("FAILED", denied.getString("QueryExecution.Status.State"));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: glue:DeleteTable on resource: " + tableArn
                + " with an explicit deny in an identity-based policy ",
                denied.getString("QueryExecution.Status.StateChangeReason"));

        user.policy(ATHENA + "," + withoutPartitions);
        assertEquals("SUCCEEDED", user.run("DROP TABLE " + database + "." + table)
                .getString("QueryExecution.Status.State"));
        glue("GetTable", "{\"DatabaseName\":\"" + database + "\",\"Name\":\"" + table + "\"}").statusCode(400);
    }

    /**
     * Glue names a database and a table in an ARN lowercase, as it stores them, so a deny on that ARN holds however
     * the statement or the query's context database spells the name.
     */
    @Test
    void aDenyOnALowercaseNameHoldsWhateverCaseTheQuerySpellsItIn() {
        String database = "perm_db_" + suffix();
        User user = user("athena-perm-case");
        String allowGlue = "{\"Effect\":\"Allow\",\"Action\":\"glue:*\",\"Resource\":\"*\"}";
        user.policy(ATHENA + "," + allowGlue + ",{\"Effect\":\"Deny\",\"Action\":\"glue:CreateDatabase\",\"Resource\":\""
                + GLUE + "database/" + database + "\"}");
        JsonPath created = user.run("CREATE DATABASE " + database.toUpperCase(Locale.ROOT));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: glue:CreateDatabase on resource: " + GLUE + "database/"
                + database + " with an explicit deny in an identity-based policy ",
                created.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);

        String existing = database();
        user.policy(ATHENA + "," + allowGlue + ",{\"Effect\":\"Deny\",\"Action\":\"glue:CreateTable\",\"Resource\":\""
                + GLUE + "table/" + existing + "/*\"}");
        JsonPath table = user.run("CREATE EXTERNAL TABLE Orders (id string) LOCATION 's3://athena-perm-" + suffix()
                + "/orders/'", existing.toUpperCase(Locale.ROOT));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: glue:CreateTable on resource: " + GLUE + "table/"
                + existing + "/orders with an explicit deny in an identity-based policy ",
                table.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetTable", "{\"DatabaseName\":\"" + existing + "\",\"Name\":\"orders\"}").statusCode(400);
    }

    @Test
    void ddlNeedsToBeAllowedToWriteItsResultAndChangesNothingWithoutIt() {
        String database = "perm_db_" + suffix();
        String bucket = bucket("athena-perm-results");
        String glue = allow(new String[]{"glue:GetDatabase", "glue:CreateDatabase"}, GLUE + "catalog",
                GLUE + "database/" + database);
        User user = user("athena-perm-result");
        user.policy(ATHENA + "," + glue);

        JsonPath failed = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");
        String id = failed.getString("QueryExecution.QueryExecutionId");
        assertEquals("FAILED", failed.getString("QueryExecution.Status.State"));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: s3:PutObject on resource: arn:aws:s3:::" + bucket
                + "/ddl/" + id + ".txt because no identity-based policy allows the s3:PutObject action ",
                failed.getString("QueryExecution.Status.StateChangeReason"));
        // Naming the bucket Floci writes to by default is a location like any other.
        assertEquals("FAILED", user.run("CREATE DATABASE " + database, null, "s3://floci-athena-results/private/")
                .getString("QueryExecution.Status.State"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);

        user.policy(ATHENA + "," + glue + "," + allow(new String[]{"s3:PutObject"}, "arn:aws:s3:::" + bucket + "/ddl/*"));
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        JsonPath created = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");
        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"));
        deleteResult(created);
    }

    /**
     * A policy's conditions on the encryption of an object are asked of the result Athena writes, and S3 asks AWS KMS
     * for its key as the caller. A result that cannot be encrypted fails the statement before it changes anything.
     */
    @Test
    void ddlWritesItsResultUnderTheKeyAskedForOnlyWhereTheCallerMayUseIt() {
        String database = "perm_db_" + suffix();
        String bucket = bucket("athena-perm-key");
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ADMIN, "kms"), "alias/" + bucket);
        String output = "s3://" + bucket + "/ddl/";
        String keyId = key.substring(key.lastIndexOf('/') + 1);
        String allowed = ATHENA + "," + allow(new String[]{"glue:*"}, "*") + ",{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:PutObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/ddl/*\",\"Condition\":{"
                + "\"StringEquals\":{\"s3:x-amz-server-side-encryption\":\"aws:kms\","
                + "\"s3:x-amz-server-side-encryption-aws-kms-key-id\":\"" + key + "\"}}}";
        User user = user("athena-perm-key");
        user.policy(allowed);

        assertRefused(user.run("CREATE DATABASE " + database, null, output), "s3:PutObject");
        assertRefused(user.run("CREATE DATABASE " + database, null, output, keyId), "kms:GenerateDataKey");
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);

        user.policy(allowed + ",{\"Effect\":\"Allow\",\"Action\":\"kms:GenerateDataKey\",\"Resource\":\"" + key
                + "\",\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"athena.amazonaws.com\"}}}");
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        JsonPath created = user.run("CREATE DATABASE " + database, null, output, keyId);
        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"),
                created.getString("QueryExecution.Status.StateChangeReason"));
        s3().when().head(resultPath(created)).then().statusCode(200)
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(key));
        deleteResult(created);
    }

    /**
     * The canned ACL goes with the write, whose policies see it and which needs {@code s3:PutObjectAcl} beside
     * {@code s3:PutObject}, and so does the account expected to own the bucket.
     */
    @Test
    void ddlWritesItsResultWithTheAclAndToTheOwnerAskedFor() {
        String database = "perm_db_" + suffix();
        String bucket = bucket("athena-perm-acl");
        String output = "s3://" + bucket + "/ddl/";
        String acl = ",\"AclConfiguration\":{\"S3AclOption\":\"BUCKET_OWNER_FULL_CONTROL\"}";
        String put = ATHENA + "," + allow(new String[]{"glue:*"}, "*") + ",{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:PutObject\",\"Resource\":\"arn:aws:s3:::" + bucket + "/ddl/*\",\"Condition\":{"
                + "\"StringEquals\":{\"s3:x-amz-acl\":\"bucket-owner-full-control\"}}}";
        String create = "CREATE DATABASE " + database;
        User user = user("athena-perm-acl");
        user.policy(put);

        assertRefused(user.run(create, null, output), "s3:PutObject");
        assertRefused(user.runWith(create, null, output, acl), "s3:PutObjectAcl");
        user.policy(put + "," + allow(new String[]{"s3:PutObjectAcl"}, "arn:aws:s3:::" + bucket + "/ddl/*"));
        JsonPath foreign = user.runWith(create, null, output, acl + ",\"ExpectedBucketOwner\":\"111122223333\"");
        assertEquals("FAILED", foreign.getString("QueryExecution.Status.State"));
        assertEquals("Access Denied", foreign.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);

        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        JsonPath created = user.runWith(create, null, output, acl + ",\"ExpectedBucketOwner\":\"000000000000\"");
        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"),
                created.getString("QueryExecution.Status.StateChangeReason"));
        deleteResult(created);
    }

    /** Results are read as whoever asks for them, through Athena, and a refusal is never taken for no rows. */
    @Test
    void resultsUnderAKeyAreReadOnlyByACallerWhoMayDecryptThemThroughAthena() {
        String database = database();
        String bucket = bucket("athena-perm-read");
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ADMIN, "kms"), "alias/" + bucket);
        glue("CreateTable", "{\"DatabaseName\":\"" + database + "\",\"TableInput\":{\"Name\":\"orders\","
                + "\"PartitionKeys\":[{\"Name\":\"day\",\"Type\":\"string\"}],\"StorageDescriptor\":{"
                + "\"Location\":\"s3://" + bucket + "/orders/\"}}}").statusCode(200);
        glue("CreatePartition", "{\"DatabaseName\":\"" + database + "\",\"TableName\":\"orders\","
                + "\"PartitionInput\":{\"Values\":[\"monday\"]}}").statusCode(200);
        String allowed = ATHENA + "," + allow(new String[]{"glue:*", "s3:*", "kms:GenerateDataKey"}, "*");
        User user = user("athena-perm-read");
        user.policy(allowed);
        JsonPath shown = user.run("SHOW PARTITIONS orders", database, "s3://" + bucket + "/results/", key);
        assertEquals("SUCCEEDED", shown.getString("QueryExecution.Status.State"),
                shown.getString("QueryExecution.Status.StateChangeReason"));
        cleanup.register(() -> deleteResult(shown));
        String id = shown.getString("QueryExecution.QueryExecutionId");

        user.results(id).statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("is not authorized to perform: kms:Decrypt"));

        user.policy(allowed + ",{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key
                + "\",\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"athena.amazonaws.com\"}}}");
        user.results(id).statusCode(200).body("ResultSet.Rows[1].Data[0].VarCharValue", equalTo("day=monday"));
    }

    /** The permission to call GetQueryResults alone gives nobody what a location of the account's own holds. */
    @Test
    void resultsAreReadOnlyByACallerWhoMayGetTheirObject() {
        String database = database();
        String bucket = bucket("athena-perm-get");
        glue("CreateTable", "{\"DatabaseName\":\"" + database + "\",\"TableInput\":{\"Name\":\"orders\","
                + "\"PartitionKeys\":[{\"Name\":\"day\",\"Type\":\"string\"}],\"StorageDescriptor\":{"
                + "\"Location\":\"s3://" + bucket + "/orders/\"}}}").statusCode(200);
        User user = user("athena-perm-get");
        String allowed = ATHENA + "," + allow(new String[]{"glue:*", "s3:PutObject"}, "*");
        user.policy(allowed);
        JsonPath shown = user.run("SHOW PARTITIONS orders", database, "s3://" + bucket + "/results/");
        cleanup.register(() -> deleteResult(shown));
        String id = shown.getString("QueryExecution.QueryExecutionId");

        user.results(id).statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("is not authorized to perform: s3:GetObject"));

        user.policy(allowed + "," + allow(new String[]{"s3:GetObject"}, "arn:aws:s3:::" + bucket + "/results/*"));
        user.results(id).statusCode(200).body("ResultSet.Rows[0].Data[0].VarCharValue", equalTo("partition"));

        String ofFloci = user.run("SHOW PARTITIONS orders", database)
                .getString("QueryExecution.QueryExecutionId");
        user.policy(allowed);
        user.results(ofFloci).statusCode(200);
    }

    private static void assertRefused(JsonPath execution, String action) {
        assertEquals("FAILED", execution.getString("QueryExecution.Status.State"));
        String reason = execution.getString("QueryExecution.Status.StateChangeReason");
        assertTrue(reason.contains("is not authorized to perform: " + action), reason);
    }

    /** Athena writes to the caller's bucket and never makes it: without it the statement fails and changes nothing. */
    @Test
    void ddlWhoseResultBucketDoesNotExistFailsMakesNoBucketAndChangesNothing() {
        String existing = database();
        String database = "perm_db_" + suffix();
        String bucket = "athena-perm-missing-" + suffix();
        User user = user("athena-perm-missing");
        user.policy(ATHENA + ",{\"Effect\":\"Allow\",\"Action\":[\"glue:*\",\"s3:*\"],\"Resource\":\"*\"}");

        JsonPath created = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");
        JsonPath table = user.run("CREATE EXTERNAL TABLE " + existing + ".orders (id string) LOCATION 's3://" + bucket
                + "/orders/'", null, "s3://" + bucket + "/ddl/");

        for (JsonPath failed : List.of(created, table)) {
            assertEquals("FAILED", failed.getString("QueryExecution.Status.State"));
            assertEquals("The specified bucket does not exist",
                    failed.getString("QueryExecution.Status.StateChangeReason"));
        }
        s3().when().head("/" + bucket).then().statusCode(404);
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);
        glue("GetTable", "{\"DatabaseName\":\"" + existing + "\",\"Name\":\"orders\"}").statusCode(400);
    }

    /** A location that names no S3 bucket is refused before any permission is decided, for a statement or a query. */
    @Test
    void aResultLocationThatIsNotAnS3PathFailsTheStatementAndTheQueryAndChangesNothing() {
        String existing = database();
        String database = "perm_db_" + suffix();
        User user = user("athena-perm-path");
        user.policy(ATHENA + ",{\"Effect\":\"Allow\",\"Action\":[\"glue:*\",\"s3:*\"],\"Resource\":\"*\"}");

        for (String location : List.of("s3a://athena-perm-path/ddl/", "athena-perm-path/ddl/", "s3:///ddl/", "s3://")) {
            for (String statement : List.of("CREATE DATABASE " + database, "SELECT 1",
                    "CREATE EXTERNAL TABLE " + existing + ".orders (id string) "
                            + "LOCATION 's3://athena-perm-path/orders/'")) {
                JsonPath failed = user.run(statement, null, location);
                assertEquals("FAILED", failed.getString("QueryExecution.Status.State"), location + " " + statement);
                assertEquals("The query results location must be an S3 path such as s3://path/to/query/bucket/",
                        failed.getString("QueryExecution.Status.StateChangeReason"));
            }
        }
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);
        glue("GetTable", "{\"DatabaseName\":\"" + existing + "\",\"Name\":\"orders\"}").statusCode(400);
    }

    /** Athena writes the result with the caller's identity, so its write carries {@code aws:CalledVia} as Athena's. */
    @Test
    void aDenyOnWhatAthenaIsCalledForHoldsForDdlAndItsResult() {
        String database = "perm_db_" + suffix();
        String bucket = bucket("athena-perm-via");
        String allowed = ATHENA + ",{\"Effect\":\"Allow\",\"Action\":[\"glue:*\",\"s3:*\"],\"Resource\":\"*\"}";
        User user = user("athena-perm-via");
        user.policy(allowed + ",{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"athena.amazonaws.com\"}}}");

        JsonPath denied = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");

        assertEquals("FAILED", denied.getString("QueryExecution.Status.State"));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: s3:PutObject on resource: arn:aws:s3:::" + bucket
                + "/ddl/" + denied.getString("QueryExecution.QueryExecutionId")
                + ".txt with an explicit deny in an identity-based policy ",
                denied.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);

        user.policy(allowed + ",{\"Effect\":\"Deny\",\"Action\":\"glue:CreateDatabase\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"athena.amazonaws.com\"}}}");
        JsonPath deniedByGlue = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");
        assertEquals("FAILED", deniedByGlue.getString("QueryExecution.Status.State"));
        assertEquals("Insufficient permissions to execute the query. User: arn:aws:iam::000000000000:user/"
                + user.name() + " is not authorized to perform: glue:CreateDatabase on resource: " + GLUE
                + "catalog with an explicit deny in an identity-based policy ",
                deniedByGlue.getString("QueryExecution.Status.StateChangeReason"));
        glue("GetDatabase", "{\"Name\":\"" + database + "\"}").statusCode(400);

        user.policy(allowed);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        JsonPath created = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");
        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"));
        deleteResult(created);
    }

    /** With no location configured the result goes to Floci's own bucket, which the caller needs no permission for. */
    @Test
    void ddlWithNoResultLocationWritesToFlocisOwnBucket() {
        String database = "perm_db_" + suffix();
        User user = user("athena-perm-default");
        user.policy(ATHENA + "," + allow(new String[]{"glue:GetDatabase", "glue:CreateDatabase"}, GLUE + "catalog",
                GLUE + "database/" + database));

        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        JsonPath created = user.run("CREATE DATABASE " + database);

        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"),
                created.getString("QueryExecution.Status.StateChangeReason"));
        s3().when().get(resultPath(created)).then().statusCode(200);
        deleteResult(created);
    }

    @Test
    void aGrantOnTheOutputBucketsTagsLetsDdlWriteItsResult() {
        String database = "perm_db_" + suffix();
        String bucket = bucket("athena-perm-tags");
        s3().body("<Tagging><TagSet><Tag><Key>team</Key><Value>blue</Value></Tag></TagSet></Tagging>")
                .when().put("/" + bucket + "?tagging").then().statusCode(204);
        s3().body("<AbacStatus xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Status>Enabled</Status></AbacStatus>")
                .when().put("/" + bucket + "?abac").then().statusCode(200);
        String glue = allow(new String[]{"glue:GetDatabase", "glue:CreateDatabase"}, GLUE + "catalog",
                GLUE + "database/" + database);
        User user = user("athena-perm-tags");
        user.policy(ATHENA + "," + glue + ",{\"Effect\":\"Allow\",\"Action\":\"s3:PutObject\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}}");

        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        JsonPath created = user.run("CREATE DATABASE " + database, null, "s3://" + bucket + "/ddl/");

        assertEquals("SUCCEEDED", created.getString("QueryExecution.Status.State"),
                created.getString("QueryExecution.Status.StateChangeReason"));
        deleteResult(created);
    }

    /** A bucket the admin creates for one test, deleted afterwards, once the test deleted what it holds. */
    private String bucket(String name) {
        String bucket = name + "-" + suffix();
        s3().when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> s3().when().delete("/" + bucket).then().statusCode(204));
        return bucket;
    }

    /** The path of a query's result object, {@code /bucket/key}. */
    private static String resultPath(JsonPath execution) {
        return execution.getString("QueryExecution.ResultConfiguration.OutputLocation").substring("s3:/".length());
    }

    private static void deleteResult(JsonPath execution) {
        s3().when().delete(resultPath(execution)).then().statusCode(204);
    }

    /** A {@code CREATE TABLE AS} learns its partitions while it runs, so it checks their folders then. */
    @Test
    void theCallersPermissionsAreStillCheckedAfterItsRequestWasAnswered() {
        User user = user("athena-perm-later");
        user.policy(allow(new String[]{"s3:PutObject"}, "arn:aws:s3:::data/t/*")
                + ",{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\","
                + "\"Resource\":\"arn:aws:s3:::data/t/region=eu/*\"}");
        BiFunction<String, String, Optional<String>> check = RequestScopes.callAsCaller("000000000000", "us-east-1",
                user.accessKeyId(), null, () -> enforcement.serviceRequestCheck(AthenaService.ATHENA_PRINCIPAL));

        assertTrue(check.apply("s3:PutObject", "arn:aws:s3:::data/t/region=us/f").isEmpty());
        assertTrue(check.apply("s3:PutObject", "arn:aws:s3:::data/t/region=eu/f").orElseThrow()
                .contains("explicit deny"));
        assertTrue(check.apply("s3:PutObject", "arn:aws:s3:::other/f").isPresent());
    }

    /** A Glue database the admin creates for one test, deleted afterwards. */
    private String database() {
        String database = "perm_db_" + suffix();
        glue("CreateDatabase", "{\"DatabaseInput\":{\"Name\":\"" + database + "\"}}").statusCode(200);
        cleanup.register(() -> glue("DeleteDatabase", "{\"Name\":\"" + database + "\"}"));
        return database;
    }

    private User user(String name) {
        String userName = name + "-" + suffix();
        return new User(userName, EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"),
                userName).accessKeyId());
    }

    private static String allow(String[] actions, String... resources) {
        return "{\"Effect\":\"Allow\",\"Action\":[\"" + String.join("\",\"", actions) + "\"],\"Resource\":[\""
                + String.join("\",\"", resources) + "\"]}";
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", auth(ADMIN, "s3")).contentType("application/xml");
    }

    private static ValidatableResponse glue(String operation, String body) {
        return given().header("Authorization", auth(ADMIN, "glue")).header("X-Amz-Target", "AWSGlue." + operation)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }

    /** An IAM user whose one inline policy each step replaces. */
    private record User(String name, String accessKeyId) {

        void policy(String statements) {
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), name, "p",
                    "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        }

        /** Starts the statement, which the request itself never refuses, and returns its execution once it ends. */
        JsonPath run(String query) {
            return run(query, null);
        }

        /** As {@link #run(String)}, with {@code database} as the query's context database when given. */
        JsonPath run(String query, String database) {
            return run(query, database, null);
        }

        /** As {@link #run(String, String)}, with the query's result going to {@code output} when given. */
        JsonPath run(String query, String database, String output) {
            return run(query, database, output, null);
        }

        /** As {@link #run(String, String, String)}, with the result under the KMS key {@code kmsKey} when given. */
        JsonPath run(String query, String database, String output, String kmsKey) {
            return runWith(query, database, output, kmsKey == null ? "" : ",\"EncryptionConfiguration\":{"
                    + "\"EncryptionOption\":\"SSE_KMS\",\"KmsKey\":\"" + kmsKey + "\"}");
        }

        /** As {@link #run(String, String, String)}, with the further members {@code settings} of the configuration. */
        JsonPath runWith(String query, String database, String output, String settings) {
            String context = database == null ? "" : ",\"QueryExecutionContext\":{\"Database\":\"" + database + "\"}";
            String result = output == null ? "" : ",\"ResultConfiguration\":{\"OutputLocation\":\"" + output + "\""
                    + settings + "}";
            String id = athena("StartQueryExecution", "{\"QueryString\":\"" + query.replace("\"", "\\\"") + "\""
                    + context + result + "}").statusCode(200).extract().path("QueryExecutionId");
            return athena("GetQueryExecution", "{\"QueryExecutionId\":\"" + id + "\"}").statusCode(200).extract()
                    .jsonPath();
        }

        ValidatableResponse results(String id) {
            return athena("GetQueryResults", "{\"QueryExecutionId\":\"" + id + "\"}");
        }

        private ValidatableResponse athena(String operation, String body) {
            return given().header("Authorization", auth(accessKeyId, "athena"))
                    .header("X-Amz-Target", "AmazonAthena." + operation).contentType("application/x-amz-json-1.1")
                    .body(body).when().post("/").then();
        }
    }
}
