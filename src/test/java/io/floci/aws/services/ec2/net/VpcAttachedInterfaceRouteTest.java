package io.floci.aws.services.ec2.net;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An instance in 10.212.0.0/16 with an interface of a VPC in 172.31.0.0/16 attached, and a route table that ends in a drop. */
class VpcAttachedInterfaceRouteTest {

    private static String rules(List<VpcRoutingCommands.AttachedInterface> attached) {
        List<VpcRoutingCommands.LocalRoute> routes = List.of(
                new VpcRoutingCommands.LocalRoute(VpcRouteSelection.cidr("10.212.0.0/16"), true),
                new VpcRoutingCommands.LocalRoute(VpcRouteSelection.cidr("0.0.0.0/0"), false));
        return VpcRoutingCommands.endpointWithFrontends("10.212.1.10", "eth1", routes, List.of(), List.of(), List.of(),
                List.of(), false, null, List.of(), List.of(), null, List.of(), null, List.of(), attached,
                ClosedDevices.NONE, Map.of(), "");
    }

    @Test
    void anAttachedInterfacesOwnRangeLeavesByItsDeviceBeforeThePrimaryRoutesDropIt() {
        String rules = rules(List.of(new VpcRoutingCommands.AttachedInterface("eth3", List.of(
                new VpcRoutingCommands.LocalRoute(VpcRouteSelection.cidr("172.31.0.0/16"), true),
                new VpcRoutingCommands.LocalRoute(VpcRouteSelection.cidr("100.64.0.0/16"), true)))));

        for (String range : List.of("172.31.0.0/16", "100.64.0.0/16")) {
            String own = "add rule inet floci_vpc_routes egress oifname \"eth3\" ip daddr " + range + " counter accept";
            assertTrue(rules.contains(own), range);
            assertTrue(rules.indexOf(own) < rules.indexOf("egress ip daddr 0.0.0.0/0 counter drop"), range);
        }
    }

    @Test
    void anInstanceWithoutAnAttachedInterfaceHasThePrimaryRoutesAlone() {
        assertFalse(rules(List.of()).contains("oifname \"eth"));
    }
}
