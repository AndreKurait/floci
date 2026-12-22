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
    private static final Caller CALLER = Caller.role("arn:aws:iam::111122223333:role/reader");

    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final KmsService kms = mock(KmsService.class);
    private final DynamoDbTableAccess tables = mock(DynamoDbTableAccess.class);
    private final DynamoDbTableKeyAuthorizer authorizer = new DynamoDbTableKeyAuthorizer(forwarded, kms, tables,
            new RegionResolver("us-west-2", "111122223333"));
    private final List<Call> served = new ArrayList<>();

    @BeforeEach
    void holdAnEncryptedTable() {
        TableDefinition books = new TableDefinition();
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
