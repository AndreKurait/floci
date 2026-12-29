package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2Service.RunningInstance;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which instances are checked, and which of them may be ended for it: only a running one whose container is paused. */
class Ec2StatusCheckNowTest {

    private static final String REGION = "us-east-1";
    private static final String CONTAINER = "container-1";

    private final EmulatorConfig config = mockModeConfig();
    private final Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
    private final Ec2Service service = new Ec2Service(config, containers, mock(Ec2PortForwardManager.class),
            mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
            new InMemoryStorageFactory(ACCOUNT));
    private Instance instance;

    /** Launched in mock mode, then given a container that is paused. */
    @BeforeEach
    void launch() {
        instance = service.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null, null, List.of(),
                null, null).getInstances().getFirst();
        instance.setState(InstanceState.running());
        instance.setDockerContainerId(CONTAINER);
        when(config.services().ec2().mock()).thenReturn(false);
        when(containers.isPaused(CONTAINER)).thenReturn(true);
    }

    @Test
    void aRunningInstanceFailsWhileItsContainerIsPaused() {
        assertEquals(List.of(new RunningInstance(ACCOUNT, REGION, instance.getInstanceId(), CONTAINER)),
                service.runningInstances());
        assertTrue(service.failsStatusCheckNow(instance.getInstanceId()));

        when(containers.isPaused(CONTAINER)).thenReturn(false);
        assertFalse(service.failsStatusCheckNow(instance.getInstanceId()));
    }

    @ParameterizedTest
    @MethodSource("notRunning")
    void anInstanceThatIsNotRunningIsNeitherCheckedNorFails(InstanceState state) {
        instance.setState(state);
        assertEquals(List.of(), service.runningInstances());
        assertFalse(service.failsStatusCheckNow(instance.getInstanceId()));
    }

    static Stream<InstanceState> notRunning() {
        return Stream.of(InstanceState.pending(), InstanceState.stopping(), InstanceState.stopped(),
                InstanceState.shuttingDown(), InstanceState.terminated());
    }

    @Test
    void anInstanceWithoutAContainerAndAMockInstanceDoNotFail() {
        when(config.services().ec2().mock()).thenReturn(true);
        assertFalse(service.failsStatusCheckNow(instance.getInstanceId()));

        when(config.services().ec2().mock()).thenReturn(false);
        instance.setDockerContainerId(null);
        assertFalse(service.failsStatusCheckNow(instance.getInstanceId()));
        assertFalse(service.failsStatusCheckNow("i-unknown"));
    }
}
