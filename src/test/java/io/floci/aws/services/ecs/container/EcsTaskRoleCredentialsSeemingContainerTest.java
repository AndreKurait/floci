package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@code container} environment variable, a Flatpak terminal or host networking makes Floci seem to run in a
 * container. With its API on loopback the credentials server listens where it would natively.
 */
class EcsTaskRoleCredentialsSeemingContainerTest {

    @Test
    void seemingToRunInAContainerWithALoopbackApiIsNotEnoughToListenEverywhere() {
        ContainerDetector detector = mock(ContainerDetector.class);
        DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        List<String> resolved = new EcsTaskRoleCredentialsBindAddresses(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                () -> "127.0.0.1", detector, bridge, mock(CurrentContainerNetworkResolver.class), address -> false)
                .resolve();

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), resolved);
    }
}
