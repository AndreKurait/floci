package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.FlociDockerHttpClient;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.DockerRemoval;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a relay runs, as a container runs it: a port that names its clients hands each on behind a preface, and the port
 * beside it hands on only what the client sent. Everything is on the loopback addresses of one container without a
 * network. It is of the network helper's image, which other tests build already and which has socat and a shell too.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class VpcAddressRelayPacketTest {

    @Test
    void aRelayNamesTheClientsOfThePortThatDoesAlone() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required to run a relay");
        List<List<String>> relay = relayCommand(new VpcAddressRelays.Forward(80, 4443, null, true),
                new VpcAddressRelays.Forward(81, 4444));
        URI host = URI.create(DefaultDockerClientConfig.createDefaultConfigBuilder().build().getDockerHost().toString());
        try (FlociDockerHttpClient transport = new FlociDockerHttpClient.Builder()
                .dockerHost(host).responseTimeout(Duration.ofSeconds(60)).build();
             DockerClient docker = DockerClientImpl.getInstance(DefaultDockerClientConfig.createDefaultConfigBuilder()
                     .withDockerHost(host.toString()).build(), transport)) {
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.docker().imagePullTimeoutSeconds()).thenReturn(300);
            String image = "floci/network-helper:local";
            LocallyBuiltHelperImage.ensureBuilt(docker, new ContainerBuilder(config, mock(DockerHostResolver.class),
                    mock(EmbeddedDnsServer.class)), image, image, "/docker/network-helper.Dockerfile");
            List<String> created = new ArrayList<>();
            try (DockerRemoval.Cleanup cleanup = DockerRemoval.ofContainers(docker, created)) {
                String container = docker.createContainerCmd(image).withName("relay-preface-" + UUID.randomUUID())
                        .withEntrypoint(relay.getFirst()).withCmd(relay.getLast())
                        .withHostConfig(HostConfig.newHostConfig().withNetworkMode("none"))
                        .exec().getId();
                created.add(container);
                docker.startContainerCmd(container).exec();
                for (int target : List.of(4443, 4444)) {
                    run(docker, container, "socat TCP-LISTEN:" + target + ",bind=127.0.0.1,fork,reuseaddr "
                            + "EXEC:'timeout 5 cat' >/tmp/target.log 2>&1 &");
                }
                run(docker, container, "for i in $(seq 1 50); do test \"$(ss -Hltn | wc -l)\" = 4 && exit 0; sleep 0.1; "
                        + "done; exit 1");

                String named = run(docker, container, request(80));
                assertTrue(named.matches("PROXY TCP4 127\\.0\\.0\\.3 127\\.0\\.0\\.2 [0-9]+ 80\r\nhello\n"), named);
                assertEquals("hello\n", run(docker, container, request(81)));
            }
        }
    }

    /** A client at 127.0.0.3 that sends a line to the relay at 127.0.0.2 and prints what comes back. */
    private static String request(int port) {
        return "printf 'hello\\n' | timeout 10 socat -t 5 - TCP:127.0.0.2:" + port + ",bind=127.0.0.3";
    }

    /** The entrypoint and the arguments of a relay of {@code forwards} to targets on 127.0.0.1. */
    private static List<List<String>> relayCommand(VpcAddressRelays.Forward... forwards) {
        Ec2Service ec2 = mock(Ec2Service.class);
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId("vpc-1");
        when(ec2.describeSubnets("us-east-1", List.of("subnet-1"), Map.of())).thenReturn(List.of(subnet));
        VpcRelayFixture fixture = new VpcRelayFixture(ec2);
        fixture.relays("test-endpoint", null).serve(new VpcAddressRelays.Relay("lb1", "000000000000", "us-east-1",
                "vpc-1", "subnet-1", List.of(forwards), "127.0.0.1", "load balancer lb1"), null);
        ArgumentCaptor<List<String>> entrypoint = ArgumentCaptor.captor();
        ArgumentCaptor<List<String>> command = ArgumentCaptor.captor();
        verify(fixture.builder).withEntrypoint(entrypoint.capture());
        verify(fixture.builder).withCmd(command.capture());
        return List.of(entrypoint.getValue(), command.getValue());
    }

    private static String run(DockerClient docker, String container, String command) {
        ContainerExec.Result result = ContainerExec.run(docker, container, new String[]{"sh", "-c", command}, 30)
                .throwIfTimedOut(container);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout();
    }
}
