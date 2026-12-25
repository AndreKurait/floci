package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.ReservedSubnetAddresses.Hosts;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.SubnetCidrReservation;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReservedSubnetAddressesTest {

    private static final BigInteger NETWORK = BigInteger.valueOf(0x20010db8L).shiftLeft(96);

    @Test
    void theReservedRangesMoveWithTheRangeTheAddressesComeFrom() {
        Subnet subnet = subnet("prefix 10.0.1.16/28", "explicit 10.0.1.64/30", "explicit 2001:db8::/80");
        Predicate<String> declared = ReservedSubnetAddresses.reservedIpv4(subnet, Optional.empty());
        assertTrue(declared.test("10.0.1.16"));
        assertTrue(declared.test("10.0.1.31"));
        assertTrue(declared.test("10.0.1.67"));
        assertFalse(declared.test("10.0.1.15"));
        assertFalse(declared.test("10.0.1.68"));
        Predicate<String> moved = ReservedSubnetAddresses.reservedIpv4(subnet, Optional.of("172.30.5.0/24"));
        assertTrue(moved.test("172.30.5.16"));
        assertFalse(moved.test("172.30.5.68"));
        assertFalse(moved.test("10.0.1.16"));
        assertEquals(List.of("172.30.5.64", "172.30.5.65", "172.30.5.66", "172.30.5.67"),
                ReservedSubnetAddresses.explicitIpv4(subnet, Optional.of("172.30.5.0/24")));
    }

    @Test
    void anAddressInUseInARangeForPrefixesCountsOnce() {
        long network = Ipv4Cidrs.addressValue("10.0.1.0");
        Subnet subnet = subnet("prefix 10.0.1.0/28", "explicit 10.0.1.64/28");
        assertEquals(12 + 2, ReservedSubnetAddresses.unavailableIpv4(subnet, network + 4, network + 254,
                Set.of(network + 5, network + 65, network + 100, network + 1)));
    }

    @Test
    void theOpenHostsOfAnIpv6BlockAreThoseBetweenTheReservedRanges() {
        Hosts assignable = new Hosts(BigInteger.valueOf(4), BigInteger.valueOf(254));
        assertEquals(List.of(assignable), ReservedSubnetAddresses.openIpv6(subnet("prefix 10.0.1.16/28"), NETWORK,
                assignable, List.of()));
        Subnet subnet = subnet("prefix 2001:db8::40/124", "explicit 2001:db8::/125", "explicit 2001:db8::50/124",
                "explicit 2001:db8::f0/124", "prefix 2001:db9::/64");
        List<Hosts> open = ReservedSubnetAddresses.openIpv6(subnet, NETWORK, assignable, List.of());
        assertEquals(List.of(new Hosts(BigInteger.valueOf(8), BigInteger.valueOf(0x3f)),
                new Hosts(BigInteger.valueOf(0x60), BigInteger.valueOf(0xef))), open);
        assertEquals(BigInteger.valueOf(8), ReservedSubnetAddresses.hostAt(open, BigInteger.ZERO));
        assertEquals(BigInteger.valueOf(0x3f), ReservedSubnetAddresses.hostAt(open, BigInteger.valueOf(0x37)));
        assertEquals(BigInteger.valueOf(0x60), ReservedSubnetAddresses.hostAt(open, BigInteger.valueOf(0x38)));
        assertEquals(List.of(), ReservedSubnetAddresses.openIpv6(subnet("explicit 2001:db8::/64"), NETWORK,
                assignable, List.of()));
        assertEquals(List.of(new Hosts(BigInteger.valueOf(8), BigInteger.valueOf(0x1f))), ReservedSubnetAddresses
                .openIpv6(subnet, NETWORK, assignable, List.of("2001:db8::20/123", "2001:db8::60/123",
                        "2001:db8::80/121")));
    }

    /** Each reservation as its type and its range. */
    private static Subnet subnet(String... reservations) {
        Subnet subnet = new Subnet();
        subnet.setCidrBlock("10.0.1.0/24");
        List<SubnetCidrReservation> all = new ArrayList<>();
        for (String reservation : reservations) {
            String[] parts = reservation.split(" ");
            all.add(new SubnetCidrReservation("scr-" + all.size(), "subnet-1", parts[1], parts[0], null, "1"));
        }
        subnet.setCidrReservations(all);
        return subnet;
    }
}
