package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XRayTraceIdsTest {

    @Test
    void traceIdHasTheRootShapeAndEmbedsTheEpochSeconds() {
        String id = XRayTraceIds.traceId(0x6af70000L);

        assertTrue(id.matches("1-6af70000-[0-9a-f]{24}"), id);
    }

    @Test
    void traceIdPadsSmallEpochSecondsToEightDigits() {
        assertTrue(XRayTraceIds.traceId(255).startsWith("1-000000ff-"));
    }

    @Test
    void traceIdsDiffer() {
        assertNotEquals(XRayTraceIds.traceId(1), XRayTraceIds.traceId(1));
    }

    @Test
    void segmentIdIsSixteenLowercaseHexDigitsAndNeverAllZeros() {
        for (int i = 0; i < 1000; i++) {
            String id = XRayTraceIds.segmentId();
            assertEquals(16, id.length());
            assertTrue(id.matches("[0-9a-f]{16}"), id);
            assertNotEquals("0000000000000000", id);
        }
    }

    @Test
    void parseReadsRootParentAndSampled() {
        XRayTraceIds.Header header = XRayTraceIds.parse(
                "Root=1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b;Parent=53995c3f42cd8ad8;Sampled=1");

        assertEquals("1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b", header.root());
        assertEquals("53995c3f42cd8ad8", header.parent());
        assertEquals("1", header.sampled());
    }

    @Test
    void parseLeavesOutWhatIsMissingOrMalformed() {
        XRayTraceIds.Header header = XRayTraceIds.parse("Root=not-a-root; Parent=12; Sampled=?; Self=1");

        assertNull(header.root());
        assertNull(header.parent());
        assertNull(header.sampled());
        assertNull(XRayTraceIds.parse(null).root());
        assertNull(XRayTraceIds.parse("").parent());
    }

    @Test
    void parseKeepsTheFirstOfARepeatedField() {
        XRayTraceIds.Header header = XRayTraceIds.parse("Sampled=0;Sampled=1");

        assertEquals("0", header.sampled());
    }

    @Test
    void formatOmitsTheFieldsThatAreNull() {
        assertEquals("Root=1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b",
                XRayTraceIds.format("1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b", null, null));
        assertEquals("Root=1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b;Parent=53995c3f42cd8ad8;Sampled=1",
                XRayTraceIds.format("1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b", "53995c3f42cd8ad8", "1"));
    }
}
