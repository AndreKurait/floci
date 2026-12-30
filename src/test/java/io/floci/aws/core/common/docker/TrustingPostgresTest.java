package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrustingPostgresTest {

    private static final TrustingPostgres.Database DATABASE = new TrustingPostgres.Database("shop", "d1",
            "000000000000", "us-east-1", "postgres:17-alpine", Optional.empty(), Optional.empty(), Optional.empty(),
            "owner", "app");
    private static final TrustingPostgres.Database COPY = new TrustingPostgres.Database("shop", "d2",
            "000000000000", "us-east-1", "postgres:17-alpine", Optional.empty(), Optional.empty(), Optional.empty(),
            "owner", "app");

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final ContainerBuilder containers = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final DockerClient docker = mock(DockerClient.class, Answers.RETURNS_DEEP_STUBS);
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

    @Test
    void aCopyStartsOnTheFilesThatPostgresCopiesInTheOther() throws IOException {
        List<List<String>> commands = running(0);
        List<String> copied = new ArrayList<>();
        when(docker.copyArchiveFromContainerCmd("source", "/tmp/floci-copy-d2/.").exec())
                .thenReturn(new ByteArrayInputStream("files".getBytes(UTF_8)));
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(docker.copyArchiveToContainerCmd("c-1")).thenReturn(copy);
        when(copy.withTarInputStream(any())).thenAnswer(sent -> {
            copied.add(new String(sent.<InputStream>getArgument(0).readAllBytes(), UTF_8));
            return copy;
        });
        when(lifecycle.startCreated(any(), any())).thenThrow(new IllegalStateException("stop here"));

        assertThrows(IllegalStateException.class, () -> postgres.startCopy(DATABASE, COPY, started -> { }));

        assertEquals(List.of(List.of("pg_basebackup", "-U", "owner", "-D", "/tmp/floci-copy-d2", "-c", "fast"),
                List.of("rm", "-rf", "/tmp/floci-copy-d2")), commands);
        assertEquals(List.of("files"), copied);
        InOrder order = inOrder(copy, lifecycle);
        order.verify(copy).withRemotePath("/var/lib/postgresql/data");
        order.verify(copy).exec();
        order.verify(lifecycle).startCreated(eq("c-1"), any());
        order.verify(lifecycle).removeIfExistsStrict("c-1", true);
    }

    @Test
    void aCopyThatPostgresDoesNotMakeStartsNothing() {
        List<List<String>> commands = running(1);

        assertEquals("The database could not be copied: no space", assertThrows(SQLException.class,
                () -> postgres.startCopy(DATABASE, COPY, started -> { })).getMessage());

        verify(lifecycle, never()).create(any());
        assertEquals(List.of("rm", "-rf", "/tmp/floci-copy-d2"), commands.getLast());
    }

    private List<List<String>> running(long exitCode) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn("source");
        when(lifecycle.findByName("floci-aws-shop-d1")).thenReturn(Optional.of(container));
        when(lifecycle.getDockerClient()).thenReturn(docker);
        return ContainerExecStubs.completeEveryExec(docker, "source", exitCode, "", "no space");
    }
}
