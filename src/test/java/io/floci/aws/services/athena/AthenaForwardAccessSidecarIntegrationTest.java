package io.floci.aws.services.athena;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.glue.GlueCatalogService;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.TableBucket;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.EncryptionConfiguration;
import software.amazon.awssdk.services.athena.model.EncryptionOption;
import software.amazon.awssdk.services.athena.model.QueryExecutionContext;
import software.amazon.awssdk.services.athena.model.QueryExecutionState;
import software.amazon.awssdk.services.athena.model.QueryExecutionStatus;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a query reads its table and writes its results with its caller's S3 permissions, as on AWS:
 * "When actors interact with Athena, their permissions pass through Athena to determine what Athena can access. This
 * means that users must have permission to access Amazon S3 buckets in order to query them with Athena." (Athena user
 * guide, "Control access to Amazon S3 from Athena"). floci-duck signs those requests with a forward access session
 * of the caller, which carries {@code aws:CalledVia} naming Athena.
 */
@QuarkusTest
@TestProfile(SidecarIamEnforcementProfile.class)
class AthenaForwardAccessSidecarIntegrationTest {

    private static final String ATHENA_AND_GLUE = """
            {"Effect":"Allow","Action":["athena:*","glue:*"],"Resource":"*"}""";

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    IamService iamService;

    @Inject
    S3TablesService s3Tables;

    @Inject
    GlueCatalogService catalogs;

    @Inject
    GlueService glueService;

    @Inject
    S3Service s3Service;

    @Inject
    KmsService kmsService;

    private final List<String[]> objects = new ArrayList<>();
    private String user;
    private String database;
    private String data;
    private String results;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void setUp() {
        long suffix = System.nanoTime();
        data = "athena-fas-data-" + suffix;
        results = "athena-fas-results-" + suffix;
        database = "athena_fas_" + suffix;
        user = "athena-fas-" + suffix;
        s3Service.createBucket(data, "us-east-1");
        s3Service.createBucket(results, "us-east-1");
        s3Service.putObject(data, "events/part-1.csv", "1,Alice\n2,Bob\n".getBytes(StandardCharsets.UTF_8),
                "text/csv", null);
        objects.add(new String[]{data, "events/part-1.csv"});
        glueService.createDatabase(new Database(database));
        glueService.createTable(database, csvTable("events", "s3://" + data + "/events/"));
        iamService.createUser(user, "/");
    }

    @AfterEach
    void cleanUp() {
        for (String key : s3Service.listObjects(results, "", null, 1000).stream()
                .map(object -> object.getKey()).toList()) {
            s3Service.deleteObject(results, key);
        }
        for (String[] object : objects) {
            s3Service.deleteObject(object[0], object[1]);
        }
        s3Service.deleteBucket(data);
        s3Service.deleteBucket(results);
        glueService.deleteTable(database, "events");
        glueService.deleteDatabase(database);
        for (AccessKey key : iamService.listAccessKeys(user)) {
            iamService.deleteAccessKey(user, key.getAccessKeyId());
        }
        iamService.deleteUserPolicy(user, "Access");
        iamService.deleteUser(user);
    }

    @Test
    @Timeout(120)
    void aCallerAllowedAthenaAloneCannotReadTheTableAndOneWithItsS3PermissionsCan() {
        AccessKey key = withPolicy(ATHENA_AND_GLUE);
        try (AthenaClient athena = athena(key)) {
            QueryExecutionStatus refused = run(athena, "SELECT count(*) FROM events");
            assertEquals(QueryExecutionState.FAILED, refused.state());
            assertTrue(refused.stateChangeReason().contains("403"), refused.stateChangeReason());

            withPolicy(ATHENA_AND_GLUE + "," + readsData() + "," + writesResults());
            assertEquals(QueryExecutionState.SUCCEEDED, run(athena, "SELECT count(*) FROM events").state());
        }
    }

    @Test
    @Timeout(120)
    void theResultsWriteNeedsTheCallersPutObjectOnTheOutput() {
        AccessKey key = withPolicy(ATHENA_AND_GLUE + "," + readsData());
        try (AthenaClient athena = athena(key)) {
            assertEquals(QueryExecutionState.FAILED, run(athena, "SELECT count(*) FROM events").state());
        }
    }

    @Test
    @Timeout(120)
    void aDenyOnCalledViaAthenaRefusesTheQueryAndOneOnViaAwsServiceFalseDoesNot() {
        AccessKey key = withPolicy(ATHENA_AND_GLUE + "," + readsData() + "," + writesResults() + """
                ,{"Effect":"Deny","Action":"s3:*","Resource":"*",
                  "Condition":{"Bool":{"aws:ViaAWSService":"false"}}}""");
        try (AthenaClient athena = athena(key)) {
            assertEquals(QueryExecutionState.SUCCEEDED, run(athena, "SELECT count(*) FROM events").state());

            withPolicy(ATHENA_AND_GLUE + "," + readsData() + "," + writesResults() + """
                    ,{"Effect":"Deny","Action":"s3:GetObject","Resource":"*",
                      "Condition":{"ForAnyValue:StringEquals":{"aws:CalledVia":"athena.amazonaws.com"}}}""");
            assertEquals(QueryExecutionState.FAILED, run(athena, "SELECT count(*) FROM events").state());
        }
    }

    @Test
    @Timeout(120)
    void aBucketPolicyDenyWinsOverTheCallersAllow() {
        AccessKey key = withPolicy(ATHENA_AND_GLUE + "," + readsData() + "," + writesResults());
        RequestScopes.runAs("000000000000", () -> s3Service.putBucketPolicy(data, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                "Resource":"arn:aws:s3:::%s/*"}]}""".formatted(data)));
        try (AthenaClient athena = athena(key)) {
            assertEquals(QueryExecutionState.FAILED, run(athena, "SELECT count(*) FROM events").state());
        } finally {
            RequestScopes.runAs("000000000000", () -> s3Service.deleteBucketPolicy(data));
        }
    }

    /** The engine asks S3 for the key of the query's results, and S3 asks AWS KMS for it as the caller. */
    @Test
    @Timeout(120)
    void theResultIsWrittenUnderTheKeyAskedForOnlyWhereTheCallerMayUseIt() {
        String key = kmsService.createKey(results, "us-east-1").getArn();
        String allowed = ATHENA_AND_GLUE + "," + readsData() + "," + writesResults();
        AccessKey caller = withPolicy(allowed);
        try (AthenaClient athena = athena(caller)) {
            assertEquals(QueryExecutionState.FAILED, run(athena, "SELECT count(*) FROM events", key).state());

            withPolicy(allowed + """
                    ,{"Effect":"Allow","Action":["kms:GenerateDataKey","kms:Decrypt"],"Resource":"%s"}"""
                    .formatted(key));
            QueryExecutionStatus written = run(athena, "SELECT count(*) FROM events", key);
            assertEquals(QueryExecutionState.SUCCEEDED, written.state(), written.stateChangeReason());
            assertEquals(List.of(key), s3Service.listObjects(results, "", null, 10).stream()
                    .map(object -> s3Service.headObject(results, object.getKey()).getSseKmsKeyId()).toList());
        }
    }

    /**
     * The files of a table in a table bucket, and the catalog the engine finds them through, need the caller's
     * permissions of S3 Tables and of Glue (Athena user guide, "Register S3 table bucket catalogs and query Tables from
     * Athena"). Glue's to read are those of the Glue Developer Guide's minimum policy ("Prerequisites" of the S3 Tables
     * integration).
     */
    @Test
    @Timeout(180)
    void aTableOfAnS3TablesCatalogIsReadAndWrittenWithTheCallersPermissionsOfS3TablesAndGlue() {
        String queries = """
                {"Effect":"Allow","Action":"athena:*","Resource":"*"},""" + writesResults() + """
                ,{"Effect":"Allow","Action":["s3:*","s3tables:GetTableBucket","s3tables:GetNamespace",
                  "s3tables:GetTable"],"Resource":"*"}""";
        String reads = """
                ,{"Effect":"Allow","Action":"s3tables:GetTableData","Resource":"*"}""";
        String readsGlue = """
                ,{"Effect":"Allow","Action":["glue:GetCatalog","glue:GetDatabase","glue:GetTable"],"Resource":[
                  "arn:aws:glue:us-east-1:000000000000:catalog/s3tablescatalog",
                  "arn:aws:glue:us-east-1:000000000000:database/s3tablescatalog/*/*",
                  "arn:aws:glue:us-east-1:000000000000:table/s3tablescatalog/*/*/*"]}""";
        String writes = """
                ,{"Effect":"Allow","Action":["s3tables:PutTableData","s3tables:UpdateTableMetadataLocation"],
                  "Resource":"*"}""";
        String writesGlue = """
                ,{"Effect":"Allow","Action":"glue:UpdateTable","Resource":"*"}""";
        TableBucket bucket = federatedTableBucket();
        AccessKey key = withPolicy(queries + readsGlue);
        try (AthenaClient athena = athena(key)) {
            assertEquals(QueryExecutionState.FAILED, runIn(bucket, athena, "SELECT count(*) FROM orders").state());
            withPolicy(queries + reads);
            assertEquals(QueryExecutionState.FAILED, runIn(bucket, athena, "SELECT count(*) FROM orders").state());

            withPolicy(queries + reads + readsGlue);
            assertSucceeded(runIn(bucket, athena, "SELECT count(*) FROM orders"));
            assertEquals(QueryExecutionState.FAILED, runIn(bucket, athena, "INSERT INTO orders VALUES (1)").state());
            withPolicy(queries + reads + readsGlue + writes);
            assertEquals(QueryExecutionState.FAILED, runIn(bucket, athena, "INSERT INTO orders VALUES (1)").state());

            withPolicy(queries + reads + readsGlue + writes + writesGlue);
            assertSucceeded(runIn(bucket, athena, "INSERT INTO orders VALUES (1)"));
            assertSucceeded(runIn(bucket, athena, "SELECT count(*) FROM orders"));
        } finally {
            deleteFederatedTableBucket(bucket);
        }
    }

    private static void assertSucceeded(QueryExecutionStatus status) {
        assertEquals(QueryExecutionState.SUCCEEDED, status.state(), status.stateChangeReason());
    }

    /** A table bucket with the table {@code sales.orders}, and the Glue catalog Athena reaches it through. */
    private TableBucket federatedTableBucket() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> {
            TableBucket made = s3Tables.createTableBucket("athena-fas-" + System.nanoTime(), null, null, Map.of(),
                    REGION);
            s3Tables.createNamespace(made.getArn(), List.of("sales"), REGION);
            s3Tables.createTable(made.getArn(), "sales", "orders", "ICEBERG", Map.of("iceberg", Map.of("schema",
                    Map.of("fields", List.of(Map.of("name", "id", "type", "long"))))), null, null, Map.of(), REGION);
            catalogs.createCatalog("s3tablescatalog", JacksonConfig.jsonMapper().readTree(
                    "{\"FederatedCatalog\":{\"Identifier\":\"" + made.getArn()
                            + "\",\"ConnectionName\":\"aws:s3tables\"}}"), Map.of(), REGION);
            return made;
        });
    }

    private void deleteFederatedTableBucket(TableBucket bucket) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            catalogs.deleteCatalog("s3tablescatalog", REGION);
            s3Tables.deleteTable(bucket.getArn(), "sales", "orders", REGION);
            s3Tables.deleteNamespace(bucket.getArn(), "sales", REGION);
            s3Tables.deleteTableBucket(bucket.getArn(), REGION);
        });
    }

    private QueryExecutionStatus runIn(TableBucket bucket, AthenaClient athena, String sql) {
        return run(athena, sql, context -> context.catalog("s3tablescatalog/" + bucket.getName()).database("sales"),
                null);
    }

    private String readsData() {
        return """
                {"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket","s3:GetBucketLocation"],
                 "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"]}""".formatted(data);
    }

    private String writesResults() {
        return """
                {"Effect":"Allow","Action":["s3:PutObject","s3:GetObject","s3:GetBucketLocation",
                 "s3:AbortMultipartUpload","s3:ListMultipartUploadParts"],
                 "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"]}""".formatted(results);
    }

    private AccessKey withPolicy(String statements) {
        iamService.putUserPolicy(user, "Access", "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        List<AccessKey> keys = iamService.listAccessKeys(user);
        return keys.isEmpty() ? iamService.createAccessKey(user) : keys.getFirst();
    }

    private static AthenaClient athena(AccessKey key) {
        return AwsTestClients.create(AthenaClient.builder(), key.getAccessKeyId(), key.getSecretAccessKey(),
                Region.US_EAST_1);
    }

    private QueryExecutionStatus run(AthenaClient athena, String sql) {
        return run(athena, sql, null);
    }

    /** Runs {@code sql}, its results under the KMS key {@code kmsKey} when given. */
    private QueryExecutionStatus run(AthenaClient athena, String sql, String kmsKey) {
        return run(athena, sql, context -> context.database(database), kmsKey);
    }

    private QueryExecutionStatus run(AthenaClient athena, String sql, Consumer<QueryExecutionContext.Builder> context,
                                     String kmsKey) {
        EncryptionConfiguration encryption = kmsKey == null ? null : EncryptionConfiguration.builder()
                .encryptionOption(EncryptionOption.SSE_KMS).kmsKey(kmsKey).build();
        String id = athena.startQueryExecution(request -> request.queryString(sql)
                .queryExecutionContext(context)
                .resultConfiguration(output -> output.outputLocation("s3://" + results + "/")
                        .encryptionConfiguration(encryption))).queryExecutionId();
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            QueryExecutionStatus status = athena.getQueryExecution(request -> request.queryExecutionId(id))
                    .queryExecution().status();
            if (status.state() != QueryExecutionState.QUEUED && status.state() != QueryExecutionState.RUNNING) {
                return status;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("query " + id + " did not finish");
    }

    private static Table csvTable(String name, String location) {
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation(location);
        descriptor.setInputFormat("org.apache.hadoop.mapred.TextInputFormat");
        StorageDescriptor.SerDeInfo serde = new StorageDescriptor.SerDeInfo();
        serde.setSerializationLibrary("org.apache.hadoop.hive.serde2.lazy.LazySimpleSerDe");
        serde.setParameters(Map.of("field.delim", ","));
        descriptor.setSerdeInfo(serde);
        descriptor.setColumns(List.of(new Column("id", "bigint"), new Column("name", "string")));
        Table table = new Table();
        table.setName(name);
        table.setStorageDescriptor(descriptor);
        return table;
    }
}
