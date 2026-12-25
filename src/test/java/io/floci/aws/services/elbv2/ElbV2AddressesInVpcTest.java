package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcRelayFixture;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.allowPublications;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Load balancers with addresses in their VPC: each node of an Application or Network Load Balancer is served at an
 * address of its subnet by a relay listening on every listener port, each relayed to the listener's own socket.
 */
class ElbV2AddressesInVpcTest {

    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "000000000000";
    private static final List<String> SUBNETS = List.of("subnet-a", "subnet-b");

    private Ec2Service ec2;
    private VpcRelayFixture fixture;
    private EmulatorConfig config;
    private ElbV2DataPlane dataPlane;
    private ElbV2LoadBalancerAddresses addresses;
    private ElbV2Service service;
    /** The port of each listener's own socket, as the data plane hands them out. */
    private final Map<String, Integer> dedicatedPorts = new ConcurrentHashMap<>();
    private final AtomicInteger nextDedicatedPort = new AtomicInteger(40001);

    @BeforeEach
    void setUp() {
        ec2 = mock(Ec2Service.class);
        fixture = new VpcRelayFixture(ec2);
        stubSubnets();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elbv2().addressesInVpc()).thenReturn(true);
        when(config.services().elbv2().mock()).thenReturn(false);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolveOn(any())).thenReturn("floci");
        addresses = new ElbV2LoadBalancerAddresses(config, new RegionResolver(REGION, ACCOUNT), hostResolver,
                fixture.relays(ElbV2LoadBalancerAddresses.SERVICE, null), fixture.placements);
        dataPlane = mock(ElbV2DataPlane.class);
        allowPublications(dataPlane);
        when(dataPlane.dedicatedPort(anyString(), any())).thenAnswer(call -> dedicatedPorts.computeIfAbsent(
                call.getArgument(0), ignored -> nextDedicatedPort.getAndIncrement()));
        service = newService(addresses);
    }

    @Test
    void protectedFrontendsDoNotCreateASecondUnprotectedNodePath() {
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        when(networks.enabled()).thenReturn(true);
        when(networks.frontendsEnabled()).thenReturn(true);
        service = serviceWithNetworks(networks);

        LoadBalancer lb = createLoadBalancer("guarded", "application");
        createListener(lb, "HTTP", 80);

        assertTrue(fixture.placements.all().isEmpty());
        verify(dataPlane, never()).dedicatedPort(anyString(), any());
        verify(dataPlane, atLeastOnce()).closeDedicatedSocketsForLoadBalancer(lb.getLoadBalancerArn());
    }

    @Test
    void selectingProtectedFrontendsRetiresExistingUnprotectedNodes() {
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        service = serviceWithNetworks(networks);
        LoadBalancer lb = createLoadBalancer("guarded", "application");
        createListener(lb, "HTTP", 80);
        assertFalse(fixture.placements.all().isEmpty());
        clearInvocations(dataPlane);
        when(networks.enabled()).thenReturn(true);
        when(networks.frontendsEnabled()).thenReturn(true);

        service.setSubnets(REGION, lb.getLoadBalancerArn(), SUBNETS);

        assertTrue(fixture.placements.all().isEmpty());
        verify(dataPlane, never()).dedicatedPort(anyString(), any());
        verify(dataPlane).closeDedicatedSocketsForLoadBalancer(lb.getLoadBalancerArn());
    }

    private ElbV2Service serviceWithNetworks(ElbV2VpcNetworkManager networks) {
        ElbV2Service created = new ElbV2Service(networks, addresses);
        created.dataPlane = dataPlane;
        created.healthChecker = mock(ElbV2HealthChecker.class);
        created.regionResolver = new RegionResolver(REGION, ACCOUNT);
        created.ec2Service = ec2;
        return created;
    }

    @Test
    void anApplicationLoadBalancerHasAnAddressInEachSubnetBeforeItHasListeners() {
        LoadBalancer lb = createLoadBalancer("web", "application");

        assertEquals(List.of("10.0.1.20", "10.0.1.21"), nodeAddresses(lb));
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
        assertEquals(List.of(), forwardsOf(lb, "subnet-a"));
        verify(fixture.builder, times(2)).withEntrypoint(List.of("tail"));
    }

    /**
     * With a Docker host override configured, a node still relays to Floci's address on the network it shares with
     * Floci: the listener's socket isn't published, so the override's host doesn't lead to it.
     */
    @Test
    void aNodeRelaysToFlocisAddressOnItsNetworkWhateverTheDockerHostOverride() {
        DockerHostResolver hostResolver = mock(DockerHostResolver.class);
        when(hostResolver.resolveOn(any())).thenReturn("floci.example.lan");
        when(hostResolver.attachedAddressOn("floci-net")).thenReturn(Optional.of("172.18.0.2"));
        when(fixture.containerBuilder.resolveDockerNetwork(Optional.empty())).thenReturn(Optional.of("floci-net"));
        ElbV2LoadBalancerAddresses withOverride = new ElbV2LoadBalancerAddresses(config,
                new RegionResolver(REGION, ACCOUNT), hostResolver,
                fixture.relays(ElbV2LoadBalancerAddresses.SERVICE, null), fixture.placements);
        service = newService(withOverride);
        LoadBalancer lb = createLoadBalancer("web", "network");

        createListener(lb, "TCP", 15008);

        assertEquals(List.of("172.18.0.2", "172.18.0.2"), fixture.placements.all().stream()
                .map(placement -> placement.relay().targetHost()).toList());
    }

    @Test
    void eachNodeRelaysEveryListenerPortToThatListenersOwnSocket() {
        LoadBalancer lb = createLoadBalancer("web", "application");

        Listener http = createListener(lb, "HTTP", 80);
        Listener tcp = createListener(lb, "HTTP", 8080);

        List<VpcAddressRelays.Forward> expected = List.of(
                new VpcAddressRelays.Forward(80, dedicatedPorts.get(http.getListenerArn())),
                new VpcAddressRelays.Forward(8080, dedicatedPorts.get(tcp.getListenerArn())));
        assertEquals(expected, forwardsOf(lb, "subnet-a"));
        assertEquals(expected, forwardsOf(lb, "subnet-b"));
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
    }

    // Catches: a relay that sends no preface to a socket that waits for one, as one an earlier version started does.
    @Test
    void aRestartReplacesTheRelaysThatHideTheirClientsFromASocketThatReadsTheirNames() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        Listener listener = createListener(lb, "HTTP", 80);
        int port = dedicatedPorts.get(listener.getListenerArn());
        assertEquals(List.of(new VpcAddressRelays.Forward(80, port)), forwardsOf(lb, "subnet-a"));
        List<String> hiding = List.copyOf(fixture.present);
        when(dataPlane.readsPreface(listener.getListenerArn(), port)).thenReturn(true);

        service.restorePersistedRuntime();

        assertEquals(List.of(new VpcAddressRelays.Forward(80, port, null, true)), forwardsOf(lb, "subnet-a"));
        assertEquals(2, fixture.present.size());
        for (String relay : fixture.present) {
            assertFalse(hiding.contains(relay));
            assertTrue(service.isNodeRelay(relay, port));
            assertFalse(service.isNodeRelay(relay, port + 1));
        }
        assertFalse(service.isNodeRelay(hiding.getFirst(), port));
        for (String address : addresses.addresses(lb, null)) {
            assertTrue(service.isNodeAddress(address, port));
            assertFalse(service.isNodeAddress(address, port + 1));
        }
        assertFalse(service.isNodeAddress("172.18.0.9", port));
    }

    // Catches: a relay believed on loopback, where every container of Docker Desktop has its address.
    @Test
    void aRelayNamesItsClientsOnlyWhereItCanBeToldFromOtherPeers() {
        assertTrue(service.relaysNameClients("172.17.0.1"));
        assertTrue(service.relaysNameClients("172.18.0.2"));
        assertFalse(service.relaysNameClients("127.0.0.1"));
        assertFalse(service.relaysNameClients("::1"));
        assertFalse(new ElbV2Service().relaysNameClients("172.17.0.1"));
    }

    @Test
    void twoLoadBalancersListenOnTheSamePortEachAtItsOwnAddresses() {
        LoadBalancer first = createLoadBalancer("first", "network");
        LoadBalancer second = createLoadBalancer("second", "network");

        Listener firstListener = createListener(first, "TCP", 443);
        Listener secondListener = createListener(second, "TCP", 443);

        assertEquals(List.of(new VpcAddressRelays.Forward(443, dedicatedPorts.get(firstListener.getListenerArn()))),
                forwardsOf(first, "subnet-a"));
        assertEquals(List.of(new VpcAddressRelays.Forward(443, dedicatedPorts.get(secondListener.getListenerArn()))),
                forwardsOf(second, "subnet-a"));
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(first, null));
        assertEquals(List.of("10.0.1.22", "10.0.1.23"), addresses.addresses(second, null));
    }

    @Test
    void aDeletedListenerLeavesTheNodesAtTheirAddresses() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        Listener listener = createListener(lb, "HTTP", 80);

        service.deleteListener(REGION, listener.getListenerArn());

        assertEquals(List.of(), forwardsOf(lb, "subnet-a"));
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
    }

    @Test
    void aListenerMovedToAnotherPortIsServedThere() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        Listener listener = createListener(lb, "HTTP", 80);

        service.modifyListener(REGION, listener.getListenerArn(), null, 8081, null, null, null, null);

        assertEquals(List.of(new VpcAddressRelays.Forward(8081, dedicatedPorts.get(listener.getListenerArn()))),
                forwardsOf(lb, "subnet-a"));
    }

    @Test
    void aDeletedLoadBalancerGivesItsAddressesBack() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        createListener(lb, "HTTP", 80);

        service.deleteLoadBalancer(REGION, lb.getLoadBalancerArn());

        assertEquals(List.of(), fixture.placements.all());
        assertTrue(fixture.leased.isEmpty());
        assertEquals(List.of(), addresses.addresses(lb, null));
    }

    @Test
    void purgingAnAccountRemovesTheNodesOfItsLoadBalancersAlone() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        createListener(lb, "HTTP", 80);
        List<String> before = addresses.addresses(lb, null);

        addresses.purgeAccount("222222222222");
        assertEquals(before, addresses.addresses(lb, null));
        addresses.purgeAccount(ACCOUNT);

        assertEquals(List.of(), fixture.placements.all());
        assertEquals(List.of(), addresses.addresses(lb, null));
    }

    @Test
    void aSubnetTheLoadBalancerLeavesLosesItsNodeAndAKeptOneStaysAtItsAddress() {
        LoadBalancer lb = createLoadBalancer("web", "application");

        service.setSubnets(REGION, lb.getLoadBalancerArn(), List.of("subnet-a", "subnet-c"));

        LoadBalancer moved = service.describeLoadBalancers(REGION, List.of(lb.getLoadBalancerArn()), null, null, null)
                .getFirst();
        assertEquals(List.of("10.0.1.20", "10.0.1.22"), nodeAddresses(moved));
        assertEquals(List.of("10.0.1.20", "10.0.1.22"), addresses.addresses(moved, null));
        assertTrue(fixture.placements.all().stream()
                .noneMatch(placement -> placement.relay().subnetId().equals("subnet-b")));
        assertFalse(fixture.leased.contains("10.0.1.21"));
    }

    @Test
    void aNodeIsServedAtThePrivateAddressOfItsSubnetMapping() {
        LoadBalancer lb = createWithPrivateAddress("10.0.1.50");
        assertEquals(List.of("10.0.1.50", "10.0.1.20"), nodeAddresses(lb));
        assertEquals(List.of("10.0.1.50", "10.0.1.20"), addresses.addresses(lb, null));

        createListener(lb, "TCP", 443);
        service.setSubnets(REGION, lb.getLoadBalancerArn(), SUBNETS);
        assertEquals(List.of("10.0.1.50", "10.0.1.20"), addresses.addresses(lb, null));

        service.setSubnets(REGION, lb.getLoadBalancerArn(), SUBNETS, privateAddress("10.0.1.51"), null);
        assertEquals(List.of("10.0.1.51", "10.0.1.20"), nodeAddresses(lb));
        assertEquals(List.of("10.0.1.51", "10.0.1.20"), addresses.addresses(lb, null));
        assertEquals(Set.of("10.0.1.51", "10.0.1.20"), fixture.leased);
        assertEquals(1, forwardsOf(lb, "subnet-a").size());
    }

    /** A node that an earlier version served elsewhere moves at the restart. */
    @Test
    void aRestartServesANodeAtThePrivateAddressOfItsSubnetMapping() {
        LoadBalancer lb = createLoadBalancer("static", "network");
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
        lb.getAvailabilityZones().getFirst().setPrivateIpv4Address("10.0.1.50");

        service.restorePersistedRuntime();

        assertEquals(List.of("10.0.1.50", "10.0.1.21"), addresses.addresses(lb, null));
    }

    /** As where the VPC's Docker network has another range than the VPC. The relay is not replaced each time. */
    @Test
    void aNodeWhosePrivateAddressTheNetworkCannotGiveKeepsTheOneItHas() {
        when(ec2.reserveVpcPrivateIp(anyString(), anyString(), anyString(), eq("10.0.1.50"))).thenReturn(false);
        LoadBalancer lb = createWithPrivateAddress("10.0.1.50");
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
        List<String> relays = List.copyOf(fixture.present);

        service.setSubnets(REGION, lb.getLoadBalancerArn(), SUBNETS);
        assertEquals(relays, fixture.present);

        createListener(lb, "TCP", 443);
        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
    }

    /** A rollback takes the address from the load balancer, but its node stays there: the next update gets it again. */
    @Test
    void aLoadBalancerIsGivenTheAddressItsNodeHas() {
        LoadBalancer lb = createWithPrivateAddress("10.0.1.50");
        service.restoreSubnetSnapshot(REGION, lb.getLoadBalancerArn(), SUBNETS, Map.of());
        assertNull(lb.getAvailabilityZones().getFirst().getPrivateIpv4Address());
        assertEquals(List.of("10.0.1.50", "10.0.1.20"), addresses.addresses(lb, null));

        service.setSubnets(REGION, lb.getLoadBalancerArn(), SUBNETS, privateAddress("10.0.1.50"), null);

        assertEquals("10.0.1.50", lb.getAvailabilityZones().getFirst().getPrivateIpv4Address());
        AwsException refusal = assertThrows(AwsException.class,
                () -> service.setSubnets(REGION, lb.getLoadBalancerArn(), SUBNETS, privateAddress("10.0.1.20"), null));
        assertEquals("ResourceInUse", refusal.getErrorCode());
    }

    @Test
    void anAddressThatANetworkInterfaceHasIsNotTakenByARelay() {
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        when(networks.needsNetwork(any())).thenReturn(true);
        service = serviceWithNetworks(networks);

        LoadBalancer lb = createWithPrivateAddress("10.0.1.50");

        assertEquals(List.of("10.0.1.20", "10.0.1.21"), addresses.addresses(lb, null));
    }

    private LoadBalancer createWithPrivateAddress(String address) {
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(ec2).runWithAddressesHeld(any());
        when(ec2.requireFreePrivateIp(eq(REGION), anyString(), anyString(), any())).thenAnswer(invocation -> {
            String asked = invocation.getArgument(2);
            if (fixture.leased.contains(asked) && !asked.equals(invocation.getArgument(3))) {
                throw new AwsException("InvalidIPAddress.InUse", "Address " + asked + " is in use.", 400);
            }
            return asked;
        });
        return service.createLoadBalancer(REGION, "static", "internal", "network", "ipv4", SUBNETS, List.of(),
                Map.of(), privateAddress(address));
    }

    private static Map<String, SubnetAddresses> privateAddress(String address) {
        return Map.of("subnet-a", new SubnetAddresses(null, address, null));
    }

    @Test
    void aNodesOwnNameResolvesToThatNodeAlone() {
        LoadBalancer lb = createLoadBalancer("web", "application");

        assertEquals(List.of("10.0.1.21"), addresses.addresses(lb, REGION + "b"));
        assertEquals(List.of(), addresses.addresses(lb, REGION + "z"));
    }

    @Test
    void theLoadBalancersNameResolvesToItsNodesForFlociDnsClients() {
        LoadBalancer lb = createLoadBalancer("web", "network");
        ElbV2DnsRecordSource dns = new ElbV2DnsRecordSource(service, addresses);

        assertEquals(Optional.of(DnsAnswer.records(List.of("10.0.1.20", "10.0.1.21"), 60)),
                dns.resolveAuthoritative(lb.getDnsName(), 1));
        assertEquals(Optional.of(DnsAnswer.records(List.of("10.0.1.20", "10.0.1.21"), 60)),
                dns.resolveAuthoritative(lb.getDnsName().toUpperCase() + ".", 1));
        assertEquals(Optional.of(DnsAnswer.records(List.of("10.0.1.21"), 60)),
                dns.resolveAuthoritative(REGION + "b." + lb.getDnsName(), 1));
        assertEquals(Optional.of(DnsAnswer.noData()), dns.resolveAuthoritative(lb.getDnsName(), 28));
        assertEquals(Optional.empty(), dns.resolveAuthoritative(REGION + "z." + lb.getDnsName(), 1));
        assertEquals(Optional.of(DnsAnswer.records(List.of("10.0.1.20", "10.0.1.21"), 60)),
                dns.resolveAliasTarget(lb.getDnsName(), lb.getCanonicalHostedZoneId(), 1, "192.0.2.10"));
    }

    @Test
    void aPrivateNameLeadsToTheNodes() {
        LoadBalancer lb = createLoadBalancer("web", "network");
        String name = "private." + lb.getDnsName();
        ElbV2DnsRecordSource dns = new ElbV2DnsRecordSource(service, null, config, null, addresses);
        when(config.services().elbv2().privateNameLabels()).thenReturn(Optional.empty());
        assertEquals(Optional.empty(), dns.resolve(name, 1, null), "without the setting");

        when(config.services().elbv2().privateNameLabels()).thenReturn(Optional.of(List.of("private")));

        assertEquals(Optional.of(DnsAnswer.records(List.of("10.0.1.20", "10.0.1.21"), 60)), dns.resolve(name, 1, null));
        assertEquals(Optional.of(DnsAnswer.noData()), dns.resolve(name, 28, null));
    }

    @Test
    void aGatewayLoadBalancerHasNoNodes() {
        LoadBalancer lb = createLoadBalancer("appliances", "gateway");

        assertEquals(List.of(), fixture.placements.all());
        assertTrue(nodeAddresses(lb).stream().allMatch(address -> address == null));
        assertEquals(Optional.empty(), new ElbV2DnsRecordSource(service, addresses)
                .resolveAuthoritative(lb.getDnsName(), 1));
    }

    @Test
    void withTheSettingOffNoNodeIsServedAndDockerIsNotAsked() {
        when(config.services().elbv2().addressesInVpc()).thenReturn(false);

        LoadBalancer lb = createLoadBalancer("web", "application");
        createListener(lb, "HTTP", 80);

        assertEquals(List.of(), fixture.placements.all());
        verify(dataPlane, never()).dedicatedPort(anyString(), any());
        verify(fixture.lifecycleManager, never()).getDockerClient();
        assertEquals(Optional.empty(), new ElbV2DnsRecordSource(service, addresses)
                .resolveAuthoritative(lb.getDnsName(), 1));
    }

    @Test
    void aSubnetWithNoAddressToGiveLeavesItsNodeUnservedAndTheLoadBalancerCreated() {
        doReturn(Optional.empty()).when(ec2).allocateVpcPrivateIp(ACCOUNT, REGION, "subnet-b");

        LoadBalancer lb = createLoadBalancer("web", "application");

        assertEquals("active", lb.getState());
        assertEquals(List.of("10.0.1.20"), addresses.addresses(lb, null));
        assertNull(lb.getAvailabilityZones().get(1).getNodeAddress());
    }

    @Test
    void aListenerWhoseSocketCannotStartIsLeftOutAndTheOthersAreServed() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        Listener broken = createListener(lb, "HTTP", 80);
        doAnswer(call -> {
            throw new IllegalStateException("no port");
        }).when(dataPlane).dedicatedPort(eq(broken.getListenerArn()), any());

        Listener served = createListener(lb, "HTTP", 8080);

        assertEquals(List.of(new VpcAddressRelays.Forward(8080, dedicatedPorts.get(served.getListenerArn()))),
                forwardsOf(lb, "subnet-a"));
    }

    @Test
    void replacingTheCertificateRestoresAnUnservedTlsListenerOnEachNode() {
        LoadBalancer lb = createLoadBalancer("saved", "network");
        Listener listener = service.createListener(REGION, lb.getLoadBalancerArn(), "TLS", 8443, null,
                List.of("old"), List.of(), List.of(), Map.of());
        String arn = listener.getListenerArn();
        // Older versions could persist a TLS listener without a default certificate.
        listener.setDefaultCertificate(null);
        addresses.stopManagedContainers();
        doAnswer(call -> listener.getDefaultCertificate() == null ? -1 : dedicatedPorts.get(arn))
                .when(dataPlane).dedicatedPort(eq(arn), any());
        service.restorePersistedRuntime();
        assertEquals(List.of(), forwardsOf(lb, "subnet-a"));

        service.modifyListener(REGION, arn, null, null, null, List.of("replacement"), null, null);

        for (String subnet : SUBNETS) {
            assertEquals(List.of(new VpcAddressRelays.Forward(8443, dedicatedPorts.get(arn))), forwardsOf(lb, subnet));
        }
    }

    @Test
    void aRestartServesEachNodeAgainAtTheAddressItHad() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        Listener listener = createListener(lb, "HTTP", 80);
        lb.getAvailabilityZones().get(0).setNodeAddress("10.0.1.40");
        addresses.stopManagedContainers();

        service.restorePersistedRuntime();

        assertEquals(List.of("10.0.1.40", "10.0.1.21"), addresses.addresses(lb, null));
        assertEquals(List.of(new VpcAddressRelays.Forward(80, dedicatedPorts.get(listener.getListenerArn()))),
                forwardsOf(lb, "subnet-a"));
    }

    @Test
    void aRestartRemovesTheRelaysAnEarlierFlociKeptForALoadBalancerThatIsGone() {
        LoadBalancer lb = createLoadBalancer("web", "application");
        doThrow(new IllegalStateException("daemon down")).when(fixture.lifecycleManager)
                .removeIfExistsStrict(any(String.class));
        service.deleteLoadBalancer(REGION, lb.getLoadBalancerArn());
        assertEquals(2, fixture.placements.all().size());
        doAnswer(call -> fixture.present.remove(call.<String>getArgument(0))).when(fixture.lifecycleManager)
                .removeIfExistsStrict(any(String.class));
        ElbV2Service restarted = newService(new ElbV2LoadBalancerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                mock(DockerHostResolver.class), fixture.relays(ElbV2LoadBalancerAddresses.SERVICE, null),
                fixture.placements));

        restarted.restorePersistedRuntime();

        assertEquals(List.of(), fixture.placements.all());
    }

    @Test
    void aSubnetTheLoadBalancerKeepsKeepsItsNodeAddressWhileTheNodeIsNotServed() {
        when(config.services().elbv2().addressesInVpc()).thenReturn(false);
        LoadBalancer lb = createLoadBalancer("web", "application");
        lb.getAvailabilityZones().get(0).setNodeAddress("10.0.1.40");

        service.setSubnets(REGION, lb.getLoadBalancerArn(), List.of("subnet-a", "subnet-c"));

        assertEquals("10.0.1.40", lb.getAvailabilityZones().get(0).getNodeAddress());
        assertNull(lb.getAvailabilityZones().get(1).getNodeAddress());
    }

    @Test
    void aRestartWithTheSettingOffAndNothingWrittenDownAsksDockerNothing() {
        when(config.services().elbv2().addressesInVpc()).thenReturn(false);

        service.restorePersistedRuntime();

        verify(fixture.lifecycleManager, never()).getDockerClient();
    }

    @Test
    void theSubnetsALoadBalancerLeftAreThoseItNoLongerNames() {
        assertEquals(Set.of("subnet-b"), ElbV2LoadBalancerAddresses.subnetsLeft(
                List.of(zone("subnet-a"), zone("subnet-b")), List.of(zone("subnet-a"), zone("subnet-c"))));
    }

    private ElbV2Service newService(ElbV2LoadBalancerAddresses nodeAddresses) {
        ElbV2Service created = new ElbV2Service(nodeAddresses);
        created.dataPlane = dataPlane;
        created.healthChecker = mock(ElbV2HealthChecker.class);
        created.regionResolver = new RegionResolver(REGION, ACCOUNT);
        created.ec2Service = ec2;
        return created;
    }

    private LoadBalancer createLoadBalancer(String name, String type) {
        return service.createLoadBalancer(REGION, name, "internal", type, "ipv4", SUBNETS, List.of(), Map.of());
    }

    private Listener createListener(LoadBalancer lb, String protocol, int port) {
        return service.createListener(REGION, lb.getLoadBalancerArn(), protocol, port, null, null, List.of(),
                List.of(), Map.of());
    }

    private static List<String> nodeAddresses(LoadBalancer lb) {
        return lb.getAvailabilityZones().stream().map(AvailabilityZone::getNodeAddress).toList();
    }

    private List<VpcAddressRelays.Forward> forwardsOf(LoadBalancer lb, String subnetId) {
        String relayId = ElbV2LoadBalancerAddresses.relayId(lb.getLoadBalancerArn(), subnetId);
        return fixture.placements.all().stream()
                .filter(placement -> placement.relay().id().equals(relayId))
                .map(placement -> placement.relay().forwards())
                .findFirst().orElseThrow();
    }

    private void stubSubnets() {
        when(ec2.supplyWithSubnetReferencesHeld(anyString(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        Map<String, Subnet> subnets = Map.of("subnet-a", subnet("subnet-a", REGION + "a"),
                "subnet-b", subnet("subnet-b", REGION + "b"), "subnet-c", subnet("subnet-c", REGION + "c"));
        subnets.forEach((id, subnet) -> {
            when(ec2.requireSubnet(REGION, id)).thenReturn(subnet);
            when(ec2.describeSubnets(REGION, List.of(id), Map.of())).thenReturn(List.of(subnet));
            when(ec2.describeSubnetsForNewResources(REGION, List.of(id))).thenReturn(List.of(subnet));
        });
        List<Subnet> first = List.of(subnets.get("subnet-a"), subnets.get("subnet-b"));
        List<Subnet> second = List.of(subnets.get("subnet-a"), subnets.get("subnet-c"));
        when(ec2.describeSubnets(REGION, SUBNETS, Map.of())).thenReturn(first);
        when(ec2.describeSubnetsForNewResources(REGION, SUBNETS)).thenReturn(first);
        when(ec2.describeSubnets(REGION, List.of("subnet-a", "subnet-c"), Map.of())).thenReturn(second);
        when(ec2.describeSubnetsForNewResources(REGION, List.of("subnet-a", "subnet-c"))).thenReturn(second);
    }

    private static Subnet subnet(String subnetId, String availabilityZone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setAvailabilityZone(availabilityZone);
        subnet.setVpcId("vpc-a");
        subnet.setCidrBlock("10.0.1.0/24");
        return subnet;
    }

    private static AvailabilityZone zone(String subnetId) {
        AvailabilityZone zone = new AvailabilityZone();
        zone.setSubnetId(subnetId);
        return zone;
    }
}
