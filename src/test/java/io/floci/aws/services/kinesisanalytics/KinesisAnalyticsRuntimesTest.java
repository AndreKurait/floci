package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KinesisAnalyticsRuntimesTest {

    @Test
    void imageForMapsRuntimeToFlinkTag() {
        assertPinnedTag("apache/flink:1.18", KinesisAnalyticsRuntimes.imageFor("FLINK-1_18"));
        assertPinnedTag("apache/flink:1.19", KinesisAnalyticsRuntimes.imageFor("FLINK-1_19"));
        assertPinnedTag("apache/flink:1.20", KinesisAnalyticsRuntimes.imageFor("FLINK-1_20"));
        // Flink 2.x line
        assertPinnedTag("apache/flink:2.0", KinesisAnalyticsRuntimes.imageFor("FLINK-2_0"));
        assertPinnedTag("apache/flink:2.2", KinesisAnalyticsRuntimes.imageFor("FLINK-2_2"));
        assertPinnedTag("apache/flink:2.3", KinesisAnalyticsRuntimes.imageFor("FLINK-2_3"));
    }

    @Test
    void everyRuntimeImageIsPinnedByTagAndDigest() {
        for (String runtime : KinesisAnalyticsRuntimes.supportedRuntimes()) {
            String image = KinesisAnalyticsRuntimes.imageFor(runtime);
            assertTrue(image.matches("apache/flink:[0-9.]+@sha256:[0-9a-f]{64}"), runtime + " -> " + image);
        }
    }

    private static void assertPinnedTag(String tagReference, String image) {
        String prefix = tagReference + "@sha256:";
        assertTrue(image.startsWith(prefix) && image.length() == prefix.length() + 64,
                "expected " + tagReference + " pinned by a sha256 digest, got " + image);
    }

    @Test
    void imageForFallsBackToDefaultWhenBlank() {
        assertEquals(KinesisAnalyticsRuntimes.imageFor(KinesisAnalyticsRuntimes.DEFAULT_RUNTIME),
                KinesisAnalyticsRuntimes.imageFor(null));
        assertEquals(KinesisAnalyticsRuntimes.imageFor(KinesisAnalyticsRuntimes.DEFAULT_RUNTIME),
                KinesisAnalyticsRuntimes.imageFor("  "));
    }

    @Test
    void imageForRejectsUnsupportedRuntime() {
        // SQL / ZEPPELIN studio runtimes and bogus values have no plain Flink image.
        assertThrows(AwsException.class, () -> KinesisAnalyticsRuntimes.imageFor("SQL-1_0"));
        assertThrows(AwsException.class, () -> KinesisAnalyticsRuntimes.imageFor("FLINK-9_9"));
        // AWS does not offer 1.16 / 1.17, so Floci rejects them too.
        assertThrows(AwsException.class, () -> KinesisAnalyticsRuntimes.imageFor("FLINK-1_16"));
        assertThrows(AwsException.class, () -> KinesisAnalyticsRuntimes.imageFor("FLINK-1_17"));
    }

    @Test
    void validateAllowsSupportedAndBlankButRejectsUnknown() {
        KinesisAnalyticsRuntimes.validate("FLINK-1_20");
        KinesisAnalyticsRuntimes.validate(null);
        assertThrows(AwsException.class, () -> KinesisAnalyticsRuntimes.validate("ZEPPELIN-FLINK-3_0"));
    }

    @Test
    void resolveImageHonoursOperatorOverride() {
        // A configured override wins regardless of the requested runtime.
        assertEquals("registry.example.com/flink:pinned",
                KinesisAnalyticsRuntimes.resolveImage(
                        Optional.of("registry.example.com/flink:pinned"), "FLINK-1_18"));
        // Blank/absent override falls back to the runtime map.
        assertPinnedTag("apache/flink:1.19",
                KinesisAnalyticsRuntimes.resolveImage(Optional.empty(), "FLINK-1_19"));
        assertPinnedTag("apache/flink:1.19",
                KinesisAnalyticsRuntimes.resolveImage(Optional.of("  "), "FLINK-1_19"));
    }

    @Test
    void supportedRuntimesListsFlinkVersions() {
        assertTrue(KinesisAnalyticsRuntimes.supportedRuntimes().contains("FLINK-1_18"));
    }
}
