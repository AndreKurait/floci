package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.bcmdataexports.model.DataQuery;
import io.floci.aws.services.bcmdataexports.model.DestinationConfiguration;
import io.floci.aws.services.bcmdataexports.model.Export;
import io.floci.aws.services.bcmdataexports.model.ExportExecution;
import io.floci.aws.services.bcmdataexports.model.RefreshCadence;
import io.floci.aws.services.cur.ReportBucketAccess;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Pure unit test that simulates two distinct accounts owning BCM exports and
 * asserts {@link BcmDataExportsService#listAllExportsByAccount} surfaces both
 * — necessary for the daily emission scheduler to emit for accounts other
 * than the default.
 */
class BcmDataExportsAccountIsolationTest {

    @Test
    void listAllExportsByAccount_returnsEntriesFromEveryAccount() {
        InMemoryStorage<String, Export> rawExports = new InMemoryStorage<>();
        InMemoryStorage<String, ExportExecution> rawExecutions = new InMemoryStorage<>();
        AccountAwareStorageBackend<Export> exportStore =
                new AccountAwareStorageBackend<>(rawExports, null, "000000000000");
        AccountAwareStorageBackend<ExportExecution> executionStore =
                new AccountAwareStorageBackend<>(rawExecutions, null, "000000000000");

        exportStore.putForAccount("111111111111",
                "arn:aws:bcm-data-exports:us-east-1:111111111111:export/alpha",
                exportNamed("alpha", "111111111111"));
        exportStore.putForAccount("222222222222",
                "arn:aws:bcm-data-exports:us-east-1:222222222222:export/bravo",
                exportNamed("bravo", "222222222222"));

        BcmDataExportsService service = new BcmDataExportsService(exportStore, executionStore,
                new RegionResolver("us-east-1", "000000000000"), mock(ReportBucketAccess.class));

        Map<String, List<Export>> grouped = service.listAllExportsByAccount();
        assertThat(grouped, hasKey("111111111111"));
        assertThat(grouped, hasKey("222222222222"));
        assertThat(grouped.get("111111111111").stream().map(Export::getName).toList(),
                containsInAnyOrder("alpha"));
        assertThat(grouped.get("222222222222").stream().map(Export::getName).toList(),
                containsInAnyOrder("bravo"));
    }

    @Test
    void recordExecution_landsInRequestedAccountPartition() {
        InMemoryStorage<String, Export> rawExports = new InMemoryStorage<>();
        InMemoryStorage<String, ExportExecution> rawExecutions = new InMemoryStorage<>();
        AccountAwareStorageBackend<Export> exportStore =
                new AccountAwareStorageBackend<>(rawExports, null, "000000000000");
        AccountAwareStorageBackend<ExportExecution> executionStore =
                new AccountAwareStorageBackend<>(rawExecutions, null, "000000000000");

        BcmDataExportsService service = new BcmDataExportsService(exportStore, executionStore,
                new RegionResolver("us-east-1", "000000000000"), mock(ReportBucketAccess.class));

        ExportExecution exec = service.recordExecution("777777777777",
                "arn:aws:bcm-data-exports:us-east-1:777777777777:export/x", "SCHEDULE");

        // Looking up via the same account should find it.
        ExportExecution roundtrip = executionStore.getForAccount("777777777777",
                "arn:aws:bcm-data-exports:us-east-1:777777777777:export/x::"
                        + exec.getExecutionId()).orElseThrow();
        assertThat(roundtrip.getCreatedBy(), equalTo("SCHEDULE"));
    }

    /** The export's ARN and its owner name the one account the create ran in, not the deployment default. */
    @Test
    void createExport_mintsTheArnInTheAccountThatOwnsTheExport() {
        AccountAwareStorageBackend<Export> exportStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111");
        AccountAwareStorageBackend<ExportExecution> executionStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111");
        RegionResolver resolver = spy(new RegionResolver("us-east-1", "111111111111"));
        when(resolver.getAccountId()).thenReturn("222222222222");
        BcmDataExportsService service = new BcmDataExportsService(
                exportStore, executionStore, resolver, mock(ReportBucketAccess.class));

        Export created = service.createExport(validExport("alpha"), null, "us-east-1");

        AwsArnUtils.Arn arn = AwsArnUtils.parse(created.getExportArn());
        assertThat(arn.accountId(), equalTo("222222222222"));
        assertThat(created.getOwnerAccountId(), equalTo(arn.accountId()));
        assertThat(arn.region(), equalTo("us-east-1"));
        assertThat(arn.resource(), equalTo("export/alpha"));
    }

    /** The Data Exports user guide gives a query one FROM, "Required", and its keywords in either case. */
    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM COST_AND_USAGE_REPORT", "select a from COST_AND_USAGE_REPORT limit 5",
            "SELECT product.from_location AS b\nFROM COST_AND_USAGE_REPORT WHERE c = 'x FROM FOCUS_1_2_AWS'",
            "SELECT a -- FROM FOCUS_1_2_AWS\nFROM/**/COST_AND_USAGE_REPORT;", "SELECT a FROM \"COST_AND_USAGE_REPORT\""})
    void aQueryIsOfTheOneTableItSelectsFrom(String query) {
        assertThat(service().queriedTableArn(query, "us-east-1").orElseThrow(),
                equalTo("arn:aws:bcm-data-exports:us-east-1:111111111111:table/COST_AND_USAGE_REPORT"));
    }

    /** An export whose query names no table, or more than one, is refused, as no check can be made on what it is of. */
    @ParameterizedTest
    @ValueSource(strings = {"SELECT 1", "SELECT a FROM", "SELECT 'a FROM COST_AND_USAGE_REPORT'",
            "SELECT a FROM COST_AND_USAGE_REPORT, FOCUS_1_2_AWS", "SELECT a FROM (SELECT a FROM COST_AND_USAGE_REPORT)",
            "SELECT a FROM COST_AND_USAGE_REPORT JOIN FOCUS_1_2_AWS", "SELECT a FROM x.COST_AND_USAGE_REPORT"})
    void anExportOfNoOneTableIsRefused(String query) {
        BcmDataExportsService service = service();
        Export export = validExport("alpha");
        export.getDataQuery().setQueryStatement(query);

        assertThat(service.queriedTableArn(query, "us-east-1").isPresent(), equalTo(false));
        AwsException refused = assertThrows(AwsException.class, () -> service.createExport(export, null, "us-east-1"));
        assertThat(refused.getErrorCode(), equalTo("ValidationException"));
    }

    /** Every table the guide's dictionary names, and no other: "column names and table names are case-sensitive". */
    @Test
    void anExportIsOfATableTheGuideNames() {
        BcmDataExportsService service = service();
        for (String table : List.of("CARBON_EMISSIONS", "COST_AND_USAGE_DASHBOARD", "COST_AND_USAGE_REPORT",
                "COST_OPTIMIZATION_RECOMMENDATIONS", "FOCUS_1_0_AWS", "FOCUS_1_2_AWS")) {
            assertThat(service.createExport(exportOf(table, table), null, "us-east-1").getName(), equalTo(table));
        }
        for (String table : List.of("NOT_A_REAL_TABLE_XYZ", "cost_and_usage_report", "Cost_And_Usage_Dashboard")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.createExport(exportOf("other", table), null, "us-east-1"));
            assertThat(refused.getErrorCode(), equalTo("ValidationException"));
            assertThat(refused.getMessage(), equalTo("Table name " + table + " is invalid"));
        }
        assertThat(service.listExports(null, null).items().size(), equalTo(6));
    }

    /** The tables that need another service's action too are among those an export can be of. */
    @Test
    void theTablesThatNeedMoreAreTablesAnExportCanBeOf() {
        List<String> tables = IamAuthorizedActions.companions("bcm-data-exports:CreateExport").getFirst().actingOn();
        assertThat(tables.isEmpty(), equalTo(false));
        for (String table : tables) {
            assertThat(table, BcmDataExportsTables.has(table.substring("table/".length())), equalTo(true));
        }
    }

    /** "The SQL statement can be altered after an export has been created, but the table selected can't be changed". */
    @Test
    void anUpdateKeepsTheTableOfAnExport() {
        BcmDataExportsService service = service();
        for (List<String> change : List.of(List.of("FOCUS_1_2_AWS", "COST_AND_USAGE_REPORT"),
                List.of("COST_AND_USAGE_REPORT", "FOCUS_1_2_AWS"))) {
            String table = change.getFirst();
            String arn = service.createExport(exportOf(table, table), null, "us-east-1").getExportArn();
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.updateExport(arn, exportOf(table, change.getLast())));
            assertThat(refused.getErrorCode(), equalTo("ValidationException"));
            assertThat(refused.getMessage(), equalTo("'TableName' may not change after creation"));
            assertThat(service.getExport(arn).getDataQuery().getQueryStatement(), equalTo("SELECT a FROM " + table));

            Export narrower = exportOf(table, table);
            narrower.getDataQuery().setQueryStatement("SELECT b from " + table + " LIMIT 5");
            service.updateExport(arn, narrower);
            assertThat(service.getExport(arn).getDataQuery().getQueryStatement(),
                    equalTo("SELECT b from " + table + " LIMIT 5"));
        }
    }

    /** The rollback of a stack puts back what the export was before, also with a table no update could give it. */
    @Test
    void anExportIsPutBackAsItWas() {
        BcmDataExportsService service = service();
        String arn = service.createExport(exportOf("alpha", "COST_AND_USAGE_REPORT"), Map.of("team", "red"),
                "us-east-1").getExportArn();
        for (String table : List.of("FOCUS_1_2_AWS", "focus_1_2_aws")) {
            service.putBack(arn, exportOf("alpha", table));
            Export held = service.getExport(arn);
            assertThat(held.getDataQuery().getQueryStatement(), equalTo("SELECT a FROM " + table));
            assertThat(held.getExportArn(), equalTo(arn));
            assertThat(held.getOwnerAccountId(), equalTo("111111111111"));
            assertThat(held.getResourceTags(), equalTo(Map.of("team", "red")));
        }
        assertThrows(AwsException.class, () -> service.putBack(arn + "-2", exportOf("alpha", "FOCUS_1_2_AWS")));
    }

    private static Export exportOf(String name, String table) {
        Export export = validExport(name);
        export.getDataQuery().setQueryStatement("SELECT a FROM " + table);
        return export;
    }

    private static BcmDataExportsService service() {
        return new BcmDataExportsService(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111"),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111"),
                new RegionResolver("us-east-1", "111111111111"), mock(ReportBucketAccess.class));
    }

    // Catches: a request giving a tag that would pass for CloudFormation's; or tags a store refused to write staying on
    // the export, where IAM reads them.
    @Test
    void aTagKeyOfAwsIsRefusedAndTagsThatWereNotStoredAreNotOnTheExport() {
        AtomicBoolean refusing = new AtomicBoolean();
        InMemoryStorage<String, Export> exports = new InMemoryStorage<>() {
            @Override
            public void put(String key, Export value) {
                if (refusing.get()) {
                    throw new IllegalStateException("disk full");
                }
                super.put(key, value);
            }
        };
        BcmDataExportsService service = new BcmDataExportsService(exports, new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "111111111111"), mock(ReportBucketAccess.class));
        Map<String, String> reserved = Map.of("aws:cloudformation:stack-name", "billing");
        assertThrows(AwsException.class, () -> service.createExport(validExport("tagged"), reserved, "us-east-1"));
        String arn = service.createExport(validExport("tagged"), Map.of("team", "a"), "us-east-1").getExportArn();
        assertThrows(AwsException.class, () -> service.tagResource(arn, reserved));

        refusing.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("team", "b")));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("team")));

        assertThat(service.getExport(arn).getResourceTags(), equalTo(Map.of("team", "a")));
    }

    private static Export validExport(String name) {
        DataQuery query = new DataQuery();
        query.setQueryStatement("SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT");
        DestinationConfiguration.S3Destination s3 = new DestinationConfiguration.S3Destination();
        s3.setS3Bucket("exports-bucket");
        s3.setS3Region("us-east-1");
        DestinationConfiguration destination = new DestinationConfiguration();
        destination.setS3Destination(s3);
        RefreshCadence cadence = new RefreshCadence();
        cadence.setFrequency("SYNCHRONOUS");
        Export export = new Export();
        export.setName(name);
        export.setDataQuery(query);
        export.setDestinationConfigurations(destination);
        export.setRefreshCadence(cadence);
        return export;
    }

    private static Export exportNamed(String name, String ownerAccountId) {
        Export e = new Export();
        e.setName(name);
        e.setExportArn("arn:aws:bcm-data-exports:us-east-1:" + ownerAccountId + ":export/" + name);
        e.setOwnerAccountId(ownerAccountId);
        return e;
    }
}
