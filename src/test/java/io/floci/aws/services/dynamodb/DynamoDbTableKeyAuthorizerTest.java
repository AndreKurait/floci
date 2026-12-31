package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.KmsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which key each DynamoDB request needs, and that the engine serves none its caller may not use the key of: the requests
 * an SDK test of the operations can't make alone, a bulk write, an import and a vector search, beside those it can.
 */
class DynamoDbTableKeyAuthorizerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Scope SCOPE = new Scope("111122223333", "us-west-2");
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-west-2:111122223333:table/Books";
    private static final String KEY = "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String REPLICA_UPDATE = "{\"TableName\":\"Books\",\"ReplicaUpdates\":[{\"Update\":{"
            + "\"RegionName\":\"%s\",\"KMSMasterKeyId\":\"alias/books\"}}]}";
    private static final RegionResolver REGIONS = new RegionResolver("us-west-2", "111122223333");
    private static final Caller CALLER = Caller.role("arn:aws:iam::111122223333:role/reader");

    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final KmsService kms = mock(KmsService.class);
    private final DynamoDbTableAccess tables = mock(DynamoDbTableAccess.class);
    private final DynamoDbTableKeyAuthorizer authorizer = new DynamoDbTableKeyAuthorizer(forwarded, kms, tables,
            REGIONS);
    private final List<Call> served = new ArrayList<>();
    private final TableDefinition books = new TableDefinition();

    @BeforeEach
    void holdAnEncryptedTable() {
        books.setTableName("Books");
        books.setTableArn(TABLE_ARN);
        books.setSseEnabled(true);
        books.setSseType("KMS");
        books.setKmsMasterKeyArn(KEY);
        when(tables.keepsEncryption()).thenReturn(true);
        when(tables.findTable(SCOPE, "Books")).thenReturn(Optional.of(books));
        when(tables.findTable(SCOPE, TABLE_ARN)).thenReturn(Optional.of(books));
        when(kms.findKeyArnOfAccount(anyString(), eq("111122223333"), eq("us-west-2"))).thenReturn(Optional.of(KEY));
        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.Allowed());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "BatchExecuteStatement|{\"Statements\":[{\"Statement\":\"SELECT * FROM \\\"Books\\\"\"}]}",
            "BatchGetItem|{\"RequestItems\":{\"Books\":{\"Keys\":[]}}}",
            "BatchWriteItem|{\"RequestItems\":{\"Books\":[]}}",
            "DeleteItem|{\"TableName\":\"Books\"}",
            "ExecuteStatement|{\"Statement\":\"UPDATE \\\"Books\\\" SET a=1 WHERE pk='1'\"}",
            "ExecuteTransaction|{\"TransactStatements\":[{\"Statement\":\"SELECT * FROM Books.byAuthor\"}]}",
            "ExportTableToPointInTime|{\"TableArn\":\"" + TABLE_ARN + "\",\"S3Bucket\":\"b\"}",
            "GetItem|{\"TableName\":\"" + TABLE_ARN + "\"}",
            "PutItem|{\"TableName\":\"Books\"}",
            "Query|{\"TableName\":\"Books\"}",
            "Scan|{\"TableName\":\"Books\"}",
            "SearchVectors|{\"TableName\":\"Books\",\"IndexName\":\"v\"}",
            "StartBulkPutItems|{\"TableName\":\"Books\"}",
            "TransactGetItems|{\"TransactItems\":[{\"Get\":{\"TableName\":\"Books\"}}]}",
            "TransactWriteItems|{\"TransactItems\":[{\"ConditionCheck\":{\"TableName\":\"Books\"}}]}",
            "UpdateItem|{\"TableName\":\"Books\"}"
    })
    void anOperationOnATablesDataNeedsDecryptOnItsKey(String action, String body) throws Exception {
        assertEquals(List.of("kms:Decrypt"), actions(action));
        execute(action, body);
        assertEquals(1, served.size());
        verify(forwarded).decide(eq(CALLER), eq(IamAuthorizedActions.forwarded("dynamodb:" + action)), eq(KEY),
                eq(TABLE_ARN));

        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.Refused("no"));
        AwsException refused = assertThrows(AwsException.class, () -> execute(action, body));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(1, served.size());

        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.NoSuchKey(KEY));
        assertEquals("AccessDeniedException",
                assertThrows(AwsException.class, () -> execute(action, body)).getErrorCode());
        assertEquals(1, served.size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateTable|{\"TableName\":\"Books\",\"SSESpecification\":%s}|/SSESpecification",
            "UpdateTable|{\"TableName\":\"Books\",\"SSESpecification\":%s}|/SSESpecification",
            "ImportTable|{\"TableCreationParameters\":{\"TableName\":\"Books\",\"SSESpecification\":%s}}"
                    + "|/TableCreationParameters/SSESpecification",
            "RestoreTableToPointInTime|{\"SourceTableName\":\"Books\",\"TargetTableName\":\"Books\","
                    + "\"SSESpecificationOverride\":%s}|/SSESpecificationOverride",
            "RestoreTableFromBackup|{\"BackupArn\":\"b\",\"TargetTableName\":\"Books\",\"SSESpecificationOverride\":%s}"
                    + "|/SSESpecificationOverride"
    })
    void anOperationChoosingAKeyNeedsEachPermissionAndStoresTheKeysArn(String action, String body, String at)
            throws Exception {
        assertEquals(8, actions(action).size());
        String chosen = body.formatted("{\"Enabled\":true,\"KMSMasterKeyId\":\"alias/books\"}");
        execute(action, chosen);
        assertEquals(KEY, served.getFirst().body().at(at + "/KMSMasterKeyId").asString());
        verify(forwarded).decide(eq(CALLER), eq(IamAuthorizedActions.forwarded("dynamodb:" + action)),
                eq("alias/books"), eq(TABLE_ARN));

        when(forwarded.decide(any(), any(), eq("alias/books"), anyString())).thenReturn(new Decision.Refused("no"));
        assertEquals("AccessDeniedException",
                assertThrows(AwsException.class, () -> execute(action, chosen)).getErrorCode());
        when(forwarded.decide(any(), any(), eq("alias/books"), anyString()))
                .thenReturn(new Decision.NoSuchKey("alias/books"));
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> execute(action, chosen)).getErrorCode());
        assertEquals(1, served.size());

        // A key DynamoDB owns needs nothing.
        execute(action, body.formatted("{\"Enabled\":false}"));
        assertEquals(2, served.size());
    }

    @Test
    void aReplicaUpdateOfTheHomeRegionChoosesTheTablesKey() throws Exception {
        books.setGlobalTableHomeRegion("us-west-2");
        execute("UpdateTable", REPLICA_UPDATE.formatted("us-west-2"));
        assertEquals(KEY, served.getFirst().body().at("/ReplicaUpdates/0/Update/KMSMasterKeyId").asString());
        verify(forwarded).decide(eq(CALLER), eq(IamAuthorizedActions.forwarded("dynamodb:UpdateTable")),
                eq("alias/books"), eq(TABLE_ARN));

        when(forwarded.decide(any(), any(), eq("alias/books"), anyString())).thenReturn(new Decision.Refused("no"));
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> execute("UpdateTable", REPLICA_UPDATE.formatted("us-west-2"))).getErrorCode());
        assertEquals(1, served.size());
    }

    @Test
    void aReplicaUpdateThatLeavesTheTablesKeyNeedsNone() throws Exception {
        books.setGlobalTableHomeRegion("us-west-2");
        execute("UpdateTable", REPLICA_UPDATE.formatted("eu-west-1"));
        execute("UpdateTable", "{\"TableName\":\"Books\",\"ReplicaUpdates\":[{\"Update\":{"
                + "\"RegionName\":\"us-west-2\",\"TableClassOverride\":\"STANDARD\"}}]}");
        // The engine refuses a key for a table without KMS encryption.
        books.setSseEnabled(false);
        execute("UpdateTable", REPLICA_UPDATE.formatted("us-west-2"));

        assertEquals(3, served.size());
        verify(forwarded, never()).decide(any(), any(), anyString(), anyString());
    }

    @Test
    void aRestoreGivenNoKeyKeepsItsSourcesAndNeedsThat() throws Exception {
        execute("RestoreTableToPointInTime", "{\"SourceTableArn\":\"" + TABLE_ARN + "\",\"TargetTableName\":\"Copy\"}");

        assertEquals(MAPPER.readTree("{\"Enabled\":true,\"SSEType\":\"KMS\",\"KMSMasterKeyId\":\"" + KEY + "\"}"),
                served.getFirst().body().path("SSESpecificationOverride"));
        verify(forwarded).decide(eq(CALLER), any(), eq(KEY), eq("arn:aws:dynamodb:us-west-2:111122223333:table/Copy"));
    }

    @Test
    void aRequestUsingNoKeyReachesTheEngineAsItCame() throws Exception {
        JsonNode body = MAPPER.readTree("{\"TableName\":\"Other\"}");
        for (String action : List.of("DescribeTable", "DeleteTable", "GetItem", "CreateTable", "UpdateTable")) {
            authorizer.checking(this::serve, CALLER).execute(new Call(SCOPE, Api.DYNAMODB, action, body));
            assertSame(body, served.getLast().body(), action);
        }
        verify(forwarded, never()).decide(any(), any(), anyString(), anyString());
    }

    /** "The key is refreshed once every 5 minutes per caller with active traffic"; until then no policy is asked. */
    @Test
    void anAllowedCallerIsCheckedAgainOnlyAfterTheRefreshTime() throws Exception {
        AtomicLong now = new AtomicLong(-1);
        DynamoDbTableKeyAuthorizer refreshing = refreshing(now);
        Caller session = signer("ASIAIOSFODNN7EXAMPLE", "1");
        for (Caller caller : List.of(session, session, signer("ASIAIOSFODNN7EXAMPLE", "2"))) {
            get(refreshing, caller);
        }
        verify(forwarded).decide(any(), any(), anyString(), anyString());

        // Another session of the same role is a caller of its own.
        get(refreshing, signer("ASIAI44QH8DHBEXAMPLE", "3"));
        verify(forwarded, times(2)).decide(any(), any(), anyString(), anyString());

        now.addAndGet(TimeUnit.SECONDS.toNanos(299));
        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.Refused("no"));
        get(refreshing, session);
        now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        for (int i = 0; i < 2; i++) { // a refusal is not kept
            assertEquals("AccessDeniedException",
                    assertThrows(AwsException.class, () -> get(refreshing, session)).getErrorCode());
        }
        verify(forwarded, times(4)).decide(any(), any(), anyString(), anyString());
    }

    /** The table key is one table's, encrypted under one KMS key; a table made anew under the same name has another. */
    @Test
    void whatIsKeptForATableAndItsKeyIsForNoOther() throws Exception {
        DynamoDbTableKeyAuthorizer refreshing = refreshing(new AtomicLong());
        Caller session = signer("ASIAIOSFODNN7EXAMPLE", "1");
        get(refreshing, session);
        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.Refused("no"));

        books.setKmsMasterKeyArn(KEY.replace("1234abcd", "0987dcba"));
        assertThrows(AwsException.class, () -> get(refreshing, session));
        books.setKmsMasterKeyArn(KEY);
        get(refreshing, session);
        books.setTableId("made-anew-under-the-same-name");
        assertThrows(AwsException.class, () -> get(refreshing, session));
    }

    /** A role's ARN can name another role later, so a service that calls as one is checked each time. */
    @Test
    void aServiceThatCallsAsARoleIsCheckedEachTime() throws Exception {
        DynamoDbTableKeyAuthorizer refreshing = refreshing(new AtomicLong());
        get(refreshing, CALLER);
        get(refreshing, CALLER);
        verify(forwarded, times(2)).decide(any(), any(), anyString(), anyString());
    }

    @Test
    void aKeyThatCanNoLongerBeUsedStopsAnAllowedCallerAtOnce() throws Exception {
        DynamoDbTableKeyAuthorizer refreshing = refreshing(new AtomicLong());
        Caller session = signer("ASIAIOSFODNN7EXAMPLE", "1");
        get(refreshing, session);
        when(kms.dataKeyRefusal(KEY, "111122223333", "us-west-2")).thenReturn(Optional.of(
                new KmsService.KeyRefusal("Disabled", new AwsException("DisabledException", "disabled", 400))));

        assertEquals("disabled", assertThrows(AwsException.class, () -> get(refreshing, session)).getMessage());
        verify(forwarded).decide(any(), any(), anyString(), anyString());
    }

    /** A caller chooses its access key, so what is kept must not grow with them. */
    @Test
    void aCallerBeyondTheMostKeptIsServedAndCheckedEachTime() throws Exception {
        DynamoDbTableKeyAuthorizer refreshing = refreshing(new AtomicLong());
        int callers = DynamoDbTableKeyAuthorizer.MOST_KEPT + 1;
        for (int i = 0; i < callers; i++) {
            get(refreshing, signer("ASIA" + i, "1"));
        }
        get(refreshing, signer("ASIA0", "2"));
        verify(forwarded, times(callers)).decide(any(), any(), anyString(), anyString());
        get(refreshing, signer("ASIA" + (callers - 1), "2"));
        verify(forwarded, times(callers + 1)).decide(any(), any(), anyString(), anyString());
    }

    private DynamoDbTableKeyAuthorizer refreshing(AtomicLong now) {
        return new DynamoDbTableKeyAuthorizer(forwarded, kms, tables, REGIONS, 300, now::get);
    }

    private void get(DynamoDbTableKeyAuthorizer keys, Caller caller) throws Exception {
        keys.checking(this::serve, caller).execute(new Call(SCOPE, Api.DYNAMODB, "GetItem",
                MAPPER.readTree("{\"TableName\":\"Books\"}")));
    }

    private static Caller signer(String accessKeyId, String signature) {
        return Caller.signer("AWS4-HMAC-SHA256 Credential=" + accessKeyId
                + "/20261225/us-west-2/dynamodb/aws4_request, SignedHeaders=host, Signature=" + signature);
    }

    /** DynamoDB Local says nothing of a table's encryption, so an item call is not made to ask it. */
    @Test
    void anEngineThatKeepsNoEncryptionIsNotAskedForATablesKey() throws Exception {
        when(tables.keepsEncryption()).thenReturn(false);
        execute("GetItem", "{\"TableName\":\"Books\"}");

        assertFalse(served.isEmpty());
        verify(tables, never()).findTable(any(), anyString());
        when(forwarded.decide(any(), any(), anyString(), anyString())).thenReturn(new Decision.Refused("no"));
        assertThrows(AwsException.class, () -> execute("CreateTable",
                "{\"TableName\":\"Books\",\"SSESpecification\":{\"Enabled\":true,\"KMSMasterKeyId\":\"" + KEY + "\"}}"));
    }

    private static List<String> actions(String operation) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded("dynamodb:" + operation);
        assertTrue(uses.stream().allMatch(use -> "kms:ViaService".equals(use.viaService())), uses.toString());
        return uses.stream().map(Forwarded::action).toList();
    }

    private void execute(String action, String body) throws Exception {
        authorizer.checking(this::serve, CALLER).execute(new Call(SCOPE, Api.DYNAMODB, action, MAPPER.readTree(body)));
    }

    private Reply serve(Call call) {
        if (!"DescribeBackup".equals(call.action())) {
            served.add(call);
        }
        return new Reply(200, MAPPER.createObjectNode(), Map.of());
    }
}
