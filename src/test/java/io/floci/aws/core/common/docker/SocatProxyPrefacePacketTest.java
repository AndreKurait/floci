package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.DockerRemoval;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.RetryingTarCopier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.nio.charset.StandardCharsets;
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
import static org.mockito.Mockito.when;

/**
 * The network helper's listeners hand a client on to Floci with its address, and pass either side's end on. Everything
 * runs on the loopback addresses of one helper container without a network.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SocatProxyPrefacePacketTest {

    /** Stands in for Floci: answers a request with the preface it came with, a slow one once its client ended. */
    private static final String FLOCI = """
            IFS= read -r preface
            IFS= read -r request
            if [ "$request" = slow ]; then
                cat >/dev/null
                sleep 2
            fi
            printf '%s %s\\n' "$preface" "$request"
            """;

    /** A client that keeps its side open, so it ends only when it reads the other side's end. */
    private static final String KEEPS_ITS_SIDE = "mkfifo /tmp/open$$; exec 3<>/tmp/open$$; printf 'hello\\n' >&3; "
            + "timeout 10 socat 'FD:3!!STDOUT' ";

    /** A client that ends its side once it has sent its request, and then reads the answer. */
    private static final String ENDS_ITS_SIDE = "printf 'slow\\n' | timeout 10 socat -t 8 - ";

    @Test
    void aClientIsNamedToFlociAndEitherSidesEndReachesTheOther() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required to run the network helper");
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
                String helper = docker.createContainerCmd(image).withName("proxy-preface-" + UUID.randomUUID())
                        .withHostConfig(HostConfig.newHostConfig().withNetworkMode("none").withInit(true)
                                .withSysctls(Map.of("net.ipv6.conf.all.disable_ipv6", "0")))
                        .exec().getId();
                created.add(helper);
                docker.startContainerCmd(helper).exec();
                copy(docker, helper, "floci.sh", FLOCI);
                copy(docker, helper, "connect.sh", SocatProxyPreface.script(SocatTcpRelay.connect("127.0.0.1", 4443)));
                run(docker, helper, "socat -t 10 " + SocatTcpRelay.listen(4443, "127.0.0.1")
                        + " EXEC:'sh /tmp/floci.sh' >/tmp/floci.log 2>&1 &");
                for (String address : List.of("127.0.0.2", "::1")) {
                    run(docker, helper, "socat " + SocatTcpRelay.listen(3001, address) + " "
                            + SocatProxyPreface.run("/tmp/connect.sh") + " >/tmp/listener.log 2>&1 &");
                }
                run(docker, helper, "for i in $(seq 1 50); do test \"$(ss -Hltn | wc -l)\" = 3 && exit 0; sleep 0.1; done; exit 1");

                String ipv4 = "TCP:127.0.0.2:3001,bind=127.0.0.3";
                assertAnswer("PROXY TCP4 127\\.0\\.0\\.3 127\\.0\\.0\\.2 [0-9]+ 3001\r hello\n",
                        run(docker, helper, KEEPS_ITS_SIDE + ipv4));
                assertAnswer("PROXY TCP4 127\\.0\\.0\\.3 127\\.0\\.0\\.2 [0-9]+ 3001\r slow\n",
                        run(docker, helper, ENDS_ITS_SIDE + ipv4));
                assertAnswer("PROXY TCP6 [0:]+1 [0:]+1 [0-9]+ 3001\r hello\n",
                        run(docker, helper, KEEPS_ITS_SIDE + "'TCP6:[::1]:3001'"));
                assertEquals("", run(docker, helper, "sleep 1; ps -o args | grep '[r]elay\\|[F]D:3' || true"),
                        "a connection leaves no process behind");
            }
        }
    }

    private static void assertAnswer(String expected, String answer) {
        assertTrue(answer.matches(expected), answer);
    }

    private static void copy(DockerClient docker, String container, String name, String script) {
        RetryingTarCopier.copyBytes(docker, container, "/tmp", name, script.getBytes(StandardCharsets.UTF_8), 0600);
    }

    private static String run(DockerClient docker, String container, String command) {
        ContainerExec.Result result = ContainerExec.run(docker, container, new String[]{"sh", "-c", command}, 30)
                .throwIfTimedOut(container);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout();
    }
}
