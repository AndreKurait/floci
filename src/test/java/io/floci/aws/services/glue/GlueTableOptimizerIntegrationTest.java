package io.floci.aws.services.glue;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.BatchGetTableOptimizerResponse;
import software.amazon.awssdk.services.glue.model.CompactionStrategy;
import software.amazon.awssdk.services.glue.model.ConfigurationSource;
import software.amazon.awssdk.services.glue.model.ConnectionType;
import software.amazon.awssdk.services.glue.model.GetTableOptimizerResponse;
import software.amazon.awssdk.services.glue.model.TableOptimizerConfiguration;
import software.amazon.awssdk.services.glue.model.TableOptimizerType;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The optimizers of Iceberg tables, whose configuration Floci keeps. */
@QuarkusTest
class GlueTableOptimizerIntegrationTest {

    private static final String ACCOUNT = "555566668165";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/optimizer";
    private static final String OTHER_ROLE = ROLE + "-2";

    private GlueClient glue;

    @BeforeEach
    void createTables() {
        glue = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1);
        glue.createDatabase(request -> request.databaseInput(input -> input.name("lake")));
        table("events", "ICEBERG");
        table("events:old", "ICEBERG");
        table("plain", null);
    }

    @AfterEach
    void deleteTables() {
        glue.deleteDatabase(request -> request.name("lake"));
        glue.close();
    }

    private void table(String name, String type) {
        glue.createTable(request -> request.databaseName("lake").tableInput(input -> input.name(name)
                .parameters(type == null ? Map.of() : Map.of("table_type", type))));
    }

    @Test
    void anOptimizerIsKeptChangedAndDeleted() {
        glue.createConnection(request -> request.connectionInput(input -> input.name("lake-vpc")
                .connectionType(ConnectionType.NETWORK).connectionProperties(Map.of())));
        TableOptimizerConfiguration given = TableOptimizerConfiguration.builder().roleArn(ROLE).enabled(true)
                .vpcConfiguration(vpc -> vpc.glueConnectionName("lake-vpc"))
                .compactionConfiguration(compaction -> compaction.icebergConfiguration(iceberg ->
                        iceberg.strategy(CompactionStrategy.SORT).minInputFiles(7).deleteFileThreshold(2))).build();
        create("Events", TableOptimizerType.COMPACTION, given);
        GetTableOptimizerResponse held = get("events", TableOptimizerType.COMPACTION);
        assertEquals(List.of(ACCOUNT, "lake", "events"),
                List.of(held.catalogId(), held.databaseName(), held.tableName()));
        assertEquals(TableOptimizerType.COMPACTION, held.tableOptimizer().type());
        assertEquals(given, held.tableOptimizer().configuration());
        assertEquals(ConfigurationSource.TABLE, held.tableOptimizer().configurationSource());
        assertNull(held.tableOptimizer().lastRun());
        assertTrue(glue.listTableOptimizerRuns(request -> request.catalogId(ACCOUNT).databaseName("lake")
                .tableName("events").type(TableOptimizerType.COMPACTION).maxResults(5)).tableOptimizerRuns().isEmpty());
        assertAwsError("AlreadyExistsException", 400,
                () -> create("events", TableOptimizerType.COMPACTION, given));

        // Another type is another optimizer, and an update replaces the configuration.
        TableOptimizerConfiguration retention = TableOptimizerConfiguration.builder().roleArn(ROLE).enabled(true)
                .retentionConfiguration(configuration -> configuration.icebergConfiguration(iceberg ->
                        iceberg.snapshotRetentionPeriodInDays(7).numberOfSnapshotsToRetain(3).cleanExpiredFiles(false)
                                .runRateInHours(168))).build();
        create("events", TableOptimizerType.RETENTION, retention);
        TableOptimizerConfiguration disabled = TableOptimizerConfiguration.builder().roleArn(OTHER_ROLE)
                .enabled(false).build();
        glue.updateTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName("lake").tableName("events")
                .type(TableOptimizerType.COMPACTION).tableOptimizerConfiguration(disabled));
        assertEquals(disabled, get("events", TableOptimizerType.COMPACTION).tableOptimizer().configuration());
        assertEquals(retention, get("events", TableOptimizerType.RETENTION).tableOptimizer().configuration());

        glue.deleteTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName("lake").tableName("events")
                .type(TableOptimizerType.COMPACTION));
        assertAwsError("EntityNotFoundException", 400, () -> get("events", TableOptimizerType.COMPACTION));
        assertAwsError("EntityNotFoundException", 400, () -> glue.deleteTableOptimizer(request -> request
                .catalogId(ACCOUNT).databaseName("lake").tableName("events").type(TableOptimizerType.COMPACTION)));
        assertAwsError("EntityNotFoundException", 400, () -> glue.updateTableOptimizer(request -> request
                .catalogId(ACCOUNT).databaseName("lake").tableName("events").type(TableOptimizerType.COMPACTION)
                .tableOptimizerConfiguration(disabled)));
        glue.deleteConnection(request -> request.connectionName("lake-vpc"));
    }

    @Test
    void anOptimizerGoesWithItsTableAloneAndABatchReportsWhatIsMissing() {
        TableOptimizerConfiguration enabled = configuration(configuration -> { });
        create("events", TableOptimizerType.ORPHAN_FILE_DELETION, enabled);
        create("events:old", TableOptimizerType.ORPHAN_FILE_DELETION, enabled);
        glue.deleteTable(request -> request.databaseName("lake").name("events"));
        table("events", "ICEBERG");

        BatchGetTableOptimizerResponse batch = glue.batchGetTableOptimizer(request -> request.entries(
                entry -> entry.catalogId(ACCOUNT).databaseName("lake").tableName("events:old")
                        .type(TableOptimizerType.ORPHAN_FILE_DELETION),
                entry -> entry.databaseName("lake").tableName("events").type(TableOptimizerType.ORPHAN_FILE_DELETION),
                entry -> entry.catalogId("no-such-catalog").databaseName("lake").tableName("events:old")
                        .type(TableOptimizerType.ORPHAN_FILE_DELETION),
                entry -> entry.databaseName("lake").tableName("events:old")));
        assertEquals(1, batch.tableOptimizers().size());
        assertEquals("events:old", batch.tableOptimizers().getFirst().tableName());
        assertEquals(enabled, batch.tableOptimizers().getFirst().tableOptimizer().configuration());
        assertEquals(List.of("EntityNotFoundException", "EntityNotFoundException", "InvalidInputException"),
                batch.failures().stream().map(failure -> failure.error().errorCode()).toList());
        assertEquals("events", batch.failures().getFirst().tableName());
        assertEquals(TableOptimizerType.ORPHAN_FILE_DELETION, batch.failures().getFirst().type());
        assertFalse(batch.failures().getFirst().error().errorMessage().isBlank());
    }

    @Test
    void whatCannotBeOptimizedIsRefused() {
        assertAwsError("InvalidInputException", 400,
                () -> create("plain", TableOptimizerType.COMPACTION, configuration(configuration -> { })));
        assertAwsError("EntityNotFoundException", 400,
                () -> create("none", TableOptimizerType.COMPACTION, configuration(configuration -> { })));
        for (TableOptimizerConfiguration refused : List.of(
                TableOptimizerConfiguration.builder().enabled(true).build(),
                TableOptimizerConfiguration.builder().roleArn(ROLE).build(),
                configuration(given -> given.retentionConfiguration(retention ->
                        retention.icebergConfiguration(iceberg -> iceberg.runRateInHours(2)))),
                configuration(given -> given.orphanFileDeletionConfiguration(orphans ->
                        orphans.icebergConfiguration(iceberg -> iceberg.runRateInHours(169)))))) {
            assertAwsError("InvalidInputException", 400,
                    () -> create("events", TableOptimizerType.RETENTION, refused));
        }
        assertAwsError("EntityNotFoundException", 400, () -> create("events", TableOptimizerType.RETENTION,
                configuration(given -> given.vpcConfiguration(vpc -> vpc.glueConnectionName("none")))));
        assertAwsError("ValidationException", 400, () -> glue.createTableOptimizer(request -> request
                .catalogId(ACCOUNT).databaseName("lake").tableName("events").type("vacuum")
                .tableOptimizerConfiguration(configuration(given -> { }))));
        AwsServiceException missing = assertAwsError("ValidationException", 400,
                () -> glue.getTableOptimizer(request -> request.databaseName("lake").tableName("events")
                        .type(TableOptimizerType.COMPACTION)));
        assertTrue(missing.awsErrorDetails().errorMessage().contains("CatalogId"), missing::getMessage);
        assertAwsError("EntityNotFoundException", 400, () -> get("events", TableOptimizerType.RETENTION));
    }

    private static TableOptimizerConfiguration configuration(Consumer<TableOptimizerConfiguration.Builder> more) {
        return TableOptimizerConfiguration.builder().roleArn(ROLE).enabled(true).applyMutation(more).build();
    }

    private void create(String table, TableOptimizerType type, TableOptimizerConfiguration configuration) {
        glue.createTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName("lake").tableName(table)
                .type(type).tableOptimizerConfiguration(configuration));
    }

    private GetTableOptimizerResponse get(String table, TableOptimizerType type) {
        return glue.getTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName("lake").tableName(table)
                .type(type));
    }
}
