package io.floci.aws.services.floci.duck;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The S3 paths a request to floci-duck names, which a forward access session for it may reach. */
class FlociDuckClientS3PathsTest {

    @Test
    void aGlobReachesTheKeysUnderItsFolder() {
        assertEquals(List.of("data/events/", "data/sales/"), FlociDuckClient.s3Paths(
                "CREATE VIEW v AS SELECT * FROM read_csv_auto('s3://data/events/*.csv');",
                "SELECT * FROM read_parquet('s3://data/sales/**/part-*.parquet')"));
    }

    @Test
    void aFileOrAFolderWithoutAGlobIsItsKey() {
        assertEquals(List.of("results/q/1.csv", "data/events/"),
                FlociDuckClient.s3Paths("s3://results/q/1.csv", "read_csv(['s3://data/events/'])"));
    }

    @Test
    void anIcebergMetadataPathGivesTheTablesLocation() {
        assertEquals(List.of("lake/db/t/", "lake/"), FlociDuckClient.s3Paths(
                "iceberg_scan('s3://lake/db/t/metadata/00001-abc.metadata.json')",
                "iceberg_scan('s3://lake/metadata/v1.metadata.json')"));
    }

    @Test
    void hadoopSchemesAndABareBucketAreRead() {
        assertEquals(List.of("emr/out/", "whole/"), FlociDuckClient.s3Paths(
                "read_parquet('s3a://emr/out/*.parquet'), read_csv('s3n://whole')"));
    }

    @Test
    void aPathEndsAtTheQuoteThatEndsItsLiteral() {
        assertEquals(List.of("data/k.csv"), FlociDuckClient.s3Paths("read_csv('s3://data/k.csv') -- 'x'"));
        assertEquals(List.of(), FlociDuckClient.s3Paths(null, "", "SELECT 1"));
    }
}
