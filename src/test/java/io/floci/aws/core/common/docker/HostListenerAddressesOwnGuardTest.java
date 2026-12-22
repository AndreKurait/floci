package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission.Verdict;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A guard of its own, as the EKS Pod Identity server's, in a container whose API listens on a wildcard as the Docker
 * images' does: it guards its listener's bridge-side addresses, and the shared guard every other listener is checked
 * against is left as it was, so a client through a port published to another listener is still admitted there.
 */
class HostListenerAddressesOwnGuardTest {

    private static final String OWN_ADDRESS = "172.20.0.5";

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final DockerNetworkSubnets subnets = new DockerNetworkSubnets();
    private HostListenerAddresses shared;

    @BeforeEach
    void setUp() {
        when(config.docker().hostOverride()).thenReturn(Optional.empty());
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
        when(bridge.resolve()).thenReturn(Optional.empty());
        shared = new HostListenerAddresses(config, () -> "0.0.0.0", detector, bridge, address -> true,
                () -> Map.of("floci-net", OWN_ADDRESS), List::of, subnets);
    }

    @Test
    void anOwnGuardChecksItsListenersAddressWhileTheSharedGuardStillAdmitsThere() throws Exception {
        HostListenerAddresses own = shared.ownGuard();
        own.guardBridgeSideIfBridge(OWN_ADDRESS);
        InetAddress local = InetAddress.getByName(OWN_ADDRESS);
        InetAddress lanClient = InetAddress.getByName("192.0.2.50");

        assertEquals(Verdict.ADMIT, shared.verdict(local, lanClient),
                "a client through a port published to another listener is still admitted by the shared guard");
        assertNotEquals(Verdict.ADMIT, own.verdict(local, lanClient),
                "the own guard checks a source on no Docker network known");
    }

    @Test
    void anOwnGuardAdmitsAPeerOnADockerNetworkAndThisHost() throws Exception {
        HostListenerAddresses own = shared.ownGuard();
        own.guardBridgeSideIfBridge(OWN_ADDRESS);
        subnets.register(List.of("10.42.0.0/16"));
        InetAddress local = InetAddress.getByName(OWN_ADDRESS);

        assertEquals(Verdict.ADMIT, own.verdict(local, InetAddress.getByName("10.42.0.7")), "a pod's node");
        assertEquals(Verdict.ADMIT, own.verdict(local, InetAddress.getLoopbackAddress()), "this host");
    }

    /** The shared guard itself keeps the images' rule: nothing is guarded in a container with a wildcard API. */
    @Test
    void theSharedGuardStillGuardsNothingThere() throws Exception {
        shared.guardBridgeSideIfBridge(OWN_ADDRESS);

        assertEquals(Verdict.ADMIT, shared.verdict(InetAddress.getByName(OWN_ADDRESS),
                InetAddress.getByName("192.0.2.50")));
    }
}
