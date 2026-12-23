package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager.Namespace;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What containers that run as processes of an EC2 instance join, and what the instance has for them. */
class Ec2InstanceNamespaceTest {

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final Ec2ContainerManager manager = new Ec2ContainerManager(mock(ContainerBuilder.class),
            mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
            mock(DockerHostResolver.class), docker, mock(PortAllocator.class),
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class),
            mock(RegionResolver.class), mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
            mock(ContainerReachableEndpoint.class));

    private static Instance instance(String containerId) {
        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setDockerContainerId(containerId);
        instance.setContainerBridgeIp("10.0.0.5");
        return instance;
    }

    private void container(String id, HostConfig hostConfig) {
        InspectContainerResponse inspected = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(inspected.getHostConfig()).thenReturn(hostConfig);
        when(docker.inspectContainerCmd(id).exec()).thenReturn(inspected);
    }

    @Test
    void theNamespaceIsItsNetworkHelpersWithTheResolverOfThat() {
        container("guest", HostConfig.newHostConfig().withNetworkMode("container:helper"));
        container("helper", HostConfig.newHostConfig().withNetworkMode("vpc").withDns("10.0.0.2"));

        assertEquals(Optional.of(new Namespace("helper", "10.0.0.5", null, "10.0.0.2")),
                manager.networkNamespaceOf(instance("guest")));
    }

    @Test
    void anInstanceWithoutAHelperHoldsItsNamespaceItself() {
        container("guest", HostConfig.newHostConfig().withNetworkMode("bridge"));

        assertEquals(Optional.of(new Namespace("guest", "10.0.0.5", null, null)), manager.networkNamespaceOf(instance("guest")));
        assertEquals(Optional.empty(), manager.networkNamespaceOf(instance(null)));
    }

    @Test
    void aFileIsProvidedInTheGuestUnlessItHasOne() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, "guest", 0L, "", "");

        manager.provideGuestFile(instance("guest"), "/etc/app/app.config", "A=1\n");
        manager.provideGuestFile(instance(null), "/etc/app/app.config", "A=1\n");

        assertEquals(List.of(List.of("sh", "-c",
                "[ -s \"$1\" ] || { mkdir -p \"${1%/*}\" && printf '%s' \"$2\" > \"$1\"; }", "sh",
                "/etc/app/app.config", "A=1\n")), commands);
        verify(docker, never()).execCreateCmd(null);
    }
}
