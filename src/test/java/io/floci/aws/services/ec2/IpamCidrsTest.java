package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IpamCidrsTest {

    @Test
    void theFirstFreeBlockPassesWhatIsTaken() {
        assertEquals("10.0.0.0/24", IpamCidrs.firstFreeBlock(List.of("10.0.0.0/16"), List.of(), 24));
        assertEquals("10.0.2.0/24", IpamCidrs.firstFreeBlock(List.of("10.0.0.0/16"),
                List.of("10.0.0.0/24", "10.0.1.128/25"), 24));
        assertEquals("10.1.0.0/17", IpamCidrs.firstFreeBlock(List.of("10.0.0.0/16", "10.1.0.0/16"),
                List.of("10.0.0.0/28", "10.0.128.0/28"), 17));
        assertEquals("2001:db8:0:100::/56", IpamCidrs.firstFreeBlock(List.of("2001:db8::/52"),
                List.of("2001:db8::/60"), 56));
        assertEquals("2001:db8:ffff:ff00::/56", IpamCidrs.firstFreeBlock(List.of("2001:db8:ffff:ff00::/56"),
                List.of("10.0.0.0/8"), 56));
    }

    @Test
    void aBlockLargerThanTheSpaceOrASpaceThatIsFullHasNone() {
        assertNull(IpamCidrs.firstFreeBlock(List.of("10.0.0.0/16"), List.of(), 15));
        assertNull(IpamCidrs.firstFreeBlock(List.of("255.255.255.0/24"), List.of("255.255.255.0/25",
                "255.255.255.128/25"), 26));
        assertNull(IpamCidrs.firstFreeBlock(List.of("ffff:ffff:ffff:ff00::/56"),
                List.of("ffff:ffff:ffff:ff00::/56"), 60));
    }

    @Test
    void blocksOfTheTwoFamiliesHaveNothingInCommon() {
        assertTrue(IpamCidrs.contains("::/0", "2001:db8::/32"));
        assertFalse(IpamCidrs.contains("::/0", "10.0.0.0/8"));
        assertFalse(IpamCidrs.overlaps("0.0.0.0/0", "::/0"));
        assertTrue(IpamCidrs.overlaps("2001:db8::/32", "2001:db8:1::/48"));
    }

    @ParameterizedTest
    @CsvSource({"10.0.0.0/8, ipv6", "2001:db8::/32, ipv4", "10.1/16, ipv4", "10.0.0.0/33, ipv4", "::/129, ipv6",
            "::ffff:10.0.0.0/104, ipv6", "nothing, ipv4", ", ipv6"})
    void whatIsNoBlockOfTheFamilyIsRefused(String cidr, String family) {
        assertEquals("InvalidParameterValue",
                assertThrows(AwsException.class, () -> IpamCidrs.require(cidr, family)).getErrorCode());
    }
}
