package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.BulkOperation;
import io.floci.aws.services.dynamodb.model.BulkOperationDescription;
import io.floci.aws.services.dynamodb.model.ExportDescription;
import io.floci.aws.services.dynamodb.model.ImportTableDescription;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableBackup;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A table, export, import, backup or bulk operation saved before stores kept accounts apart sits under a bare key. The
 * service gives it to the account its ARN names and to no other, and to the default account when the ARN names no
 * usable account. A table's items carry no ARN and follow their table.
 */
class DynamoDbLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);
    private static final String TABLE = "Orders";
    private static final String KEY = REGION + "::" + TABLE;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, TableDefinition> rawTables = new InMemoryStorage<>();
    private final InMemoryStorage<String, Map<String, JsonNode>> rawItems = new InMemoryStorage<>();
    private final InMemoryStorage<String, ExportDescription> rawExports = new InMemoryStorage<>();
    private final InMemoryStorage<String, ImportTableDescription> rawImports = new InMemoryStorage<>();
    private final InMemoryStorage<String, TableBackup> rawBackups = new InMemoryStorage<>();
    private final InMemoryStorage<String, BulkOperation> rawBulkOperations = new InMemoryStorage<>();
    private final Instance<RequestContext> requests = requestsFrom(caller);
    private final AccountAwareStorageBackend<TableDefinition> tables =
            new AccountAwareStorageBackend<>(rawTables, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<Map<String, JsonNode>> items =
            new AccountAwareStorageBackend<>(rawItems, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<ExportDescription> exports =
            new AccountAwareStorageBackend<>(rawExports, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<ImportTableDescription> imports =
            new AccountAwareStorageBackend<>(rawImports, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<TableBackup> backups =
            new AccountAwareStorageBackend<>(rawBackups, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<BulkOperation> bulkOperations =
            new AccountAwareStorageBackend<>(rawBulkOperations, requests, DEFAULT_ACCOUNT);

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private static void createOrders(DynamoDbService service) {
        service.createTable(TABLE, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
    }

    private static ObjectNode order(String marker) {
        return (ObjectNode) MAPPER.readTree("{\"id\":{\"S\":\"a\"},\"marker\":{\"S\":\"" + marker + "\"}}");
    }

    private static ObjectNode orderKey() {
        return (ObjectNode) MAPPER.readTree("{\"id\":{\"S\":\"a\"}}");
    }

    private static TableDefinition tableOf(String account) {
        DynamoDbService scratch = new DynamoDbService(AccountAwareStorageBackend.inMemory(account),
                new RegionResolver(REGION, account));
        createOrders(scratch);
        return scratch.describeTable(TABLE, REGION);
    }

    private static TableDefinition tableWithArn(String arn) {
        TableDefinition table = tableOf(OWNER);
        table.setTableArn(arn);
        return table;
    }

    private static Map<String, JsonNode> ordersOf(String account, String marker) {
        AccountAwareStorageBackend<Map<String, JsonNode>> scratchItems = AccountAwareStorageBackend.inMemory(account);
        DynamoDbService scratch = new DynamoDbService(AccountAwareStorageBackend.inMemory(account), scratchItems,
                new RegionResolver(REGION, account));
        createOrders(scratch);
        scratch.putItem(TABLE, order(marker), REGION);
        return new HashMap<>(scratchItems.getForAccount(account, KEY).orElseThrow());
    }

    private static String arnIn(String account, String resource) {
        return new RegionResolver(REGION, account).buildArn("dynamodb", REGION, account, resource);
    }

    private static ExportDescription exportOf(String account) {
        ExportDescription export = new ExportDescription();
        export.setExportArn(arnIn(account, "table/" + TABLE + "/export/01234567890123-abcdef01"));
        export.setExportStatus("COMPLETED");
        return export;
    }

    private static ImportTableDescription importOf(String account) {
        ImportTableDescription imported = new ImportTableDescription();
        imported.setImportArn(arnIn(account, "table/" + TABLE + "/import/01234567890123-abcdef01"));
        imported.setImportStatus("COMPLETED");
        return imported;
    }

    private static TableBackup backupOf(String account) {
        TableBackup backup = new TableBackup();
        backup.setBackupArn(arnIn(account, "table/" + TABLE + "/backup/01234567890123-abcdef01"));
        backup.setRegion(REGION);
        return backup;
    }

    private static BulkOperation bulkOperationOf(String account) {
        BulkOperationDescription description = new BulkOperationDescription();
        description.setBulkOperationArn(arnIn(account, "bulk-operation/01234567890123-abcdef01"));
        description.setBulkOperationStatus("COMPLETED");
        return new BulkOperation(description, TABLE, null);
    }

    private DynamoDbService start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        return new DynamoDbService(tables, items, exports, imports, backups, resolver, null, null, null, null, 0, 0);
    }

    private DynamoDbBulkOperationService startBulkOperations() {
        return new DynamoDbBulkOperationService(mock(DynamoDbService.class), mock(S3Service.class),
                new RegionResolver(REGION, DEFAULT_ACCOUNT), MAPPER, bulkOperations, Clock.systemUTC());
    }

    /** The accounts that find {@code storageKey} in {@code store}, each asking in turn in the order given. */
    private Set<String> accountsFinding(AccountAwareStorageBackend<?> store, String storageKey, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (store.get(storageKey).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void aLegacyTableGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawTables.put(KEY, tableOf(OWNER));

        start();

        assertEquals(Set.of(OWNER + "/" + KEY), rawTables.keys());
        assertEquals(Set.of(OWNER), accountsFinding(tables, KEY, OTHERS_FIRST));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:dynamodb:us-east-1::table/Orders",
        "arn:aws:dynamodb:us-east-1:12345:table/Orders", "arn:aws:dynamodb:us-east-1:abcdefghijkl:table/Orders"})
    void aLegacyTableWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(String arn) {
        String movedAtStart = REGION + "::AtStart";
        String plantedAfter = REGION + "::After";
        rawTables.put(movedAtStart, tableWithArn(arn));
        start();
        rawTables.put(plantedAfter, tableWithArn(arn));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + movedAtStart, plantedAfter), rawTables.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(tables, movedAtStart, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(tables, plantedAfter, OTHERS_FIRST)));
    }

    @Test
    void aLegacyTablePlantedAfterStartIsNotGivenToAnotherAccountThatNamesItFirst() {
        DynamoDbService service = start();
        TableDefinition table = tableOf(OWNER);
        rawTables.put(KEY, table);

        caller.set(OTHER);
        assertThrows(AwsException.class, () -> service.describeTable(TABLE, REGION));

        caller.set(OWNER);
        assertEquals(table.getTableArn(), service.describeTable(TABLE, REGION).getTableArn());
    }

    @Test
    void theOwnerOfALegacyTableStillReadsItsItemsThroughTheServiceAfterARestart() {
        rawTables.put(KEY, tableOf(OWNER));
        rawItems.put(KEY, ordersOf(OWNER, "saved before accounts"));
        start();

        DynamoDbService restarted = start();

        caller.set(OWNER);
        assertAll(
                () -> assertEquals("saved before accounts",
                        restarted.getItem(TABLE, orderKey(), REGION).path("marker").path("S").asString()),
                () -> assertEquals(Set.of(OWNER + "/" + KEY), rawTables.keys()),
                () -> assertEquals(Set.of(OWNER + "/" + KEY), rawItems.keys()));
    }

    @Test
    void theItemsOfALegacyTableAreNotGivenToTheDefaultAccountWhenItsArnNamesAnotherAccount() {
        rawTables.put(KEY, tableOf(OWNER));
        rawItems.put(KEY, ordersOf(OWNER, "saved before accounts"));

        start();

        assertEquals(Set.of(OWNER), accountsFinding(items, KEY, OTHERS_FIRST));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheTableKeyItsTableAndItemsStayTheOldOnesAreDroppedAndOneWarningSaysSo() {
        TableDefinition current = tableOf(OWNER);
        Map<String, JsonNode> currentItems = ordersOf(OWNER, "current");
        rawTables.put(KEY, tableOf(OWNER));
        rawItems.put(KEY, ordersOf(OWNER, "stale"));
        rawTables.put(OWNER + "/" + KEY, current);
        rawItems.put(OWNER + "/" + KEY, currentItems);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + KEY), rawTables.keys()),
                () -> assertSame(current, rawTables.get(OWNER + "/" + KEY).orElseThrow()),
                () -> assertEquals(Set.of(OWNER + "/" + KEY), rawItems.keys()),
                () -> assertSame(currentItems, rawItems.get(OWNER + "/" + KEY).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        rawTables.put(KEY, tableOf(OWNER));
        rawTables.put(OWNER + "/" + KEY, tableOf(OWNER));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(rawTables.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(Set.of(OWNER + "/" + KEY), keysAfterFirstStart);
        assertAll(
                () -> assertEquals(keysAfterFirstStart, rawTables.keys()),
                () -> assertTrue(warnings.isEmpty(), warnings::toString));
    }

    @Test
    void aLegacyExportGoesToTheAccountItsArnNamesAndToNoOtherAccount() {
        ExportDescription export = exportOf(OWNER);
        rawExports.put(export.getExportArn(), export);

        DynamoDbService service = start();

        caller.set(OTHER);
        assertThrows(AwsException.class, () -> service.describeExport(export.getExportArn()));
        caller.set(OWNER);
        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + export.getExportArn()), rawExports.keys()),
                () -> assertEquals(export.getExportArn(), service.describeExport(export.getExportArn()).getExportArn()));
    }

    @Test
    void aLegacyImportGoesToTheAccountItsArnNamesAndToNoOtherAccount() {
        ImportTableDescription imported = importOf(OWNER);
        rawImports.put(imported.getImportArn(), imported);

        DynamoDbService service = start();

        caller.set(OTHER);
        assertThrows(AwsException.class, () -> service.describeImport(imported.getImportArn()));
        caller.set(OWNER);
        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + imported.getImportArn()), rawImports.keys()),
                () -> assertEquals(imported.getImportArn(), service.describeImport(imported.getImportArn()).getImportArn()));
    }

    @Test
    void aLegacyBackupGoesToTheAccountItsArnNamesAndToNoOtherAccount() {
        TableBackup backup = backupOf(OWNER);
        rawBackups.put(backup.getBackupArn(), backup);

        start();

        assertEquals(Set.of(OWNER + "/" + backup.getBackupArn()), rawBackups.keys());
        assertEquals(Set.of(OWNER), accountsFinding(backups, backup.getBackupArn(), OTHERS_FIRST));
    }

    @Test
    void aLegacyBulkOperationGoesToTheAccountItsArnNamesAndToNoOtherAccount() {
        BulkOperation operation = bulkOperationOf(OWNER);
        String arn = operation.getDescription().getBulkOperationArn();
        rawBulkOperations.put(arn, operation);

        startBulkOperations();

        assertEquals(Set.of(OWNER + "/" + arn), rawBulkOperations.keys());
        assertEquals(Set.of(OWNER), accountsFinding(bulkOperations, arn, OTHERS_FIRST));
    }

    @Test
    void aLegacyRecordPlantedAfterStartIsReadByTheAccountItsArnNamesAndByNoOther() {
        start();
        startBulkOperations();
        ExportDescription export = exportOf(OWNER);
        BulkOperation operation = bulkOperationOf(OWNER);
        String bulkArn = operation.getDescription().getBulkOperationArn();
        rawExports.put(export.getExportArn(), export);
        rawBulkOperations.put(bulkArn, operation);

        assertAll(
                () -> assertEquals(Set.of(OWNER), accountsFinding(exports, export.getExportArn(), OTHERS_FIRST)),
                () -> assertEquals(Set.of(OWNER), accountsFinding(bulkOperations, bulkArn, OTHERS_FIRST)),
                () -> assertFalse(rawExports.keys().contains(export.getExportArn())));
    }
}
