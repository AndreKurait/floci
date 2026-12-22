package io.floci.aws.services.floci.duck;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * floci-duck reads a location Floci names in its setup SQL from its own network position, with no egress check, and
 * httpfs reads S3 settings from an {@code s3://} path's query string, so only an S3 location reaches it.
 */
class DuckLocationsTest {

    @Test
    void anS3LocationNamingABucketIsReadable() {
        for (String location : List.of("s3://bucket", "s3://bucket/", "s3://bucket/events/dt=2026-01-01/part-0.parquet",
                "s3a://my.bucket-1/path/to/x.parquet", "s3n://abc/k", "s3://b/", "s3://Legacy_Bucket/k",
                "s3://bucket/events/*/region=[ab]/", "s3://bucket/a b/it is+fine%20.csv", "s3://bucket/o'brien/")) {
            assertTrue(DuckLocations.readable(location), location);
            assertEquals(location, DuckLocations.require(location, "The table's location"));
        }
    }

    @Test
    void anyOtherLocationIsRefusedWithoutRepeatingIt() {
        for (String location : Arrays.asList(
                "http://example.com/data.csv", "https://example.com/metadata.json", "file:///data/x.csv",
                "/data/x.csv", "data/x.csv", "hf://datasets/x/y", "gcs://bucket/key", "gs://bucket/key",
                "az://container/key", "azure://container/key", "s3://bucket/key?s3_region=us-west-2",
                "s3://bucket/key#fragment", "s3://bucket/a\nb", "s3://bucket/a\rb",
                "s3://bucket/a\u0000b", "s3://bucket/a\u0085b", "s3://bucket/a\u2028b", "S3://bucket/key",
                "s3://-bucket/key", "s3://./key", "s3://../key", "s3://user@bucket/key", "s3://bucket:9000/key",
                "s3://bu%2Fcket/key", "s3://" + "b".repeat(256) + "/key", "s3:///key", "s3://", "", null)) {
            assertFalse(DuckLocations.readable(location), String.valueOf(location));
            AwsException refused = assertThrows(AwsException.class,
                    () -> DuckLocations.require(location, "The table's location"));
            assertEquals("InvalidRequestException", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
            assertTrue(refused.getMessage().startsWith("The table's location is not a location Floci reads"),
                    refused.getMessage());
            if (location != null && location.length() > "s3://".length()) {
                assertFalse(refused.getMessage().contains(location), refused.getMessage());
            }
            assertThrows(AwsException.class, () -> DuckLocations.literal(location, "/**", "The table's location"));
            assertThrows(AwsException.class, () -> DuckLocations.exactLiteral(location, "An object's location"));
        }
    }

    /** A location or key holding a quote is read as data: the literal doubles it, so the location cannot end it. */
    @Test
    void aQuoteInALocationStaysInsideItsLiteral() {
        String breakout = "s3://bucket/x'); SELECT 1; --";

        assertEquals("'s3://bucket/x''); SELECT 1; --/**'", DuckLocations.literal(breakout, "/**", "The location"));
        assertEquals("'s3://bucket/o''brien/part[*][[]1].csv'",
                DuckLocations.exactLiteral("s3://bucket/o'brien/part*[1].csv", "The location"));
    }
}
