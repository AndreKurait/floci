package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.core.common.docker.WorkloadVpcsTest.container;
import static io.floci.aws.core.common.docker.WorkloadVpcsTest.ip;
import static io.floci.aws.core.common.docker.WorkloadVpcsTest.joined;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** {@link HostListenerAddresses#forContainers}: a listener that only certain containers of Floci's own may call. */
@Timeout(30)
class ContainerListenerAudienceTest {

    private static final String FLOCI = "172.18.0.2";
    private static final String RELAY_ADDRESS = "172.18.0.7";
    private static final Map<String, String> RELAY_LABELS = Map.of("io.floci.service", "elbv2-node");

    /** The containers Docker lists; null while it does not answer. */
    private List<Container> running = new ArrayList<>(List.of(
            container("relay", Map.of("shared", RELAY_ADDRESS, "vpc", "10.0.1.20"), RELAY_LABELS),
            container("workload", Map.of("shared", "172.18.0.8", "vpc", "10.0.1.21"), RELAY_LABELS)));
    private final ConnectionAdmission admission = new HostListenerAddresses(
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), () -> "127.0.0.1", null, null, address -> true, Map::of,
            List::of, new DockerNetworkSubnets(), () -> {
                if (running == null) {
                    throw new IllegalStateException("daemon down");
                }
                return List.copyOf(running);
            }, Optional::empty, List.of(), RoutedVpcs.NONE).forContainers("relay"::equals);

    @Test
    void aRelayIsAdmittedFromEachOfItsAddresses() {
        assertEquals(Verdict.READ_DOCKER, admission.verdict(ip(FLOCI), ip(RELAY_ADDRESS)));
        assertTrue(admission.admits(ip(FLOCI), ip(RELAY_ADDRESS)));
        assertTrue(admission.admits(ip(FLOCI), ip("10.0.1.20")));
    }

    // Catches: a container taken for a relay by its labels, or for being on a relay's network, and this host itself.
    @Test
    void noOtherContainerNorThisHostIsAdmitted() {
        assertFalse(admission.admits(ip(FLOCI), ip("172.18.0.8")));
        assertFalse(admission.admits(ip(FLOCI), ip("172.18.0.1")));
        assertFalse(admission.admits(ip(FLOCI), ip("192.0.2.10")));
        assertEquals(Verdict.REFUSE, admission.verdict(ip("127.0.0.1"), ip("127.0.0.1")));
        assertFalse(admission.admits(ip("127.0.0.1"), ip("127.0.0.1")));
    }

    // Catches: the address of a relay that is gone remembered, and the container Docker gives it to next admitted.
    @Test
    void aContainerThatGetsARelaysAddressIsNotAdmitted() {
        assertTrue(admission.admits(ip(FLOCI), ip(RELAY_ADDRESS)));

        running.set(0, container("next", Map.of("shared", RELAY_ADDRESS), RELAY_LABELS));

        assertFalse(admission.admits(ip(FLOCI), ip(RELAY_ADDRESS)));
    }

    // Catches: a peer admitted for the relay where two networks with address spaces of their own hold its address.
    @Test
    void anAddressThatAnotherContainerHoldsAsWellIsNotAdmitted() {
        running.add(container("overlapping", Map.of("elsewhere", RELAY_ADDRESS), Map.of()));

        assertFalse(admission.admits(ip(FLOCI), ip(RELAY_ADDRESS)));
    }

    /** The helper that programs a relay's routes joins its network for a moment. */
    @Test
    void aRelayIsAdmittedWhileAnotherContainerSharesItsNetwork() {
        running.add(joined("helper", "relay", Map.of()));

        assertTrue(admission.admits(ip(FLOCI), ip(RELAY_ADDRESS)));
    }

    @Test
    void nothingIsAdmittedWhileDockerDoesNotAnswer() {
        running = null;

        assertFalse(admission.admits(ip(FLOCI), ip(RELAY_ADDRESS)));
    }
}
