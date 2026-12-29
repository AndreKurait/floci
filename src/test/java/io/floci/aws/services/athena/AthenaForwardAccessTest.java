package io.floci.aws.services.athena;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.EncryptionConfiguration;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultConfiguration;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3Service;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement a query's S3 reads and writes are its caller's, as on AWS, where the caller's "permissions
 * pass through Athena to determine what Athena can access" (Athena user guide, "Control access to Amazon S3 from
 * Athena"): floci-duck signs them with a forward access session of the caller, never with the account's id, which IAM
 * takes for the account's root.
 */
class AthenaForwardAccessTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CALLER = "AKIACALLERKEY0000001";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/7f7d5b2e-0000-4000-8000-000000000001";
    private static final IamService.ForwardAccessCredentials SESSION =
            new IamService.ForwardAccessCredentials("ASIAFORWARDSESSION01", "forward-secret", "forward-token");

    private Vertx vertx;
    private FlociDuckClient duck;
    private S3Service s3;
    private GlueViewDdlBuilder ddlBuilder;
    private IamEnforcementFilter enforcement;
    private AthenaIcebergStatements icebergStatements;
    private GlueService glue;
    private IamConditionContextResolver conditions;
    private AthenaService service;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        duck = mock(FlociDuckClient.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        glue = mock(GlueService.class);
        when(glue.getTables(anyString())).thenReturn(List.of());
        s3 = mock(S3Service.class);
        ddlBuilder = mock(GlueViewDdlBuilder.class);
        when(ddlBuilder.build(anyString(), anyString(), anyBoolean()))
                .thenReturn("CREATE VIEW events AS SELECT * FROM read_csv_auto('s3://data/events/*.csv');\n");
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.AthenaServiceConfig athena = mock(EmulatorConfig.AthenaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.athena()).thenReturn(athena);
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.forwardableCaller()).thenReturn(Optional.of(CALLER));
        when(enforcement.forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any(),
                any()))
                .thenReturn(SESSION);
        icebergStatements = mock(AthenaIcebergStatements.class);
        conditions = mock(IamConditionContextResolver.class);
        service = new AthenaService(storageFactory, duck, glue, s3, config, vertx, ddlBuilder,
                new RegionResolver(REGION, ACCOUNT), icebergStatements, enforcement,
                mock(AthenaPreparedStatements.class), conditions);
    }

    @AfterEach
    void tearDown() {
        vertx.close();
    }

    @Test
    void theEngineReadsAndWritesAsTheCallersForwardAccessSessionAndNeverAsTheAccount() {
        String id = service.startQueryExecution("SELECT * FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        String output = "s3://athena-results/" + id + ".csv";
        verify(duck).execute(eq("SELECT * FROM events\n"), anyString(), eq(output), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()), eq(List.of()));
        verify(duck).query(eq("DESCRIBE SELECT * FROM events"), anyString(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()));
        verify(duck, never()).execute(anyString(), any(), any(), eq(ACCOUNT), any());
        verify(duck, never()).query(anyString(), any(), eq(ACCOUNT));
        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(CALLER), eq("athena.amazonaws.com"),
                eq(List.of("data/events/")), eq(List.of("athena-results/" + id + ".csv")),
                eq(Map.of()), any());
        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
        // A bucket the caller names is not created for it as the account.
        verify(s3, never()).createBucket(anyString(), anyString());
    }

    /** Naming the unnamed columns of a query with a {@code *} takes describing it first, which reads its tables too. */
    @Test
    void theColumnsOfAQueryAreNamedAsTheCallersForwardAccessSessionAndNeverAsTheAccount() {
        String described = "SELECT *, upper(name) AS \"floci_unnamed_0\" FROM events";
        when(duck.query(eq("DESCRIBE " + described), anyString(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()))).thenReturn(List.of(
                        Map.of("column_name", "name", "column_type", "VARCHAR"),
                        Map.of("column_name", "floci_unnamed_0", "column_type", "VARCHAR")));

        String id = service.startQueryExecution("SELECT *, upper(name) FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(duck).execute(eq("SELECT #1 AS \"name\", #2 AS \"_col1\" FROM (" + described + "\n)\n"), anyString(),
                eq("s3://athena-results/" + id + ".csv"), eq(SESSION.accessKeyId()), eq(SESSION.secretAccessKey()),
                eq(SESSION.sessionToken()), eq(List.of()));
        verify(duck, never()).query(anyString(), any(), eq(ACCOUNT));
        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(CALLER), eq("athena.amazonaws.com"),
                eq(List.of("data/events/")), eq(List.of("athena-results/" + id + ".csv")),
                eq(Map.of()), any());
        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    /** The SQL of a DuckDB work group goes to the engine as written, with the same credentials as Trino SQL. */
    @Test
    void aDuckDbWorkGroupsQueryRunsAsTheCallersForwardAccessSessionAndNeverAsTheAccount() {
        service.createWorkGroup(AthenaSidecarQueryRunner.workGroupRequest("duck", "DuckDB"), REGION);

        String id = service.startQueryExecution("SUMMARIZE events", "duck", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        String summary = "SELECT * FROM (SUMMARIZE events\n)";
        verify(duck).execute(eq(summary + "\n"), anyString(), eq("s3://athena-results/" + id + ".csv"),
                eq(SESSION.accessKeyId()), eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()), eq(List.of()));
        verify(duck).query(eq("DESCRIBE " + summary), anyString(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()));
        verify(duck, never()).execute(anyString(), any(), any(), eq(ACCOUNT), any());
        verify(duck, never()).query(anyString(), any(), eq(ACCOUNT));
        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(CALLER), eq("athena.amazonaws.com"),
                eq(List.of("data/events/")), eq(List.of("athena-results/" + id + ".csv")),
                eq(Map.of()), any());
        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    /** The write of the table and the DESCRIBE before it are the caller's, whose permission on the file is checked. */
    @Test
    void aDuckDbWorkGroupsTableIsWrittenAsTheCallersForwardAccessSessionAndNeverAsTheAccount() {
        service.createWorkGroup(AthenaSidecarQueryRunner.workGroupRequest("duck", "DuckDB"), REGION);
        when(s3.bucketExists("athena-results")).thenReturn(true);
        when(glue.getTable("default", "copied")).thenThrow(new AwsException("EntityNotFoundException", "none", 400));
        List<String> checked = new CopyOnWriteArrayList<>();
        when(enforcement.serviceRequestCheck(eq("athena.amazonaws.com"), any())).thenReturn((action, resource) -> {
            checked.add(action + " " + resource);
            return Optional.empty();
        });
        when(duck.query(eq("DESCRIBE FROM events"), anyString(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()))).thenReturn(
                        List.of(Map.of("column_name", "id", "column_type", "INTEGER")));
        when(duck.query(startsWith("COPY"), anyString(), eq(SESSION.accessKeyId()), eq(SESSION.secretAccessKey()),
                eq(SESSION.sessionToken()), eq(List.of("COPY")))).thenReturn(List.of(Map.of("Count", 1)));

        String id = service.startQueryExecution("CREATE TABLE copied AS FROM events", "duck", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(duck).query(startsWith("COPY"), anyString(), eq(SESSION.accessKeyId()), eq(SESSION.secretAccessKey()),
                eq(SESSION.sessionToken()), eq(List.of("COPY")));
        verify(duck, never()).query(anyString(), any(), eq(ACCOUNT));
        verify(duck, never()).query(anyString(), any(), eq(ACCOUNT), any());
        assertEquals(List.of("s3:PutObject arn:aws:s3:::athena-results/tables/" + id + "/" + id + ".parquet"), checked);
        verify(enforcement).forwardAccessSession(eq(ACCOUNT), eq(CALLER), eq("athena.amazonaws.com"),
                eq(List.of("data/events/")), eq(List.of("athena-results/tables/" + id + "/")),
                eq(Map.of()), any());
        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    @Test
    void theSessionEndsWhenTheQueryFailsPartway() {
        doThrow(new IllegalStateException("HTTP 403 (Forbidden)")).when(duck).execute(anyString(), any(), any(),
                eq(SESSION.accessKeyId()), any(), any(), any());

        String id = service.startQueryExecution("SELECT * FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.FAILED);

        verify(enforcement, times(1)).endForwardAccessSession(ACCOUNT, SESSION.accessKeyId());
    }

    @Test
    void aQueryWithNoCallerToActForFailsRatherThanRunningAsTheAccount() {
        when(enforcement.forwardableCaller()).thenReturn(Optional.empty());

        String id = service.startQueryExecution("SELECT * FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.FAILED);

        assertTrue(reason(id).contains("no caller"), reason(id));
        verify(duck, never()).execute(anyString(), any(), any(), any(), any());
        verify(duck, never()).execute(anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aCallerNoSessionCanBeMintedForFailsTheQueryWithTheReason() {
        when(enforcement.forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any(),
                any()))
                .thenThrow(new AwsException("ExpiredTokenException",
                        "The security token included in the request is expired", 403));

        String id = service.startQueryExecution("SELECT * FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.FAILED);

        assertTrue(reason(id).contains("expired"), reason(id));
        verify(duck, never()).execute(anyString(), any(), any(), any(), any());
        verify(duck, never()).execute(anyString(), any(), any(), any(), any(), any(), any());
        verify(enforcement, never()).endForwardAccessSession(anyString(), anyString());
    }

    @Test
    void withEnforcementOffTheEngineGoesOnSigningAsTheAccount() {
        when(enforcement.enforces()).thenReturn(false);
        when(enforcement.forwardableCaller()).thenReturn(Optional.empty());

        String id = service.startQueryExecution("SELECT * FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(duck).execute(eq("SELECT * FROM events\n"), anyString(), anyString(), eq(ACCOUNT), eq(List.of()));
        verify(duck).query(eq("DESCRIBE SELECT * FROM events"), anyString(), eq(ACCOUNT));
        verify(enforcement, never()).forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any(),
                any());
        verify(s3).createBucket(eq("athena-results"), any());
    }

    /**
     * "When you encrypt query results, Athena encrypts all objects written by the query. This includes the results of
     * statements like INSERT INTO" (Athena user guide, "Encrypt Athena query results stored in Amazon S3").
     */
    @Test
    void theEngineIsGivenTheKeyOfTheQuerysResultsForAllItWrites() {
        for (String statement : List.of("SELECT * FROM events", "INSERT INTO events VALUES (1)")) {
            assertTrue(setupOf(statement, new EncryptionConfiguration("SSE_KMS", KEY))
                    .startsWith("SET s3_kms_key_id = '" + KEY + "';\n"), statement);
        }
        assertTrue(setupOf("SELECT * FROM events", new EncryptionConfiguration("SSE_KMS", null))
                .startsWith("SET s3_kms_key_id = 'alias/aws/s3';\n"));
        for (EncryptionConfiguration other : new EncryptionConfiguration[] {null,
                new EncryptionConfiguration("SSE_S3", KEY), new EncryptionConfiguration("CSE_KMS", KEY)}) {
            assertFalse(setupOf("SELECT * FROM events", other).contains("s3_kms_key_id"));
        }
    }

    /** What is written to a table bucket has the encryption of its table. */
    @Test
    void aWriteToATableBucketAloneNamesNoKey() {
        when(icebergStatements.s3TablesAttachment(anyString(), any(), anyString(), any()))
                .thenReturn(new AthenaIcebergStatements.S3TablesAttachment("ATTACH 'arn';\n", "", "token", List.of(),
                        Map.of(), null));

        EncryptionConfiguration key = new EncryptionConfiguration("SSE_KMS", KEY);
        assertFalse(setupOf("INSERT INTO events VALUES (1)", key).contains("s3_kms_key_id"));
        assertTrue(setupOf("SELECT * FROM events", key).contains("s3_kms_key_id"));
    }

    /**
     * The session reaches the files of the S3 Tables a query names, reads those Lake Formation vends credentials for as
     * the role registered with it, and writes those of the one it changes alone.
     */
    @Test
    void theSessionReachesTheS3TablesAQueryNamesAndWritesTheOneItChanges() {
        String role = "arn:aws:iam::000000000000:role/vends";
        when(icebergStatements.s3TablesAttachment(anyString(), any(), anyString(), any()))
                .thenReturn(new AthenaIcebergStatements.S3TablesAttachment("ATTACH 'arn';\n", "", "token",
                        List.of("s3://orders--table-s3", "s3://returns--table-s3"),
                        Map.of("s3://returns--table-s3", role), "s3://orders--table-s3"),
                        new AthenaIcebergStatements.S3TablesAttachment("ATTACH 'arn';\n", "", "token",
                                List.of("s3://returns--table-s3"), Map.of(), null));

        String insert = service.startQueryExecution("INSERT INTO orders SELECT * FROM returns", "primary", null, null);
        awaitState(insert, QueryExecutionState.SUCCEEDED);
        String select = service.startQueryExecution("SELECT * FROM returns", "primary", null,
                new ResultConfiguration("s3://athena-results/"));
        awaitState(select, QueryExecutionState.SUCCEEDED);

        ArgumentCaptor<List<String>> read = ArgumentCaptor.captor();
        ArgumentCaptor<List<String>> written = ArgumentCaptor.captor();
        ArgumentCaptor<Map<String, String>> asRole = ArgumentCaptor.captor();
        verify(enforcement, times(2)).forwardAccessSession(eq(ACCOUNT), eq(CALLER), eq("athena.amazonaws.com"),
                read.capture(), written.capture(), asRole.capture(), any());
        assertEquals(List.of(Map.of("returns--table-s3/", role), Map.of()), asRole.getAllValues());
        assertTrue(read.getAllValues().getFirst().containsAll(List.of("orders--table-s3/", "returns--table-s3/")),
                read.getAllValues().toString());
        assertTrue(read.getAllValues().getLast().contains("returns--table-s3/"), read.getAllValues().toString());
        assertFalse(read.getAllValues().getLast().contains("orders--table-s3/"), read.getAllValues().toString());
        assertTrue(written.getAllValues().getFirst().contains("orders--table-s3/"), written.getAllValues().toString());
        assertFalse(written.getAllValues().getFirst().contains("returns--table-s3/"),
                written.getAllValues().toString());
        assertEquals(List.of("athena-results/" + select + ".csv"), written.getAllValues().getLast());
    }

    /** The check of a table's files is of the write the engine sends, its key as the ARN S3 finds for it. */
    @Test
    void aTablesFilesAreCheckedWithTheEncryptionTheEngineSends() {
        Map<String, List<String>> asked = Map.of("s3:x-amz-server-side-encryption", List.of("aws:kms"),
                "s3:x-amz-server-side-encryption-aws-kms-key-id", List.of("key-id"));
        Map<String, List<String>> found = Map.of("s3:x-amz-server-side-encryption", List.of("aws:kms"),
                "s3:x-amz-server-side-encryption-aws-kms-key-id", List.of(KEY));
        when(s3.findBucketRegion("data")).thenReturn(Optional.of("eu-west-1"));
        when(s3.bucketExists("athena-results")).thenReturn(true);
        when(conditions.withFoundResourceArns("s3:PutObject", asked, ACCOUNT, REGION)).thenReturn(Map.of());
        when(conditions.withFoundResourceArns("s3:PutObject", asked, ACCOUNT, "eu-west-1")).thenReturn(found);

        String create = "CREATE TABLE t WITH (external_location = 's3://data/t') AS SELECT 1 AS a";
        service.startQueryExecution(create, "primary", null, new ResultConfiguration("s3://athena-results/",
                new EncryptionConfiguration("SSE_KMS", "key-id")));
        verify(enforcement).serviceRequestCheck("athena.amazonaws.com", found);

        // The engine cannot ask for SSE-S3, so a policy that needs it is not taken to be met.
        service.startQueryExecution(create, "primary", null, new ResultConfiguration("s3://athena-results/",
                new EncryptionConfiguration("SSE_S3", null)));
        verify(enforcement).serviceRequestCheck("athena.amazonaws.com", Map.of());
    }

    /** The setup SQL {@code statement} runs with when its results are to be encrypted so. */
    private String setupOf(String statement, EncryptionConfiguration encryption) {
        clearInvocations(duck);
        String id = service.startQueryExecution(statement, "primary", null,
                new ResultConfiguration("s3://athena-results/", encryption));
        awaitState(id, QueryExecutionState.SUCCEEDED);
        ArgumentCaptor<String> setup = ArgumentCaptor.forClass(String.class);
        verify(duck).execute(anyString(), setup.capture(), any(), eq(SESSION.accessKeyId()),
                eq(SESSION.secretAccessKey()), eq(SESSION.sessionToken()), any());
        return setup.getValue();
    }

    /** A location that names no S3 bucket leaves the caller's permission nothing to decide on: Athena refuses it. */
    @Test
    void underEnforcementAResultLocationThatIsNotAnS3PathFailsTheStatementBeforeAnythingIsDone() {
        String refusal = "The query results location must be an S3 path such as s3://path/to/query/bucket/";
        for (String location : List.of("s3a://athena-results/", "athena-results/", "s3:///results/", "s3://")) {
            for (String statement : List.of("SELECT * FROM events", "CREATE DATABASE sales")) {
                String id = service.startQueryExecution(statement, "primary", null, new ResultConfiguration(location));
                awaitState(id, QueryExecutionState.FAILED);

                assertEquals(refusal, reason(id), location + " " + statement);
            }
        }

        verify(enforcement, never()).forwardAccessSession(anyString(), anyString(), anyString(), any(), any(), any(),
                any());
        verify(enforcement, never()).serviceRequestRefusal(anyString(), anyString(), anyString(), any());
        verify(duck, never()).execute(anyString(), any(), any(), any(), any());
        verify(duck, never()).execute(anyString(), any(), any(), any(), any(), any(), any());
        verify(glue, never()).createDatabase(any());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putObject(anyString(), anyString(), any(), any(), any(), any());
    }

    /**
     * "If the ExpectedBucketOwner AWS account ID does not match the actual owner of the Amazon S3 bucket, the call
     * fails with a permissions error" (API reference, ResultConfiguration). The engine cannot send it.
     */
    @Test
    void aResultBucketOfAnotherAccountThanTheExpectedOneFailsTheStatementBeforeAnythingIsDone() {
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .requireExpectedBucketOwner(eq("athena-results"), anyString(), eq("111122223333"));
        when(s3.bucketExists("athena-results")).thenReturn(true);

        for (boolean enforced : new boolean[] {true, false}) {
            when(enforcement.enforces()).thenReturn(enforced);
            for (String statement : List.of("SELECT * FROM events", "INSERT INTO events VALUES (1)",
                    "CREATE TABLE t AS SELECT 1 AS a", "CREATE DATABASE sales")) {
                String id = service.startQueryExecution(statement, "primary", null,
                        new ResultConfiguration("s3://athena-results/", null, "111122223333", null));
                awaitState(id, QueryExecutionState.FAILED);

                assertEquals("Access Denied", reason(id), enforced + " " + statement);
            }
        }

        verify(duck, never()).execute(anyString(), any(), any(), any(), any());
        verify(duck, never()).execute(anyString(), any(), any(), any(), any(), any(), any());
        verify(glue, never()).createDatabase(any());
        verify(s3, never()).putObject(anyString(), anyString(), any(), any(), any(), any());
    }

    /** The owner is expected of the bucket when a result is read back too: its name may be another account's then. */
    @Test
    void aResultIsReadOnlyFromTheExpectedOwnersBucket() {
        String id = service.startQueryExecution("SELECT * FROM events", "primary", null,
                new ResultConfiguration("s3://athena-results/", null, "111122223333", null));
        awaitState(id, QueryExecutionState.SUCCEEDED);
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .requireExpectedBucketOwner(eq("athena-results"), anyString(), eq("111122223333"));

        AwsException refused = assertThrows(AwsException.class, () -> service.getQueryResults(REGION, id));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        verify(s3, never()).getObject(anyString(), anyString());
    }

    /** Glue's Iceberg catalog reads and writes the table's metadata files as the caller, whom the token names. */
    @Test
    void aWritesCatalogTokenIsForTheCallerAndForNobodyWithoutEnforcement() {
        String insert = "INSERT INTO events VALUES (1)";
        String id = service.startQueryExecution(insert, "primary", null, null);
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(icebergStatements).write(eq(insert), any(), eq("default"), eq(CALLER));
        verify(icebergStatements).s3TablesAttachment(eq(insert), any(), eq("default"), eq(CALLER));

        when(enforcement.enforces()).thenReturn(false);
        when(enforcement.forwardableCaller()).thenReturn(Optional.empty());
        String unchecked = service.startQueryExecution(insert, "primary", null, null);
        awaitState(unchecked, QueryExecutionState.SUCCEEDED);

        verify(icebergStatements).write(eq(insert), any(), eq("default"), isNull());
    }

    @Test
    void aVacuumReadsAndDeletesAsItsCallerUnderEnforcementAndAsTheAccountWithout() {
        String id = service.startQueryExecution("VACUUM events", "primary", null, null);
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(icebergStatements).vacuum(any(AthenaHiveDdl.TableRef.class), eq("default"),
                any(AthenaIcebergStatements.CallerAccess.class));
        verify(icebergStatements, never()).vacuum(any(AthenaHiveDdl.TableRef.class), anyString());

        when(enforcement.enforces()).thenReturn(false);
        String unchecked = service.startQueryExecution("VACUUM events", "primary", null, null);
        awaitState(unchecked, QueryExecutionState.SUCCEEDED);

        verify(icebergStatements).vacuum(any(AthenaHiveDdl.TableRef.class), eq("default"));
    }

    /**
     * MSCK REPAIR TABLE lists the table's location to find its partitions. Under IAM enforcement it never does so as
     * the account: unless the caller may list the location there, the repair fails and nothing is listed.
     */
    @Test
    void underEnforcementARepairListsTheLocationOnlyAsTheCaller() {
        when(glue.getTable("default", "events")).thenReturn(partitionedEvents());
        when(glue.getPartitions("default", "events")).thenReturn(List.of());

        String id = service.startQueryExecution("MSCK REPAIR TABLE events", "primary", null, null);
        awaitState(id, QueryExecutionState.FAILED);

        verify(s3, never()).listObjectsWithPrefixes(anyString(), anyString(), any(), anyInt(), any(), any());
    }

    @Test
    void aRepairTheCallerMayListListsTheLocationWithTheCallersPrefixCondition() {
        when(glue.getTable("default", "events")).thenReturn(partitionedEvents());
        when(glue.getPartitions("default", "events")).thenReturn(List.of());
        when(s3.listObjectsWithPrefixes(anyString(), anyString(), any(), anyInt(), any(), any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        when(enforcement.allowsForwarded(eq(CALLER), eq("athena.amazonaws.com"), eq("s3:ListBucket"),
                eq("arn:aws:s3:::data"), eq(S3ConditionKeys.listing("events/")))).thenReturn(true);

        String id = service.startQueryExecution("MSCK REPAIR TABLE events", "primary", null, null);
        awaitState(id, QueryExecutionState.SUCCEEDED);

        verify(s3).listObjectsWithPrefixes(eq("data"), eq("events/"), any(), anyInt(), any(), any());
    }

    private static Table partitionedEvents() {
        Table table = new Table();
        table.setName("events");
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation("s3://data/events/");
        table.setStorageDescriptor(descriptor);
        table.setPartitionKeys(List.of(new Column("dt", "string")));
        return table;
    }

    private String reason(String id) {
        String reason = service.getQueryExecution(REGION, id).getStatus().getStateChangeReason();
        return reason == null ? "" : reason;
    }

    private void awaitState(String id, QueryExecutionState expected) {
        QueryExecutionState actual = await("Athena query " + id + " to finish")
                .pollInSameThread()
                .pollInterval(10, TimeUnit.MILLISECONDS)
                .atMost(10, TimeUnit.SECONDS)
                .until(() -> {
                    QueryExecution execution = service.getQueryExecution(REGION, id);
                    synchronized (execution) {
                        return execution.getStatus().getState();
                    }
                }, state -> state != QueryExecutionState.QUEUED && state != QueryExecutionState.RUNNING);
        assertEquals(expected, actual, "final state of query " + id);
    }
}
