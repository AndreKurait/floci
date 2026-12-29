package io.floci.aws.testing;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class Ec2Ipv6FixturesTest {

    @ParameterizedTest
    @CsvSource({
            "2600:1f18:7635:ab00::/56, 1, 2600:1f18:7635:ab01::/64",
            "2600:1f18:7635:ff00::/56, 255, 2600:1f18:7635:ffff::/64",
            "2600:1f18:7635::/56, 3, 2600:1f18:7635:3::/64",
            "2600:1f18:0:a600::/56, 2, 2600:1f18:0:a602::/64"})
    void aSubnetBlockHasItsNumberInTheFourthGroup(String vpcCidr, int number, String expected) {
        assertEquals(expected, Ec2Ipv6Fixtures.subnetBlock(vpcCidr, number));
    }
}
