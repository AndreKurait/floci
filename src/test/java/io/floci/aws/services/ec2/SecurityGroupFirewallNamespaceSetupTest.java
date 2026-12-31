package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A daemon stalled for minutes (overlay unmounts that sync the whole filesystem) while Lambda
 * workloads started, and their namespaces failed with "Cannot prepare protected network
 * namespace". The helper's resolver setup commands had a fixed 10-second budget, so a command
 * the stalled daemon was still running failed the whole namespace.
 */
class SecurityGroupFirewallNamespaceSetupTest {

    private static final long STALLED_COMMAND_MILLIS = 11_000;

    @TempDir
    Path persistent;

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

    @Test
    void aResolverSetupCommandSlowedByAStalledDaemonStillPreparesTheNamespace() {
        SecurityGroupFirewallManager manager = manager(STALLED_COMMAND_MILLIS, "");

        SecurityGroupFirewallManager.Namespace namespace = manager.createNamespace("lambda", "fn-container",
                "111111111111", "us-east-1", Optional.empty(), null, Map.of(), null, null);

        assertEquals("helper-1", namespace.helperId());
        // The resolver its workloads were given, which decides whether they may reach AWS by name.
        assertEquals("172.29.0.2", namespace.resolver());
        // Each setup command ran once: a timed-out command keeps running in the helper, and running
        // the route again would fail on the route it already added.
        verify(create, times(3)).exec();
        verify(lifecycle, never()).removeIfExists(anyString());
    }

    /** Docker up to version 27 reports an address that the interface doesn't have. */
    @Test
    void anIpv4NamespaceHasNoIpv6AddressForItsPeersToDrop() {
        SecurityGroupFirewallManager.Namespace namespace = manager(0, "").createIpv4Namespace("elbv2", "alb-eni",
                "111111111111", "us-east-1", Optional.empty(), Map.of());

        assertNull(namespace.transportIpv6Address());
        assertEquals("172.18.0.5", namespace.transportAddress());
        assertEquals("172.29.0.2", namespace.resolver());
    }

    /** Where IPv6 stays on all the same, the peers' policies must go on to drop the address. */
    @Test
    void anIpv4NamespaceWithAnIpv6AddressKeepsItForItsPeersToDrop() {
        SecurityGroupFirewallManager.Namespace namespace = manager(0,
                "fd0000000000000000000000000000a2 02 40 00 80 eth0\n").createIpv4Namespace("elbv2", "alb-eni",
                "111111111111", "us-east-1", Optional.empty(), Map.of());

        assertEquals("fd00::a2", namespace.transportIpv6Address());
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit code", "timeout", "exception"})
    void anIpv4NamespaceWhoseAddressesCannotBeReadKeepsItsOwnForItsPeersToDrop(String failure) {
        SecurityGroupFirewallManager manager = manager(0, "");
        switch (failure) {
            case "exit code" -> when(docker.inspectExecCmd("exec-addresses").exec().getExitCodeLong()).thenReturn(1L);
            case "timeout" -> {
                when(config.docker().apiTimeout()).thenReturn(Duration.ofSeconds(1));
                ExecStartCmd endless = startCompletingAfter(TimeUnit.HOURS.toMillis(1));
                when(docker.execStartCmd("exec-addresses")).thenReturn(endless);
            }
            default -> when(docker.execStartCmd("exec-addresses")).thenThrow(new IllegalStateException("Docker is away"));
        }

        assertEquals("fd00::a2", manager.createIpv4Namespace("elbv2", "alb-eni", "111111111111", "us-east-1",
                Optional.empty(), Map.of()).transportIpv6Address());
    }

    /** Catches: one 5xx answer to the question whether the network has IPv6 failed the whole launch. */
    @Test
    void anIpv4NamespaceAsksAgainWhetherItsNetworkHasIpv6() {
        SecurityGroupFirewallManager manager = manager(0, "");
        List<Long> sleeps = new ArrayList<>();
        manager.namespaceRetrySleeper = sleeps::add;
        Network network = mock(Network.class);
        when(network.getEnableIPv6()).thenReturn(true);
        when(docker.inspectNetworkCmd().withNetworkId("bridge").exec())
                .thenThrow(new InternalServerErrorException("daemon hiccup")).thenReturn(network);

        assertNull(manager.createIpv4Namespace("elbv2", "alb-eni", "111111111111", "us-east-1", Optional.empty(),
                Map.of()).transportIpv6Address());

        assertEquals(1, sleeps.size());
        verify(builder).withNetworkSysctl("net.ipv6.conf.all.disable_ipv6", "1");
        verify(lifecycle, times(1)).createAndStart(any());
    }

    /** A host whose kernel has no IPv6 lacks the settings that turn it off, so only a network with IPv6 gets them. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIpv4NamespaceTurnsIpv6OffOnlyOnANetworkThatHasIt(boolean networkHasIpv6) {
        SecurityGroupFirewallManager manager = manager(0, "");
        when(docker.inspectNetworkCmd().withNetworkId("bridge").exec().getEnableIPv6()).thenReturn(networkHasIpv6);

        manager.createIpv4Namespace("elbv2", "alb-eni", "111111111111", "us-east-1", Optional.empty(), Map.of());

        for (String setting : List.of("net.ipv6.conf.all.disable_ipv6", "net.ipv6.conf.default.disable_ipv6")) {
            verify(builder, times(networkHasIpv6 ? 1 : 0)).withNetworkSysctl(setting, "1");
        }
    }

    /** A manager whose helper has {@code interfaces} in {@code /proc/net/if_inet6}. */
    private SecurityGroupFirewallManager manager(long resolverFileMillis, String interfaces) {
        // The security-group writer journal keeps its fence under the persistent data path.
        when(config.storage().persistentPath()).thenReturn(persistent.toString());
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().helperImage()).thenReturn("example/network-helper:test");
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().apiTimeout()).thenReturn(Duration.ofSeconds(30));
        when(config.port()).thenReturn(4566);

        Info info = mock(Info.class);
        when(info.getOsType()).thenReturn("linux");
        when(docker.infoCmd().exec()).thenReturn(info);

        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        ContainerSpec spec = new ContainerSpec(
                "example/network-helper:test", "floci-aws-sg-fn", List.of(), null, null, null, Map.of(),
                List.of(), null, List.of(), List.of(), List.of(), Map.of(), null, false, null,
                List.of(), null, null, List.of());
        when(builder.build()).thenReturn(spec);

        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getGlobalIPv6Address()).thenReturn("fd00::a2");
        when(docker.inspectContainerCmd("helper-1").exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of("bridge", network));
        when(lifecycle.createAndStart(spec)).thenReturn(new ContainerLifecycleManager.ContainerInfo("helper-1", Map.of()));
        when(lifecycle.resolveContainerNetworkIp(eq("helper-1"), any())).thenReturn("172.18.0.5");

        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        when(dns.getServerIp()).thenReturn(Optional.of("172.29.0.2"));

        // Three commands run in the helper, in order: the initial nft ruleset, the resolver
        // file, and the resolver route. The resolver file is the one the stalled daemon delays.
        // One without IPv6 has its addresses read then.
        when(docker.execCreateCmd("helper-1")).thenReturn(create);
        ExecCreateCmdResponse nft = execResponse("exec-nft");
        ExecCreateCmdResponse resolverFile = execResponse("exec-resolver");
        ExecCreateCmdResponse route = execResponse("exec-route");
        ExecCreateCmdResponse addresses = execResponse("exec-addresses");
        when(create.exec()).thenReturn(nft, resolverFile, route, addresses);
        ExecStartCmd nftStart = startCompletingAfter(0);
        ExecStartCmd resolverFileStart = startCompletingAfter(resolverFileMillis);
        ExecStartCmd routeStart = startCompletingAfter(0);
        ExecStartCmd addressesStart = startCompletingAfter(0, interfaces);
        when(docker.execStartCmd("exec-nft")).thenReturn(nftStart);
        when(docker.execStartCmd("exec-resolver")).thenReturn(resolverFileStart);
        when(docker.execStartCmd("exec-route")).thenReturn(routeStart);
        when(docker.execStartCmd("exec-addresses")).thenReturn(addressesStart);
        // Each command ends with an exact terminal result: this exec, in this helper, finished, exit 0.
        for (String execId : List.of("exec-nft", "exec-resolver", "exec-route", "exec-addresses")) {
            InspectExecResponse finished = mock(InspectExecResponse.class);
            when(finished.getId()).thenReturn(execId);
            when(finished.getContainerID()).thenReturn("helper-1");
            when(finished.isRunning()).thenReturn(false);
            when(finished.getExitCodeLong()).thenReturn(0L);
            InspectExecCmd inspect = mock(InspectExecCmd.class);
            when(inspect.exec()).thenReturn(finished);
            when(docker.inspectExecCmd(execId)).thenReturn(inspect);
        }

        return new SecurityGroupFirewallManager(docker, containerBuilder, lifecycle, config, dns);
    }

    private static ExecCreateCmdResponse execResponse(String id) {
        ExecCreateCmdResponse response = mock(ExecCreateCmdResponse.class);
        when(response.getId()).thenReturn(id);
        return response;
    }

    private static ExecStartCmd startCompletingAfter(long millis) {
        return startCompletingAfter(millis, "");
    }

    private static ExecStartCmd startCompletingAfter(long millis, String output) {
        ExecStartCmd start = mock(ExecStartCmd.class, RETURNS_SELF);
        when(start.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            if (!output.isEmpty()) {
                callback.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            }
            if (millis == 0) {
                callback.onComplete();
            } else {
                Thread completion = new Thread(() -> {
                    try {
                        Thread.sleep(millis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    callback.onComplete();
                });
                completion.setDaemon(true);
                completion.start();
            }
            return callback;
        });
        return start;
    }
}
