package io.floci.aws.services.ec2.net;

import io.floci.aws.services.ec2.SecurityGroupNftCompiler.ControlListener;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpcControlListenerRoutingTest {
    @Test
    void onlyRepliesToTheDeclaredControllerListenerBypassVpcRoutes() {
        String script = VpcRoutingCommands.endpoint("10.0.1.10", "eth1", List.of(), List.of(), List.of(), List.of(),
                List.of(), false, null, List.of(), List.of(new ControlListener("172.18.0.2", 1080)));

        assertTrue(script.contains("egress ip daddr 172.18.0.2 tcp sport 1080 ct direction reply"
                + " ct original ip saddr 172.18.0.2 ct original proto-dst 1080 counter accept"));
        assertFalse(script.contains("daddr 172.18.0.2 counter accept"));
        assertFalse(script.contains("ct state established,related counter accept"));
        assertTrue(script.contains("add rule inet floci_vpc_routes egress counter drop"));
    }

    @Test
    void theControllerReachesItsListenerInAnInstanceWithoutARouteToTheInternet() {
        String script = VpcRoutingCommands.endpointWithFrontends("10.0.1.10", "eth1", List.of(), List.of(), List.of(),
                List.of(), List.of(), false, null, List.of(), List.of(new ControlListener("172.18.0.2", 1080)), null,
                List.of(), new VpcPublicInstanceIngress("172.18.0.3", "10.0.1.10", List.of("eth0"), List.of()));

        assertEquals(List.of("ingress ip saddr 172.18.0.2 tcp dport 1080 counter accept",
                "egress ip daddr 172.18.0.2 tcp sport 1080 ct direction reply ct original ip saddr 172.18.0.2"
                        + " ct original proto-dst 1080 counter accept",
                "ingress iifname \"eth0\" ip daddr 10.0.1.10 ct direction original ct status dnat"
                        + " ct original ip daddr 172.18.0.3 counter drop",
                "egress oifname \"eth0\" ip saddr 10.0.1.10 ct direction reply ct status dnat"
                        + " ct original ip daddr 172.18.0.3 counter drop"),
                script.lines().filter(line -> line.contains("172.18.0.")).limit(4)
                        .map(line -> line.replace("add rule inet floci_vpc_routes ", "")).toList());
    }

    @Test
    void ordinaryEndpointHasNoControllerException() {
        String script = VpcRoutingCommands.endpoint("10.0.1.10", "eth1", List.of(), List.of(), List.of(), List.of(),
                List.of(), false, null, List.of());

        assertFalse(script.contains("ct direction reply"));
        assertTrue(script.contains("add rule inet floci_vpc_routes egress counter drop"));
    }
}
