package io.floci.aws.services.route53;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class DnssecRecordsTest {

    /** The key of RFC 6605, section 6.1. */
    private static final String KEY =
            "GojIhhXUN/u4v54ZQqGSnyhWJwaubCvTmeexv7bR6edbkrSqQpF64cYbcB7wNcP+e+MAnLr+Wi9xMWyQLc8NAA==";

    @Test
    void theRecordsAreThoseTheRfcGivesForItsKey() {
        DnssecRecords records = DnssecRecords.of("example.net.", KEY);
        assertEquals("257 3 13 " + KEY, records.dnskey());
        assertEquals("55648 13 2 B4C8C1FE2E7477127B27115656AD6256F424625BF5C1E2770CE6D6E37DF61D17", records.ds());
    }

    @Test
    void theDigestIsOfTheNameAsDnsSendsIt() {
        assertEquals(DnssecRecords.of("example.net.", KEY), DnssecRecords.of("EXAMPLE.NET", KEY));
        assertEquals(DnssecRecords.of("a.example.net.", KEY), DnssecRecords.of("\\101.example.net.", KEY));
        assertNotEquals(DnssecRecords.of("a.b.example.net.", KEY).digest(),
                DnssecRecords.of("a\\056b.example.net.", KEY).digest());
    }
}
