package io.floci.aws.services.ec2.net;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpcLocalIpv6RouteTest {

    private static String script(List<String> localIpv6Routes) {
        return VpcRoutingCommands.endpointWithFrontends("10.0.16.12", "eth1", List.of(), List.of(), List.of(),
                List.of(), List.of(), false, null, List.of(), List.of(), null, List.of(), null, localIpv6Routes);
    }

    // Catches: a guest with guest IPv6 unable to reach another member of its VPC on the VPC's IPv6 block, because
    // the route chain admitted only IPv4 local routes and dropped the neighbor solicitation and the connection
    // (OpenSearch cross-cluster replication to [ipv6]:9300 in the same subnet never connected).
    @Test
    void theVpcLocalRouteCarriesItsIpv6BlockAndNeighborDiscoveryOnTheVpcInterface() {
        String rules = script(List.of("2600:1f18:0:a600::/56"));

        assertTrue(rules.contains("add rule inet floci_vpc_routes egress oifname \"eth1\" ip6 hoplimit 255"
                + " icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } counter accept"));
        assertTrue(rules.contains("add rule inet floci_vpc_routes egress oifname \"eth1\""
                + " ip6 daddr 2600:1f18:0:a600::/56 counter accept"));
        assertTrue(rules.indexOf("ip6 daddr 2600:1f18:0:a600::/56 counter accept")
                < rules.indexOf("add rule inet floci_vpc_routes egress counter drop"));
    }

    // Catches: IPv6 egress opened for an IPv4-only VPC, or on another interface.
    @Test
    void anIpv4OnlyVpcKeepsIpv6Closed() {
        String rules = script(List.of());

        assertFalse(rules.contains("ip6 daddr"));
        assertFalse(rules.contains("nd-neighbor-solicit"));
        assertTrue(rules.contains("add rule inet floci_vpc_routes egress counter drop"));
    }
}
