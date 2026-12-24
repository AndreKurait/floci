package io.floci.aws.services.ec2.portforward;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.PublishedPortFamily;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.testing.IpPermissions;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Ec2PortForwardManagerTest {

    private static final int MAX = 20;
    private static final String FORWARD = "floci-aws-ec2-fwd-i-1-8080";
    private static final String LEGACY_FORWARD = "floci-ec2-fwd-i-1-8080";

    @Test
    void extractsTcpPortsFromCidrSourcedRules() {
        SecurityGroup sg = sg(
                tcpCidr(80, 80, "0.0.0.0/0"),
                tcpCidr(8080, 8080, "10.0.0.0/8"));

        assertEquals(Set.of(80, 8080), extract(sg));
    }

    @Test
    void treatsNumericProtocolSixAsTcp() {
        IpPermission perm = new IpPermission();
        perm.setIpProtocol("6");
        perm.setFromPort(443);
        perm.setToPort(443);
        perm.getIpRanges().add(new IpRange("0.0.0.0/0"));

        assertEquals(Set.of(443), extract(sg(perm)));
    }

    @Test
    void publishesEveryPortInARange() {
        assertEquals(Set.of(8000, 8001, 8002), extract(sg(tcpCidr(8000, 8002, "0.0.0.0/0"))));
    }

    @Test
    void publishesIpv6SourcedRules() {
        assertEquals(Set.of(80), extract(sg(IpPermissions.tcp(80, "::/0"))));
    }

    @Test
    void aggregatesAndDedupesAcrossSecurityGroups() {
        SecurityGroup a = sg(tcpCidr(80, 80, "0.0.0.0/0"));
        SecurityGroup b = sg(tcpCidr(80, 80, "0.0.0.0/0"), tcpCidr(443, 443, "0.0.0.0/0"));

        assertEquals(Set.of(80, 443),
                Ec2PortForwardManager.extractPublishablePorts(List.of(a, b), MAX));
    }

    @Test
    void skipsNonTcpProtocols() {
        assertTrue(extract(sg(protoCidr("udp", 53, 53, "0.0.0.0/0"))).isEmpty());
        assertTrue(extract(sg(protoCidr("17", 53, 53, "0.0.0.0/0"))).isEmpty());
        assertTrue(extract(sg(protoCidr("icmp", -1, -1, "0.0.0.0/0"))).isEmpty());
    }

    @Test
    void skipsAllProtocolsRule() {
        // ipProtocol "-1" means all protocols/all ports; fromPort/toPort come as -1.
        assertTrue(extract(sg(protoCidr("-1", -1, -1, "0.0.0.0/0"))).isEmpty());
    }

    @Test
    void skipsRulesSourcedOnlyBySecurityGroupReference() {
        IpPermission perm = new IpPermission();
        perm.setIpProtocol("tcp");
        perm.setFromPort(80);
        perm.setToPort(80);
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId("sg-web");
        perm.getUserIdGroupPairs().add(pair);

        assertTrue(extract(sg(perm)).isEmpty());
    }

    @Test
    void neverForwardsSsh() {
        assertTrue(extract(sg(tcpCidr(22, 22, "0.0.0.0/0"))).isEmpty());
        // A range spanning 22 keeps its other ports but drops 22.
        assertEquals(Set.of(21, 23), extract(sg(tcpCidr(21, 23, "0.0.0.0/0"))));
    }

    @Test
    void skipsRuleWhoseSpanExceedsMax() {
        assertTrue(extract(sg(tcpCidr(0, 65535, "0.0.0.0/0"))).isEmpty());
    }

    @Test
    void capsTotalPublishedPortsPerInstance() {
        Set<Integer> ports = Ec2PortForwardManager.extractPublishablePorts(
                List.of(sg(tcpCidr(3000, 3000, "0.0.0.0/0"),
                        tcpCidr(3001, 3001, "0.0.0.0/0"),
                        tcpCidr(3002, 3002, "0.0.0.0/0"))),
                2);

        assertEquals(2, ports.size());
    }

    @Test
    void protocolHelpersRecognizeTcp() {
        assertTrue(Ec2PortForwardManager.isTcp("tcp"));
        assertTrue(Ec2PortForwardManager.isTcp("TCP"));
        assertTrue(Ec2PortForwardManager.isTcp("6"));
        assertFalse(Ec2PortForwardManager.isTcp("udp"));
        assertFalse(Ec2PortForwardManager.isTcp("17"));
        assertFalse(Ec2PortForwardManager.isTcp(null));
    }

    @Test
    void forwardContainerNameIsDeterministic() {
        assertEquals("floci-aws-ec2-fwd-i-123-80",
                Ec2PortForwardManager.forwardContainerName(null, "i-123", 80));
    }

    @Test
    void legacyForwardContainerNameKeepsThePreMigrationShape() {
        // Frozen: it is how a sidecar created before the rename is found and cleared.
        assertEquals("floci-ec2-fwd-i-123-80",
                Ec2PortForwardManager.legacyForwardContainerName(null, "i-123", 80));
    }

    @Test
    void restoreDropsMappingWhenSidecarRecreationFails() {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.inspectContainerCmd(anyString())).thenThrow(new RuntimeException("docker down"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.empty());
        PortAllocator portAllocator = mock(PortAllocator.class);

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.publishSecurityGroupPorts()).thenReturn(true);
        when(ec2.mock()).thenReturn(false);

        Ec2PortForwardManager manager = new Ec2PortForwardManager(
                dockerClient, mock(ContainerBuilder.class), lifecycleManager, portAllocator, config);
        List<String> persisted = new ArrayList<>();
        manager.setPersister(inst -> persisted.add(inst.getInstanceId()));

        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setDockerContainerId("c1");
        instance.getPublishedPorts().put(8080, 30000);

        manager.restore(instance);

        assertTrue(instance.getPublishedPorts().isEmpty(),
                "failed recreation must not leave a stale published-port entry");
        verify(portAllocator).markReserved(30000);
        verify(portAllocator).release(30000);
        assertEquals(List.of("i-1"), persisted);
    }

    @Test
    void reconcileNowSkipsNonRunningInstance() {
        PortAllocator portAllocator = mock(PortAllocator.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        Ec2PortForwardManager manager = new Ec2PortForwardManager(
                mock(DockerClient.class), mock(ContainerBuilder.class), lifecycleManager,
                portAllocator, mock(EmulatorConfig.class));

        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setDockerContainerId("c1");
        instance.setState(InstanceState.shuttingDown());

        manager.reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(80)));

        assertTrue(instance.getPublishedPorts().isEmpty(),
                "a reconcile racing a terminate must not republish against the removed container");
        verifyNoInteractions(portAllocator, lifecycleManager);
    }

    @Test
    void reconcileNowPublishesForRunningInstance() {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.inspectContainerCmd(anyString())).thenThrow(new RuntimeException("docker down"));
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(anyInt(), anyInt())).thenReturn(30000);

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.appPortRangeStart()).thenReturn(30000);
        when(ec2.appPortRangeEnd()).thenReturn(30999);

        Ec2PortForwardManager manager = new Ec2PortForwardManager(
                dockerClient, mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                portAllocator, config);

        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setDockerContainerId("c1");
        instance.setState(InstanceState.running());

        manager.reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(80)));

        verify(portAllocator).allocate(30000, 30999);
    }

    @Test
    void publishedForwardJoinsTheNetworkOwnedByTheMetadataHelper() {
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("guest").exec().getHostConfig().getNetworkMode())
                .thenReturn("container:metadata-helper");
        when(dockerClient.inspectContainerCmd("metadata-helper").exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of("vpc-network", new ContainerNetwork().withIpv4Address("10.0.1.10")));
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(anyInt(), anyInt())).thenReturn(30000);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.create(any())).thenReturn("forward");
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().socatImage()).thenReturn("alpine/socat");
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        Ec2PortForwardManager manager = new Ec2PortForwardManager(dockerClient,
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycle, portAllocator, config);
        Instance instance = new Instance();
        instance.setInstanceId("i-network-helper");
        instance.setDockerContainerId("guest");
        instance.setState(InstanceState.running());

        manager.reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(80)));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).create(spec.capture());
        assertEquals("vpc-network", spec.getValue().networkMode());
        assertEquals(List.of("TCP-LISTEN:80,fork,reuseaddr,nodelay,backlog=4096", "TCP:10.0.1.10:80,nodelay"),
                spec.getValue().cmd());
    }

    @Test
    void publishedForwardDisablesNagleOnBothSocatSockets() {
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.inspectContainerCmd(anyString())).thenThrow(new RuntimeException("docker down"));
        Forwarding forwarding = forwarding(dockerClient);
        Instance instance = running();
        instance.setContainerBridgeIp("172.17.0.3");

        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(80)));

        ContainerSpec spec = forwarding.created().getFirst();
        assertEquals("alpine/socat", spec.image());
        assertEquals(List.of("socat"), spec.entrypoint());
        assertEquals(List.of("TCP-LISTEN:80,fork,reuseaddr,nodelay,backlog=4096",
                "TCP:172.17.0.3:80,nodelay"), spec.cmd());
        assertEquals(Map.of(80, 30000), spec.portBindings());
    }

    // Catches: enforcement publishing a port only a narrower CIDR, a group reference or SSH opens, judged on a host
    // client address Docker may have replaced; each port admits the family whose world-open rule opens it.
    @Test
    void underEnforcementOnlyPortsOpenToEveryAddressArePublished() {
        IpPermission groupOnly = new IpPermission();
        groupOnly.setIpProtocol("tcp");
        groupOnly.setFromPort(9000);
        groupOnly.setToPort(9000);
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId("sg-web");
        groupOnly.getUserIdGroupPairs().add(pair);
        SecurityGroup sg = sg(IpPermissions.tcp(80, "0.0.0.0/0"), IpPermissions.tcp(80, "::/0"),
                IpPermissions.tcp(8000, "0.0.0.0/0"), IpPermissions.tcp(8080, "10.0.0.0/8"),
                IpPermissions.tcp(443, "::/0"), IpPermissions.tcp(8443, "2600:1f18::/56"),
                IpPermissions.tcp(22, "0.0.0.0/0"), groupOnly);

        Ec2PortForwardManager.DesiredPorts desired = Ec2PortForwardManager.extractWorldOpenPorts(List.of(sg), MAX);

        assertEquals(Map.of(80, PublishedPortFamily.ANY, 8000, PublishedPortFamily.IPV4,
                443, PublishedPortFamily.IPV6), desired.ports());
    }

    // Catches: the publisher still refusing to run while enforcement is on.
    @Test
    void thePublisherRunsWithEnforcementOn() {
        Forwarding forwarding = forwarding(mock(DockerClient.class));
        when(forwarding.config().services().ec2().publishSecurityGroupPorts()).thenReturn(true);
        when(forwarding.config().network().securityGroupEnforcement().enabled()).thenReturn(true);

        assertTrue(forwarding.manager().enabled());
    }

    // Catches: a sidecar dialling the instance container, which under enforcement holds no address of its own, rather
    // than its namespace's helper on the helper's network; a port only ::/0 opens dialled over IPv4, which that rule
    // never admits; and a port bound on every host address, which lets a client of the other family through.
    @Test
    void underEnforcementTheSidecarBindsAndDialsTheFamilyItsRuleOpens() {
        Forwarding forwarding = forwarding(protectedNamespace("172.18.0.5", "fd00:d0c::5"));
        Instance instance = running();

        forwarding.manager().reconcileNow(instance, new Ec2PortForwardManager.DesiredPorts(Map.of(
                80, PublishedPortFamily.IPV4, 443, PublishedPortFamily.IPV6, 8080, PublishedPortFamily.ANY)));

        Map<Integer, ContainerSpec> specs = forwarding.created().stream()
                .collect(Collectors.toMap(spec -> spec.portBindings().keySet().iterator().next(), spec -> spec));
        assertEquals(List.of("TCP-LISTEN:80,fork,reuseaddr,nodelay,backlog=4096", "TCP:172.18.0.5:80,nodelay"),
                specs.get(80).cmd());
        assertEquals(Map.of(80, "0.0.0.0"), specs.get(80).portBindingHostIps());
        assertEquals(List.of("TCP6-LISTEN:443,ipv6only=0,fork,reuseaddr,nodelay,backlog=4096",
                "TCP6:[fd00:d0c::5]:443,nodelay"), specs.get(443).cmd());
        assertEquals(Map.of(443, "::"), specs.get(443).portBindingHostIps());
        assertEquals("TCP:172.18.0.5:8080,nodelay", specs.get(8080).cmd().get(1));
        assertEquals(Map.of(), specs.get(8080).portBindingHostIps());
        assertEquals(Set.of("floci-net"), specs.values().stream().map(ContainerSpec::networkMode)
                .collect(Collectors.toSet()));
        assertEquals(Map.of(80, PublishedPortFamily.IPV4, 443, PublishedPortFamily.IPV6),
                instance.getPublishedPortFamilies());
    }

    // Catches: a single-family forward that names the family's wildcard address explicitly, which bypasses the
    // published-port default and opens the instance port to the LAN while Floci itself stays on loopback.
    @Test
    void familyForwardsStayOnLoopbackForALoopbackFloci() {
        Forwarding forwarding = forwarding(protectedNamespace("172.18.0.5", "fd00:d0c::5"));
        when(forwarding.lifecycle().defaultPublishedHostIp()).thenReturn("127.0.0.1");

        forwarding.manager().reconcileNow(running(), new Ec2PortForwardManager.DesiredPorts(Map.of(
                80, PublishedPortFamily.IPV4, 443, PublishedPortFamily.IPV6, 8080, PublishedPortFamily.ANY)));

        Map<Integer, ContainerSpec> specs = forwarding.created().stream()
                .collect(Collectors.toMap(spec -> spec.portBindings().keySet().iterator().next(), spec -> spec));
        assertEquals(Map.of(80, "127.0.0.1"), specs.get(80).portBindingHostIps());
        assertEquals(Map.of(443, "::1"), specs.get(443).portBindingHostIps());
        assertEquals(Map.of(), specs.get(8080).portBindingHostIps(), "the default itself applies to every family");
    }

    // Catches: a single-family forward replacing a configured LAN address with that family's wildcard, which opens
    // the instance port on every interface the operator left out.
    @Test
    void familyForwardsKeepAConfiguredAddressOfTheirFamily() {
        Forwarding forwarding = forwarding(protectedNamespace("172.18.0.5", "fd00:d0c::5"));
        when(forwarding.lifecycle().defaultPublishedHostIp()).thenReturn("192.168.1.20");
        Instance instance = running();

        forwarding.manager().reconcileNow(instance, new Ec2PortForwardManager.DesiredPorts(Map.of(
                80, PublishedPortFamily.IPV4, 443, PublishedPortFamily.IPV6)));

        assertEquals(1, forwarding.created().size(), "an IPv6-only forward has no place on an IPv4 address");
        assertEquals(Map.of(80, "192.168.1.20"), forwarding.created().getFirst().portBindingHostIps());
        assertEquals(Set.of(80), instance.getPublishedPorts().keySet());
    }

    @Test
    void aFamilyForwardTakesItsFamilysFormOfTheDefault() {
        assertNull(Ec2PortForwardManager.hostAddress(PublishedPortFamily.ANY, "192.168.1.20"));
        assertEquals("0.0.0.0", Ec2PortForwardManager.hostAddress(PublishedPortFamily.IPV4, null));
        assertEquals("::", Ec2PortForwardManager.hostAddress(PublishedPortFamily.IPV6, null));
        assertEquals("127.0.0.1", Ec2PortForwardManager.hostAddress(PublishedPortFamily.IPV4, "::1"));
        assertEquals("::1", Ec2PortForwardManager.hostAddress(PublishedPortFamily.IPV6, "127.0.0.1"));
        assertEquals("192.168.1.20", Ec2PortForwardManager.hostAddress(PublishedPortFamily.IPV4, "192.168.1.20"));
        assertEquals("fd00::20", Ec2PortForwardManager.hostAddress(PublishedPortFamily.IPV6, "fd00::20"));

        assertTrue(Ec2PortForwardManager.carries(PublishedPortFamily.IPV6, null));
        assertTrue(Ec2PortForwardManager.carries(PublishedPortFamily.IPV6, "127.0.0.1"));
        assertTrue(Ec2PortForwardManager.carries(PublishedPortFamily.ANY, "fd00::20"));
        assertFalse(Ec2PortForwardManager.carries(PublishedPortFamily.IPV6, "192.168.1.20"));
        assertFalse(Ec2PortForwardManager.carries(PublishedPortFamily.IPV4, "fd00::20"));
    }

    // Catches: a port whose opening rules moved family keeping a sidecar that binds or dials the old one, which
    // admits the wrong clients or which the firewall now drops.
    @Test
    void aPortWhoseRulesMoveFamilyIsRepublished() {
        Forwarding forwarding = forwarding(protectedNamespace("172.18.0.5", "fd00:d0c::5"));
        Instance instance = running();
        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(80)));

        forwarding.manager().reconcileNow(instance,
                new Ec2PortForwardManager.DesiredPorts(Map.of(80, PublishedPortFamily.IPV6)));
        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(80)));

        assertEquals(List.of("TCP:172.18.0.5:80,nodelay", "TCP6:[fd00:d0c::5]:80,nodelay", "TCP:172.18.0.5:80,nodelay"),
                forwarding.created().stream().map(spec -> spec.cmd().get(1)).toList());
        assertEquals(Map.of(80, 30000), instance.getPublishedPorts());
        assertEquals(Map.of(), instance.getPublishedPortFamilies());
    }

    // Catches: a port only ::/0 opens published on a Docker network without IPv6, where its rule admits nothing, or
    // dialled on the stored IPv4 address instead.
    @Test
    void aPortOnlyIpv6OpensIsNotPublishedWithoutAnIpv6Address() {
        Forwarding forwarding = forwarding(protectedNamespace("172.18.0.5", null));
        Instance instance = running();
        instance.setContainerBridgeIp("172.18.0.5");

        forwarding.manager().reconcileNow(instance,
                new Ec2PortForwardManager.DesiredPorts(Map.of(443, PublishedPortFamily.IPV6)));

        assertTrue(forwarding.created().isEmpty());
        assertTrue(instance.getPublishedPorts().isEmpty());
        verify(forwarding.portAllocator()).release(30000);
    }

    @Test
    void unrestrictedEgressRequiresWorldOpenSourceFamilyAndEveryTcpPort() {
        SecurityGroup group = new SecurityGroup();
        group.setIpPermissionsEgress(List.of(tcpCidr(0, 65534, "0.0.0.0/0"),
                tcpCidr(0, 65535, "10.0.0.0/8"), IpPermissions.tcp(0, 65535, "::/0")));
        assertFalse(Ec2PortForwardManager.hasUnrestrictedEgress(List.of(group), PublishedPortFamily.IPV4));
        assertTrue(Ec2PortForwardManager.hasUnrestrictedEgress(List.of(group), PublishedPortFamily.IPV6));

        IpPermission all = tcpCidr(0, 65535, "0.0.0.0/0");
        all.setIpProtocol("-1");
        all.setFromPort(null);
        all.setToPort(null);
        group.setIpPermissionsEgress(List.of(all));
        assertTrue(Ec2PortForwardManager.hasUnrestrictedEgress(List.of(group), PublishedPortFamily.IPV4));
        assertFalse(Ec2PortForwardManager.hasUnrestrictedEgress(List.of(group), PublishedPortFamily.IPV6));
    }

    @Test
    void failedCloseOfRunningRelayFallsBackToRemoval() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Forwarding forwarding = forwarding(docker);
        when(forwarding.config().network().securityGroupEnforcement().enabled()).thenReturn(true);
        Instance instance = running();
        instance.getPublishedPorts().put(8080, 30000);
        when(forwarding.lifecycle().ownContainerId(eq(FORWARD), any())).thenReturn(Optional.of("relay"));
        when(docker.inspectContainerCmd("relay").exec().getHostConfig().getAutoRemove()).thenReturn(true);
        when(docker.execCreateCmd("relay")).thenThrow(new IllegalStateException("Docker unavailable"));
        when(docker.inspectContainerCmd("relay").exec().getState().getRunning()).thenReturn(true);

        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.NONE);

        assertTrue(instance.getPublishedPorts().isEmpty());
        verify(forwarding.lifecycle()).removeIfExistsStrict("relay");
        verify(forwarding.portAllocator()).release(30000);
    }

    @Test
    void aSidecarCarriesItsOwnerAndNotTheServiceOfInstanceContainers() {
        DockerClient docker = mock(DockerClient.class);
        when(docker.inspectContainerCmd(anyString())).thenThrow(new RuntimeException("docker down"));
        Forwarding forwarding = forwarding(docker);

        forwarding.manager().reconcileNow(bridged(), Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(8080)));

        Map<String, String> labels = forwarding.created().getFirst().labels();
        assertEquals("ec2-port-forward", labels.get(ContainerStorageHelper.SERVICE_LABEL));
        assertEquals("i-1", labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL));
        assertEquals("000000000000", labels.get(ContainerStorageHelper.ACCOUNT_LABEL));
        assertEquals(ContainerStorageHelper.ownerIdentity(forwarding.config()),
                labels.get(ContainerStorageHelper.OWNER_LABEL));
    }

    // Catches: a port published by deleting the container of another Floci, or of nobody's, that has the name.
    @ParameterizedTest
    @ValueSource(strings = {FORWARD, LEGACY_FORWARD})
    void aPortIsNotPublishedOverAnotherFlocisContainer(String name) {
        DockerClient docker = SharedDaemon.holding(name, sidecarOf("another-floci"));
        Forwarding forwarding = forwarding(docker, SharedDaemon.lifecycleOn(docker));
        Instance instance = bridged();

        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.anyFamily(Set.of(8080)));

        assertTrue(instance.getPublishedPorts().isEmpty());
        verify(docker, never()).removeContainerCmd(anyString());
        verify(docker, never()).createContainerCmd(anyString());
        verify(forwarding.portAllocator()).release(30000);
    }

    // Catches: a closed port, or a stopped instance, taking another Floci's container of the same name with it.
    @ParameterizedTest
    @CsvSource({FORWARD + ",true", FORWARD + ",false", LEGACY_FORWARD + ",true", LEGACY_FORWARD + ",false"})
    void closingAPortLeavesAnotherFlocisContainerAlone(String name, boolean enforced) {
        DockerClient docker = SharedDaemon.holding(name, sidecarOf("another-floci"));
        Forwarding forwarding = forwarding(docker, SharedDaemon.lifecycleOn(docker));
        when(forwarding.config().network().securityGroupEnforcement().enabled()).thenReturn(enforced);
        Instance instance = bridged();
        instance.getPublishedPorts().put(8080, 30000);

        SharedDaemon.assertLeavesAlone(docker, name, () ->
                forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.NONE));

        verify(docker, never()).renameContainerCmd(anyString());
        assertTrue(instance.getPublishedPorts().isEmpty());
    }

    // Catches: a sidecar from before owner labels, or the pre-migration name from before any label, taken for
    // another's: its port would stay open after the rule that opened it is gone.
    @ParameterizedTest
    @CsvSource({FORWARD + ",true,true", FORWARD + ",true,false", LEGACY_FORWARD + ",true,true",
            LEGACY_FORWARD + ",false,true", LEGACY_FORWARD + ",false,false"})
    void closingAPortRemovesASidecarFromBeforeOwnerLabels(String name, boolean labelled, boolean enforced) {
        DockerClient docker = SharedDaemon.holding(name,
                labelled ? ContainerStorageHelper.defaultLabels(null) : Map.of());
        Forwarding forwarding = forwarding(docker, SharedDaemon.lifecycleOn(docker));
        when(forwarding.config().network().securityGroupEnforcement().enabled()).thenReturn(enforced);
        Instance instance = bridged();
        instance.getPublishedPorts().put(8080, 30000);

        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.NONE);

        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
        assertTrue(instance.getPublishedPorts().isEmpty());
    }

    // Catches: a restart reporting a port as published because another Floci's container has the sidecar's name.
    @ParameterizedTest
    @CsvSource({FORWARD + ",0,0", FORWARD + ",another-floci,1", LEGACY_FORWARD + ",0,0",
            LEGACY_FORWARD + ",another-floci,1"})
    void aRestartKeepsOnlyThisFlocisSidecar(String name, String owner, int recreated) {
        DockerClient docker = mock(DockerClient.class);
        when(docker.inspectContainerCmd(anyString())).thenThrow(new RuntimeException("docker down"));
        Forwarding forwarding = forwarding(docker);
        when(forwarding.config().services().ec2().publishSecurityGroupPorts()).thenReturn(true);
        Container found = mock(Container.class);
        when(found.getLabels()).thenReturn(sidecarOf(owner));
        when(forwarding.lifecycle().findByName(name)).thenReturn(Optional.of(found));
        Instance instance = bridged();
        instance.getPublishedPorts().put(8080, 30000);

        forwarding.manager().restore(instance);

        assertEquals(recreated, forwarding.created().size());
        assertEquals(Map.of(8080, 30000), instance.getPublishedPorts());
    }

    // Catches: a port that stays open for good because the Floci that opened it had another API port.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPortOpenedBeforeAPortChangeIsClosed(boolean enforced, @TempDir Path directory) {
        DockerClient volumes = StateDirectories.docker(new HashMap<>());
        Map<String, String> sidecar = sidecarOf("4566");
        sidecar.putAll(FlociOwnership.labels(StateDirectories.start(directory, null, 4566, volumes)));
        StateDirectories.start(directory, null, 4577, volumes);
        DockerClient docker = SharedDaemon.holding(FORWARD, sidecar);
        Forwarding forwarding = forwarding(docker, SharedDaemon.lifecycleOn(docker));
        when(forwarding.config().port()).thenReturn(4577);
        when(forwarding.config().storage().persistentPath()).thenReturn(directory.toString());
        when(forwarding.config().network().securityGroupEnforcement().enabled()).thenReturn(enforced);
        Instance instance = bridged();
        instance.getPublishedPorts().put(8080, 30000);

        forwarding.manager().reconcileNow(instance, Ec2PortForwardManager.DesiredPorts.NONE);

        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
        assertTrue(instance.getPublishedPorts().isEmpty());
    }

    // Catches: a stop removing another Floci's relay that is still draining.
    @Test
    void aStopRemovesOnlyThisFlocisDrainingRelays() {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        Forwarding forwarding = forwarding(docker);
        when(forwarding.config().network().securityGroupEnforcement().enabled()).thenReturn(true);
        Container own = mock(Container.class);
        when(own.getId()).thenReturn("own");
        when(own.getLabels()).thenReturn(sidecarOf("0"));
        Container another = mock(Container.class);
        when(another.getLabels()).thenReturn(sidecarOf("another-floci"));
        when(docker.listContainersCmd().withShowAll(true).withNameFilter(any()).exec())
                .thenReturn(List.of(another, own));

        forwarding.manager().unpublishAll(running());

        verify(forwarding.lifecycle()).removeIfExistsStrict("own");
        verify(forwarding.lifecycle(), times(1)).removeIfExistsStrict(any());
    }

    /** The labels of a sidecar that the Floci with {@code owner} made; the one under test has port 0. */
    private static Map<String, String> sidecarOf(String owner) {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(null));
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2-port-forward");
        labels.put(ContainerStorageHelper.OWNER_LABEL, owner);
        return labels;
    }

    private static Instance bridged() {
        Instance instance = running();
        instance.setContainerBridgeIp("172.17.0.3");
        instance.setOwnerId("000000000000");
        return instance;
    }

    /** A manager that builds real sidecar specs, allocating host port 30000 for every forward. */
    private record Forwarding(Ec2PortForwardManager manager, ContainerLifecycleManager lifecycle,
                              PortAllocator portAllocator, EmulatorConfig config) {
        List<ContainerSpec> created() {
            ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
            verify(lifecycle, atLeast(0)).create(spec.capture());
            return spec.getAllValues();
        }
    }

    private static Forwarding forwarding(DockerClient dockerClient) {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("fwd-1");
        return forwarding(dockerClient, lifecycleManager);
    }

    private static Forwarding forwarding(DockerClient dockerClient, ContainerLifecycleManager lifecycleManager) {
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(anyInt(), anyInt())).thenReturn(30000);

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().socatImage()).thenReturn("alpine/socat");
        when(config.services().ec2().appPortRangeStart()).thenReturn(30000);
        when(config.services().ec2().appPortRangeEnd()).thenReturn(30999);
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");

        Ec2PortForwardManager manager = new Ec2PortForwardManager(
                dockerClient,
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, portAllocator, config);
        return new Forwarding(manager, lifecycleManager, portAllocator, config);
    }

    private static Instance running() {
        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setDockerContainerId("c1");
        instance.setState(InstanceState.running());
        return instance;
    }

    /** Instance container {@code c1} joins {@code helper-1}'s namespace, which holds the addresses on floci-net. */
    private static DockerClient protectedNamespace(String ipv4, String ipv6) {
        InspectContainerResponse instance = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(instance.getHostConfig().getNetworkMode()).thenReturn("container:helper-1");
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(ipv4);
        when(network.getGlobalIPv6Address()).thenReturn(ipv6);
        InspectContainerResponse helper = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(helper.getNetworkSettings().getNetworks()).thenReturn(Map.of("floci-net", network));
        DockerClient docker = mock(DockerClient.class);
        InspectContainerCmd instanceCmd = mock(InspectContainerCmd.class);
        when(instanceCmd.exec()).thenReturn(instance);
        when(docker.inspectContainerCmd("c1")).thenReturn(instanceCmd);
        InspectContainerCmd helperCmd = mock(InspectContainerCmd.class);
        when(helperCmd.exec()).thenReturn(helper);
        when(docker.inspectContainerCmd("helper-1")).thenReturn(helperCmd);
        return docker;
    }

    private static Set<Integer> extract(SecurityGroup sg) {
        return Ec2PortForwardManager.extractPublishablePorts(List.of(sg), MAX);
    }

    private static SecurityGroup sg(IpPermission... perms) {
        SecurityGroup sg = new SecurityGroup();
        sg.setGroupId("sg-test");
        sg.setIpPermissions(new ArrayList<>(List.of(perms)));
        return sg;
    }

    private static IpPermission tcpCidr(int from, int to, String cidr) {
        return protoCidr("tcp", from, to, cidr);
    }

    private static IpPermission protoCidr(String proto, int from, int to, String cidr) {
        IpPermission perm = new IpPermission();
        perm.setIpProtocol(proto);
        perm.setFromPort(from);
        perm.setToPort(to);
        perm.getIpRanges().add(new IpRange(cidr));
        return perm;
    }
}
