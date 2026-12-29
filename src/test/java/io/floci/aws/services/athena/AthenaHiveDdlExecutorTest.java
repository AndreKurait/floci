package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AthenaHiveDdlExecutorTest {

    @Test
    void dropTableIfExistsStaysANoOpWhenAnotherDropWinsTheRace() {
        GlueService glue = Mockito.mock(GlueService.class);
        Table table = new Table();
        table.setName("events");
        when(glue.getTable("lake", "events")).thenReturn(table);
        doThrow(new AwsException("EntityNotFoundException", "Table not found", 400)).when(glue).deleteTable("lake", "events");
        AthenaHiveDdlExecutor executor = new AthenaHiveDdlExecutor(glue, Mockito.mock(S3Service.class),
                Mockito.mock(AthenaIcebergStatements.class));

        assertDoesNotThrow(() -> executor.execute(AthenaHiveDdl.parse("DROP TABLE IF EXISTS events"), "lake"));
        AwsException e = assertThrows(AwsException.class,
                () -> executor.execute(AthenaHiveDdl.parse("DROP TABLE events"), "lake"));
        assertEquals("EntityNotFoundException", e.getErrorCode());
    }

    /**
     * In an S3 Tables context catalog, DROP TABLE deletes the bucket's table and OPTIMIZE is refused as VACUUM is; in
     * the default catalog, OPTIMIZE is not supported yet.
     */
    @Test
    void optimizeIsRefusedInAnS3TablesCatalogAndNotSupportedYetInTheDefaultOne() {
        AthenaIcebergStatements iceberg = Mockito.mock(AthenaIcebergStatements.class);
        AthenaHiveDdlExecutor executor = new AthenaHiveDdlExecutor(Mockito.mock(GlueService.class),
                Mockito.mock(S3Service.class), iceberg);

        executor.execute(AthenaHiveDdl.parse("DROP TABLE orders"), "s3tablescatalog/lake", "sales");
        verify(iceberg).dropS3Table("lake", "sales", "orders", false, null);
        AwsException optimize = assertThrows(AwsException.class, () -> executor.execute(
                AthenaHiveDdl.parse("OPTIMIZE orders REWRITE DATA USING BIN_PACK"), "s3tablescatalog/lake", "sales"));
        assertTrue(optimize.getMessage().contains("not supported on S3 Tables"), optimize.getMessage());

        AwsException unsupported = assertThrows(AwsException.class, () -> executor.execute(
                AthenaHiveDdl.parse("OPTIMIZE lake.events REWRITE DATA USING BIN_PACK"), "default"));
        assertEquals("OPTIMIZE is not supported yet", unsupported.getMessage());
    }

    /** A table of an S3 Tables catalog is created and dropped as the statement's caller. */
    @Test
    void aTableOfAnS3TablesCatalogIsCreatedAndDroppedWithTheCallersAccess() {
        AthenaIcebergStatements iceberg = Mockito.mock(AthenaIcebergStatements.class);
        AthenaHiveDdlExecutor executor = new AthenaHiveDdlExecutor(Mockito.mock(GlueService.class),
                Mockito.mock(S3Service.class), iceberg);
        AthenaIcebergStatements.CallerAccess access = access(new ArrayList<>(), true);

        executor.execute(AthenaHiveDdl.parse("CREATE TABLE orders (id bigint) TBLPROPERTIES ('table_type'='ICEBERG')"),
                "s3tablescatalog/lake", "sales", access);
        executor.execute(AthenaHiveDdl.parse("DROP TABLE IF EXISTS orders"), "s3tablescatalog/lake", "sales", access);

        verify(iceberg).createS3Table(eq("lake"), eq("sales"), any(), same(access));
        verify(iceberg).dropS3Table("lake", "sales", "orders", true, access);
    }

    /**
     * MSCK REPAIR TABLE lists the table's location to find partitions, and under IAM enforcement does so as its caller:
     * a caller who may not list the location there gets the repair refused, naming the action and the location, and
     * no partition is added; one who may has the folders it finds added.
     */
    @Test
    void aRepairListsTheLocationOnlyWhenTheCallerMayListIt() {
        GlueService glue = Mockito.mock(GlueService.class);
        S3Service s3 = Mockito.mock(S3Service.class);
        when(glue.getTable("lake", "events")).thenReturn(partitionedTable("s3://data/events/"));
        when(glue.getPartitions("lake", "events")).thenReturn(List.of());
        when(s3.listObjectsWithPrefixes(eq("data"), eq("events/"), isNull(), anyInt(), isNull(), isNull()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(new S3Object("data", "events/dt=1/part-0",
                        new byte[]{1}, "text/csv", "etag")), List.of(), false, null));
        AthenaHiveDdlExecutor executor = new AthenaHiveDdlExecutor(glue, s3, Mockito.mock(AthenaIcebergStatements.class));
        List<String> listed = new ArrayList<>();

        AwsException refused = assertThrows(AwsException.class, () -> executor.execute(
                AthenaHiveDdl.parse("MSCK REPAIR TABLE events"), "awsdatacatalog", "lake", access(listed, false)));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("s3:ListBucket on s3://data/events/"), refused.getMessage());
        assertEquals(List.of("data/events/"), listed);
        verify(s3, never()).listObjectsWithPrefixes(anyString(), anyString(), any(), anyInt(), any(), any());
        verify(glue, never()).createPartition(anyString(), anyString(), any());

        executor.execute(AthenaHiveDdl.parse("MSCK REPAIR TABLE events"), "awsdatacatalog", "lake",
                access(listed, true));

        verify(glue).createPartition(eq("lake"), eq("events"), any());
    }

    /** A DROP TABLE of an Iceberg table deletes its files as its caller ({@link AthenaIcebergStatements#purge}). */
    @Test
    void aDropOfAnIcebergTablePurgesItsFilesWithTheCallersAccess() {
        GlueService glue = Mockito.mock(GlueService.class);
        AthenaIcebergStatements iceberg = Mockito.mock(AthenaIcebergStatements.class);
        Table table = partitionedTable("s3://lake/t/");
        table.setParameters(new HashMap<>(Map.of("table_type", "ICEBERG")));
        when(glue.getTable("lake", "t")).thenReturn(table);
        AthenaHiveDdlExecutor executor = new AthenaHiveDdlExecutor(glue, Mockito.mock(S3Service.class), iceberg);
        AthenaIcebergStatements.CallerAccess access = access(new ArrayList<>(), true);

        executor.execute(AthenaHiveDdl.parse("DROP TABLE t"), "awsdatacatalog", "lake", access);

        verify(iceberg).purge(table, access);
        verify(iceberg, never()).purge(table);
    }

    private static Table partitionedTable(String location) {
        Table table = new Table();
        table.setName(location.contains("events") ? "events" : "t");
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setLocation(location);
        table.setStorageDescriptor(descriptor);
        table.setPartitionKeys(List.of(new Column("dt", "string")));
        return table;
    }

    private static AthenaIcebergStatements.CallerAccess access(List<String> listed, boolean mayList) {
        return new AthenaIcebergStatements.CallerAccess() {
            @Override
            public <T> T asCaller(Supplier<T> call) {
                return call.get();
            }

            @Override
            public List<Map<String, Object>> query(String sql, String setup, String location) {
                return List.of();
            }

            @Override
            public boolean mayList(String bucket, String prefix) {
                listed.add(bucket + "/" + prefix);
                return mayList;
            }

            @Override
            public boolean mayDelete(String bucket, String key) {
                return true;
            }
        };
    }

    @Test
    void aFolderWithAnInvalidEscapeIsNotAPartitionFolder() {
        Column region = new Column();
        region.setName("region");

        assertNull(AthenaHiveDdlExecutor.hivePartitionValues("region=bad%ZZ/part-0", List.of(region)));
        assertEquals(List.of("sa/west"), AthenaHiveDdlExecutor.hivePartitionValues("region=sa%2fwest/part-0", List.of(region)));
    }

    @Test
    void hiveEscapesTheCharactersItReservesInFolderNames() {
        assertEquals("sa%2Fwest%3Dx%25", AthenaHiveDdlExecutor.escapePathName("sa/west=x%"));
        assertEquals("2026-11-14 10.00", AthenaHiveDdlExecutor.escapePathName("2026-11-14 10.00"));
    }
}
