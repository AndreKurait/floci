package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.net.RealShells;
import io.floci.aws.services.ec2.net.VpcIpv6Blocks;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RunnableFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the router's sets and routes are after commands that were late or failed. Only nft and ip are not the real ones. */
@EnabledOnOs(OS.LINUX)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2Ipv6VpcRouterTest {
    private static final String REGION = "us-east-1";
    private static final String OWN = "2600:1f18:abcd:ef00::/56";
    private static final String OTHER = "2600:1f18:abcd:aa00::/56";
    private static final String NODE = "fd5a::10";

    @TempDir
    Path directory;
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final VpcNetworkManager networks = mock(VpcNetworkManager.class);
    private VpcIpv6Blocks blocks;
    private RealShells shells;
    private Ec2Ipv6VpcRouter router;

    @BeforeEach
    void aRouterOnTwoNetworks() throws Exception {
        shells = new RealShells(docker, directory);
        Path programs = Files.createDirectory(directory.resolve("bin"));
        Files.createDirectory(directory.resolve("routes"));
        RunnableFile.write(programs.resolve("nft"), """
                #!/bin/sh
                rules=$(cat)
                if [ -e "$ROUTER/late" ]; then rm "$ROUTER/late"; sleep 6; fi
                echo "$rules" | sed -n 's/^add element inet floci_ipv6_router //p' > "$ROUTER/sets"
                """);
        RunnableFile.write(programs.resolve("ip"), """
                #!/bin/sh
                route="$ROUTER/routes/$(echo "$4" | tr / _)"
                for refused in $(cat "$ROUTER/refused" 2>/dev/null); do
                  if [ "$2 $3" = "route $refused" ]; then echo 'not now' >&2; exit 2; fi
                done
                case "$*" in
                  '-o link show') echo '7: eth7@if21: <UP> mtu 1500 link/ether 02:42:0a:01:02:03 brd ff:ff:ff:ff:ff:ff' ;;
                  '-o -4 addr show') echo '7: eth7 inet 10.1.2.10/24 scope global eth7' ;;
                  '-o -6 addr show') echo '2: eth0 inet6 fd5a::10/64 scope global' ;;
                  '-6 route replace blackhole default') ;;
                  '-6 route replace default '*) ;;
                  '-6 route replace '*) touch "$route" ;;
                  '-6 route show '*) [ ! -e "$route" ] || echo "$4 dev eth7" ;;
                  '-6 route del '*) rm "$route" ;;
                esac
                """);
        RunnableFile.write(programs.resolve("sysctl"), "#!/bin/sh\necho 0\n");
        shells.environment.put("PATH", programs + ":" + System.getenv("PATH"));
        shells.environment.put("ROUTER", directory.toString());
        when(config.services().ec2().metadataHelperImage()).thenReturn("helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(networks.ipv6RouterAddress(anyString(), anyString())).thenReturn(Optional.of("10.1.2.1"));
        when(lifecycle.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("router", Map.of(), Map.of(), Set.of()));
        ContainerNetwork endpoint = mock(ContainerNetwork.class);
        when(endpoint.getMacAddress()).thenReturn("02:42:0a:01:02:03");
        InspectContainerResponse inspection = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(inspection.getNetworkSettings().getNetworks()).thenReturn(Map.of("own", endpoint, "other", endpoint));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(inspection);
        when(docker.inspectContainerCmd("router")).thenReturn(inspect);
        router = new Ec2Ipv6VpcRouter(docker, new ContainerBuilder(config, null, null), lifecycle, config, networks,
                () -> blocks, new BridgedIpv6Filter(docker, directory));
        vpcsHave(OWN);
        router.join(REGION, "subnet-1", "own", OWN);
        assertEquals(List.of("vpcs { " + OWN + " }", "crossing { " + OWN + " }"), sets());
    }

    @AfterEach
    void endAll() {
        shells.endAll();
    }

    private void vpcsHave(String... each) {
        blocks = new VpcIpv6Blocks(Set.of(each), Set.of(), Set.of(each));
    }

    private List<String> sets() throws Exception {
        return Files.readAllLines(directory.resolve("sets"));
    }

    private List<String> routes() {
        String[] names = directory.resolve("routes").toFile().list();
        return List.of(names).stream().map(name -> name.replace('_', '/')).sorted().toList();
    }

    /** Catches: two VPCs that reach each other again, as the command that let them came to its end late. */
    @Test
    void aCommandThatIsLateAdmitsNoBlockThatHasGoneSince() throws Exception {
        vpcsHave(OWN, OTHER);
        Files.createFile(directory.resolve("late"));
        router.commandSeconds = 3;
        assertThrows(RuntimeException.class, () -> router.join(REGION, "subnet-2", "other", OTHER));
        assertEquals(List.of(OTHER, OWN), routes());
        router.commandSeconds = 20;
        vpcsHave(OWN);

        router.blocksChanged();

        assertEquals(List.of("vpcs { " + OWN + " }", "crossing { " + OWN + " }"), sets());
        assertEquals(List.of(OWN), routes());
        Thread.sleep(4000);
        assertEquals(List.of("vpcs { " + OWN + " }", "crossing { " + OWN + " }"), sets());
    }

    /**
     * Catches: a way to an address that Docker may give to another container, and that nothing takes away any more; and
     * no launch with IPv6 as long as it stays.
     */
    @ParameterizedTest
    @ValueSource(strings = {"del", "show del"})
    void aRouteToANodeThatCannotBeTakenAwayStopsNoGuestAndGoesWithALaterChange(String refused) throws Exception {
        assertTrue(router.serve(REGION, "subnet-1", "own", "node", "10.1.2.10", NODE));
        assertEquals(List.of(OWN, NODE + "/128"), routes());
        Path refusal = Files.writeString(directory.resolve("refused"), refused);

        router.withdraw("node");

        assertEquals(List.of("vpcs { " + OWN + " }", "crossing { " + OWN + " }"), sets(), "It is refused at once");
        assertEquals(List.of(OWN, NODE + "/128"), routes());

        vpcsHave(OTHER, OWN);
        router.join(REGION, "subnet-2", "other", OTHER);

        String both = "{ " + OTHER + ", " + OWN + " }";
        assertEquals(List.of("vpcs " + both, "crossing " + both), sets());
        assertEquals(List.of(OTHER, OWN, NODE + "/128"), routes());

        Files.delete(refusal);
        router.blocksChanged();

        assertEquals(List.of(OTHER, OWN), routes());
    }
}
