package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.WaitResponse;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LaunchImage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityGroupNamespaceRunnerTest {
    private final DockerClient docker = mock(DockerClient.class);
    private final CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
    private final StartContainerCmd start = mock(StartContainerCmd.class);
    private final WaitContainerCmd wait = mock(WaitContainerCmd.class);
    private final RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
    private final ContainerBuilder builder = mock(ContainerBuilder.class);
    private final EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
    private String output = "route output";
    private SecurityGroupFirewallManager manager;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:1");
        when(config.port()).thenReturn(4566);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        String imageId = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(builder.resolveImage("example/network-helper:1")).thenReturn("mirror.invalid/example/network-helper:1");
        when(lifecycle.resolveImageForLaunch("mirror.invalid/example/network-helper:1", ImagePullPolicy.PREFER_CACHED, null))
                .thenReturn(new LaunchImage(imageId, null));
        manager = SecurityGroupDnsFixture.rawManager(docker, builder, lifecycle, config, dns);
        when(docker.createContainerCmd(imageId)).thenReturn(create);
        CreateContainerResponse created = new CreateContainerResponse();
        created.setId("runner-1");
        when(create.exec()).thenReturn(created);
        when(docker.startContainerCmd("runner-1")).thenReturn(start);
        when(docker.waitContainerCmd("runner-1")).thenReturn(wait);
        when(docker.removeContainerCmd("runner-1")).thenReturn(remove);
        LogContainerCmd logs = mock(LogContainerCmd.class, RETURNS_SELF);
        when(docker.logContainerCmd("runner-1")).thenReturn(logs);
        doAnswer(call -> {
            ResultCallback<Frame> callback = call.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        }).when(logs).exec(any());
    }

    @Test
    void successfulRunnerJoinsOnlyTheRequestedNamespaceAndIsRemoved() {
        exits(7);

        ContainerExec.Result result = manager.runInNamespace("guest-1", "ip route show", 5);

        assertEquals(7, result.exitCode());
        assertEquals("route output", result.stdout());
        assertFalse(result.timedOut());
        ArgumentCaptor<HostConfig> host = ArgumentCaptor.forClass(HostConfig.class);
        verify(create).withHostConfig(host.capture());
        assertEquals("container:guest-1", host.getValue().getNetworkMode());
        assertArrayEquals(new Capability[]{Capability.NET_ADMIN}, host.getValue().getCapAdd());
        assertTrue(host.getValue().getPortBindings() == null || host.getValue().getPortBindings().getBindings().isEmpty());
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(create).withLabels(labels.capture());
        assertEquals("4566", labels.getValue().get(ContainerStorageHelper.OWNER_LABEL));
        verify(remove).withForce(true);
        verify(remove).exec();
    }

    @Test
    void timedOutRunnerReturnsCapturedOutputAndIsRemoved() {
        doAnswer(call -> {
            WaitContainerResultCallback callback = call.getArgument(0);
            callback.onError(new DockerClientException("wait timed out"));
            return callback;
        }).when(wait).exec(any());

        ContainerExec.Result result = manager.runInNamespace("guest-1", "sleep 60", 1);

        assertTrue(result.timedOut());
        assertEquals(-1, result.exitCode());
        assertEquals("route output", result.stdout());
        verify(remove).withForce(true);
        verify(remove).exec();
    }

    @Test
    void startFailurePropagatesAndStillRemovesTheRunner() {
        DockerClientException failure = new DockerClientException("start rejected");
        doThrow(failure).when(start).exec();

        assertSame(failure, assertThrows(DockerClientException.class,
                () -> manager.runInNamespace("guest-1", "ip route show", 5)));

        verify(remove).withForce(true);
        verify(remove).exec();
    }

    /**
     * Root in the container can write its hosts file and resolver file, so neither decides: the lookup runs outside
     * its namespace, with the entries Docker holds for the name.
     */
    @Test
    void aHostNameIsLookedUpOutsideTheContainerWithTheEntriesDockerGaveIt() {
        given("host.docker.internal:host-gateway", "other.test:192.0.2.9");
        when(builder.resolveDockerNetwork(any())).thenReturn(Optional.of("floci-net"));
        when(dns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
        output = "172.17.0.1      STREAM host.docker.internal\n172.17.0.1      DGRAM\n172.17.0.1      RAW\n";
        exits(0);

        assertEquals(List.of("172.17.0.1"), manager.addressesOf("host.docker.internal", "guest-1", null));

        ArgumentCaptor<HostConfig> host = ArgumentCaptor.forClass(HostConfig.class);
        verify(create).withHostConfig(host.capture());
        assertEquals("floci-net", host.getValue().getNetworkMode());
        assertArrayEquals(new String[]{"host.docker.internal:host-gateway"}, host.getValue().getExtraHosts());
        assertArrayEquals(new String[]{"172.18.0.2"}, host.getValue().getDns());
        assertArrayEquals(new Capability[]{Capability.ALL}, host.getValue().getCapDrop());
        assertNull(host.getValue().getCapAdd());
        verify(create).withEntrypoint("getent");
        verify(create).withCmd(List.of("ahostsv4", "host.docker.internal"));
        verify(remove).exec();
    }

    @Test
    void anAddressAndANameOfFlocisOwnResolverNeedNoLookup() {
        given();
        when(dns.emulatorAddress("localhost.floci.io", null)).thenReturn(Optional.of("172.18.0.2"));

        assertEquals(List.of("10.0.0.2"), manager.addressesOf("10.0.0.2", "guest-1", null));
        assertEquals(List.of("172.18.0.2"), manager.addressesOf("localhost.floci.io", "guest-1", null));
        assertEquals(List.of(), manager.addressesOf("", "guest-1", null));
        assertEquals(List.of(), manager.addressesOf("-floci; reboot", "guest-1", null));

        verify(docker, never()).createContainerCmd(anyString());
    }

    @Test
    void anEntryDockerGaveTheContainerGoesBeforeFlocisResolver() {
        given("localhost.floci.io:192.0.2.9");
        when(dns.emulatorAddress("localhost.floci.io", null)).thenReturn(Optional.of("172.18.0.2"));
        output = "192.0.2.9 STREAM localhost.floci.io";
        exits(0);

        assertEquals(List.of("192.0.2.9"), manager.addressesOf("localhost.floci.io", "guest-1", null));
    }

    @Test
    void anAddressFoundStandsForAWhileAndANameNotFoundIsAskedForAgain() {
        given();
        AtomicLong now = new AtomicLong(1);
        manager.lookupClock = now::get;
        output = "";
        exits(2);
        assertEquals(List.of(), manager.addressesOf("floci", "guest-1", null));
        output = "172.18.0.2 STREAM floci";
        exits(0);
        assertEquals(List.of("172.18.0.2"), manager.addressesOf("floci", "guest-1", null));

        output = "172.18.0.7 STREAM floci";
        now.addAndGet(TimeUnit.MINUTES.toNanos(4));
        assertEquals(List.of("172.18.0.2"), manager.addressesOf("floci", "guest-1", null));
        verify(create, times(2)).exec();
        now.addAndGet(TimeUnit.MINUTES.toNanos(1));
        assertEquals(List.of("172.18.0.7"), manager.addressesOf("floci", "guest-1", null));
    }

    /** Taken for a name without an address, a failed lookup would leave Floci's address unguarded. */
    @Test
    void aLookupThatFailsIsNotANameWithoutAnAddress() {
        given();
        output = "";
        exits(0);
        assertThrows(IllegalStateException.class, () -> manager.addressesOf("floci", "guest-1", null));
        exits(127);
        assertThrows(IllegalStateException.class, () -> manager.addressesOf("floci", "guest-1", null));
        doAnswer(call -> {
            WaitContainerResultCallback callback = call.getArgument(0);
            callback.onError(new DockerClientException("wait timed out"));
            return callback;
        }).when(wait).exec(any());
        assertThrows(IllegalStateException.class, () -> manager.addressesOf("floci", "guest-1", null));
    }

    /** Docker holds {@code extraHosts} for the hosts file of the container the names are looked up for. */
    private void given(String... extraHosts) {
        InspectContainerResponse guest = mock(InspectContainerResponse.class);
        when(guest.getHostConfig()).thenReturn(HostConfig.newHostConfig().withExtraHosts(extraHosts));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(guest);
        when(docker.inspectContainerCmd("guest-1")).thenReturn(inspect);
    }

    private void exits(int status) {
        doAnswer(call -> {
            WaitContainerResultCallback callback = call.getArgument(0);
            WaitResponse completed = mock(WaitResponse.class);
            when(completed.getStatusCode()).thenReturn(status);
            callback.onNext(completed);
            callback.onComplete();
            return callback;
        }).when(wait).exec(any());
    }
}
