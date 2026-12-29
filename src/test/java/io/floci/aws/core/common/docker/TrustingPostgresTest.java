package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrustingPostgresTest {

    private static final TrustingPostgres.Database DATABASE = new TrustingPostgres.Database("shop", "d1",
            "000000000000", "us-east-1", "postgres:17-alpine", Optional.empty(), Optional.empty(), Optional.empty(),
            "owner", "app");

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final ContainerBuilder containers = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final TrustingPostgres postgres = new TrustingPostgres(containers, lifecycle, detector, config, networks);

    TrustingPostgresTest() {
        when(config.storage().mode()).thenReturn("memory");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(networks.network("shop", Optional.empty())).thenReturn("floci-aws-backend-shop");
        when(containers.newContainer("postgres:17-alpine")).thenReturn(spec);
        when(lifecycle.create(any())).thenReturn("c-1");
    }

    @Test
    void aDatabaseThatDoesNotStartLeavesNoContainer() {
        IllegalStateException failure = new IllegalStateException("no such network");
        when(lifecycle.startCreated(any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { })));

        verify(spec).withEnv(List.of("POSTGRES_USER=owner", "POSTGRES_DB=app", "POSTGRES_HOST_AUTH_METHOD=trust"));
        // What an earlier run of this Floci left goes by its name, this one by its ID.
        verify(lifecycle).removeIfFlociCreatedExistsStrict(eq("floci-aws-shop-d1"), eq(true), any());
        verify(lifecycle).removeIfExistsStrict("c-1", true);
    }

    @Test
    void theFailureToRemoveItDoesNotHideWhyItFailed() {
        IllegalStateException failure = new IllegalStateException("no such network");
        IllegalStateException removal = new IllegalStateException("in use");
        when(lifecycle.startCreated(any(), any())).thenAnswer(call -> {
            doThrow(removal).when(lifecycle).removeIfExistsStrict("c-1", true);
            throw failure;
        });

        assertSame(removal, assertThrows(IllegalStateException.class,
                () -> postgres.start(DATABASE, started -> { })).getSuppressed()[0]);
    }

    @Test
    void itsPortIsPublishedOnTheLoopbackAddressOnlyOrNotAtAll() {
        when(lifecycle.startCreated(any(), any())).thenThrow(new IllegalStateException("stop here"));

        assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { }));
        verify(spec).withLoopbackPortBinding(5432, 0);
        verify(spec, never()).withExposedPort(5432);

        when(detector.isRunningInContainer()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { }));
        verify(spec, times(1)).withLoopbackPortBinding(5432, 0);
        verify(spec).withExposedPort(5432);
    }

    @Test
    void itJoinsTheBackendNetworkOfItsServiceAsAMember() {
        when(lifecycle.startCreated(any(), any())).thenThrow(new IllegalStateException("stop here"));

        assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { }));

        verify(spec).withNetworkMode("floci-aws-backend-shop");
        verify(spec, never()).withDockerNetwork(any());
        verify(spec).withLabels(argThat(labels -> "shop".equals(labels.get(BackendNetworks.MEMBER_LABEL))));
    }

    @Test
    void theServicesOtherContainersReachItOnThatNetwork() throws SQLException {
        assertThrows(SQLException.class, () -> postgres.networkAddress(DATABASE));

        Container container = mock(Container.class);
        when(container.getId()).thenReturn("c-1");
        when(lifecycle.findByName("floci-aws-shop-d1")).thenReturn(Optional.of(container));
        when(lifecycle.resolveContainerNetworkIp("c-1", "floci-aws-backend-shop")).thenReturn("172.30.0.2");
        assertEquals("172.30.0.2", postgres.networkAddress(DATABASE));
    }
}
