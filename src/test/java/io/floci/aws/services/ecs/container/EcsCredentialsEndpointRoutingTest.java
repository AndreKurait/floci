package io.floci.aws.services.ecs.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EcsCredentialsEndpointRoutingTest {

    @Test
    void theEndpointIsRewrittenToTheProxyInTheNamespacesOutputHookOnly() {
        String script = EcsCredentialsEndpointRouting.commands("192.168.16.3");

        assertTrue(script.contains("target='192.168.16.3'"), script);
        assertTrue(script.contains("add chain ip floci_ecs_credentials output { type nat hook output priority dstnat; }"),
                script);
        assertTrue(script.contains("add rule ip floci_ecs_credentials output ip daddr 169.254.170.2"
                + " tcp dport 80 dnat to $target:80"), script);
        assertFalse(script.contains("prerouting") || script.contains("PREROUTING"), "only what the namespace sends");
        assertFalse(script.contains("iptables"), "no host or Docker-managed rules");
        assertFalse(script.contains("masquerade") || script.contains("snat"), "the source stays the task's own");
    }

    @Test
    void theSourceIsPinnedInSubnetSoNoPacketLeavesTheBridgeSubnet() {
        String script = EcsCredentialsEndpointRouting.commands("192.168.16.3");

        // Source selection precedes OUTPUT DNAT, so the route to the endpoint carries the task's in-subnet source.
        assertTrue(script.contains("ip -4 route get \"$target\""), script);
        assertTrue(script.contains("ip -4 route replace 169.254.170.2/32 dev \"$device\" scope link src \"$source\""),
                script);
        assertTrue(script.contains("grep -Fq \"inet $source/\""), "the source must be the device's own address");
    }

    /** In an instance's namespace no proxy holds the address, so it leads to the server where the instance reaches Floci. */
    @Test
    void onAnInstanceTheEndpointLeadsToFlocisCredentialsServer() {
        String byAddress = EcsCredentialsEndpointRouting.serverCommands("10.0.0.2", 4599);
        assertTrue(byAddress.contains("target='10.0.0.2'\n"), byAddress);
        assertTrue(byAddress.contains("ip daddr 169.254.170.2 tcp dport 80 dnat to $target:4599\n"), byAddress);

        String byName = EcsCredentialsEndpointRouting.serverCommands("host.docker.internal", 4599);
        assertTrue(byName.contains("target=$(getent ahostsv4 'host.docker.internal' |"), byName);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"10.0.0.2'; touch /tmp/escape; '", "-host", "$(id)", "::1"})
    void refusesAServerTheShellCouldReadAsMore(String host) {
        assertThrows(IllegalArgumentException.class, () -> EcsCredentialsEndpointRouting.serverCommands(host, 4599));
        assertThrows(IllegalArgumentException.class, () -> EcsCredentialsEndpointRouting.serverCommands("10.0.0.2", 0));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"proxy.example", "192.168.16.3; touch /tmp/escape", "127.0.0.1", "0.0.0.0",
            "169.254.170.2", "169.254.169.254", "224.0.0.1", "255.255.255.255", "::1", "fd00:ec2::254",
            "192.168.16.256"})
    void rejectsNonliteralOrNonunicastProxyAddresses(String address) {
        assertThrows(IllegalArgumentException.class, () -> EcsCredentialsEndpointRouting.commands(address));
    }
}
