package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3PostgRestTest {

    private static final String NAME = "floci-aws-amplifygen3-b1-data-api";

    private final Gen3Branch branch = new Gen3Branch("000000000000", "us-east-1", "shop", "preview", "dev", "arn", "b1",
            "dev", 0, Gen3Branch.READY, null, List.of(), null, null, null, null);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final ContainerBuilder containers = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final Gen3PostgRest postgRest = new Gen3PostgRest(containers, lifecycle, detector, networks,
            mock(SiteServerProxy.class), config);
    private final IllegalStateException failure = new IllegalStateException("no such network");

    @BeforeEach
    void failOnceItsContainerIsMade() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.services().amplifygen3().dataApiImage()).thenReturn("postgrest");
        when(config.services().amplify().dockerNetwork()).thenReturn(Optional.of("builds"));
        when(networks.network("amplifygen3")).thenReturn("floci-aws-backend-amplifygen3");
        when(containers.newContainer("postgrest")).thenReturn(spec);
        when(lifecycle.create(any())).thenReturn("c-1");
        when(lifecycle.startCreated(any(), any())).thenThrow(failure);
    }

    @Test
    void itIsOnTheNetworkOfTheDatabasesWhateverTheOneOfTheBuilds() {
        start();

        verify(spec).withNetworkMode("floci-aws-backend-amplifygen3");
        verify(spec, never()).withDockerNetwork(any());
        verify(spec).withLabels(argThat(labels -> "amplifygen3".equals(labels.get(BackendNetworks.MEMBER_LABEL))));
    }

    @Test
    void itsPortIsPublishedOnTheLoopbackAddressOnlyOrNotAtAll() {
        start();
        verify(spec).withLoopbackPortBinding(3000, 0);
        verify(spec, never()).withExposedPort(3000);

        when(detector.isRunningInContainer()).thenReturn(true);
        start();
        verify(spec, times(1)).withLoopbackPortBinding(3000, 0);
        verify(spec).withExposedPort(3000);
    }

    @Test
    void onlyWhatFlociCreatedUnderItsNameIsRemoved() {
        start();
        verify(lifecycle).removeIfFlociCreatedExistsStrict(eq(NAME), eq(true), any());
        verify(lifecycle).removeIfExistsStrict("c-1", true);

        postgRest.stop("b1");
        verify(lifecycle, times(2)).removeIfFlociCreatedExistsStrict(eq(NAME), eq(true), any());
        verify(lifecycle, never()).removeIfExistsStrict(NAME);
    }

    private void start() {
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> postgRest.start(branch, "172.30.0.2")));
    }
}
