package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityGroupNamespaceRunnerTest {
    private final DockerClient docker = mock(DockerClient.class);
    private final CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
    private final StartContainerCmd start = mock(StartContainerCmd.class);
    private final WaitContainerCmd wait = mock(WaitContainerCmd.class);
    private final RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
    private SecurityGroupFirewallManager manager;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:1");
        when(config.port()).thenReturn(4566);
        ContainerBuilder builder = mock(ContainerBuilder.class);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        String imageId = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(builder.resolveImage("example/network-helper:1")).thenReturn("mirror.invalid/example/network-helper:1");
        when(lifecycle.resolveImageForLaunch("mirror.invalid/example/network-helper:1", ImagePullPolicy.PREFER_CACHED, null))
                .thenReturn(new LaunchImage(imageId, null));
        manager = SecurityGroupDnsFixture.rawManager(docker, builder, lifecycle, config, mock(EmbeddedDnsServer.class));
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
            callback.onNext(new Frame(StreamType.STDOUT, "route output".getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        }).when(logs).exec(any());
    }

    @Test
    void successfulRunnerJoinsOnlyTheRequestedNamespaceAndIsRemoved() {
        doAnswer(call -> {
            WaitContainerResultCallback callback = call.getArgument(0);
            WaitResponse completed = mock(WaitResponse.class);
            when(completed.getStatusCode()).thenReturn(7);
            callback.onNext(completed);
            callback.onComplete();
            return callback;
        }).when(wait).exec(any());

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
}
