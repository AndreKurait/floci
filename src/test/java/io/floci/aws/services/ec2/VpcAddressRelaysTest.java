package io.floci.aws.services.ec2;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.SocatProxyPreface;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.testing.SideBySideStops;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An endpoint served at its own address in a subnet, by a relay container EC2 leases the address for. */
class VpcAddressRelaysTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private Ec2Service ec2;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerBuilder.Builder builder;
    private VpcRelayFixture fixture;
    private VpcAddressRelays relays;

    @BeforeEach
    void setUp() {
        ec2 = mock(Ec2Service.class);
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId("vpc-1");
        subnet.setCidrBlock("10.0.1.0/24");
        when(ec2.describeSubnets(REGION, List.of("subnet-1"), Map.of())).thenReturn(List.of(subnet));
        fixture = new VpcRelayFixture(ec2);
        lifecycleManager = fixture.lifecycleManager;
        builder = fixture.builder;
        relays = fixture.relays("test-endpoint", "floci-net");
    }

    @Test
    void aRelayListensOnTheEndpointPortAtItsAddressAndForwardsToTheTarget() {
        assertEquals("10.0.1.20", relays.serve(relay("ep1", 5432, 7001), null));

        verify(builder).withEntrypoint(List.of("socat"));
        verify(builder).withCmd(List.of("TCP-LISTEN:5432,fork,reuseaddr,nodelay,backlog=4096",
                "TCP:host.docker.internal:7001,nodelay"));
        verify(builder).withDockerNetwork(Optional.of("floci-net"));
        verify(builder).withHostDockerInternalOnLinux();
        verify(ec2).attachContainerToVpc(ACCOUNT, REGION, "vpc-1", "subnet-1", "relay-1", "10.0.1.20");
        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
        assertTrue(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
        assertTrue(relays.holdsVpc(ACCOUNT, REGION, "vpc-1"));
    }

    // Catches: a relay that also routes, so a container in its VPC reaches its target's network through it.
    @Test
    void aRelayRoutesNothingBetweenItsTwoNetworks() {
        relays.serve(relay("ep1", 5432, 7001), null);

        verify(builder).withNetworkSysctl("net.ipv4.ip_forward", "0");
    }

    // Catches: a relay whose targets are on a backend network started on another, refused by it for want of its member
    // label, or making the network before any relay needs it.
    @Test
    void aRelayToABackendJoinsTheNetworkNamedAsItStartsWithTheLabelsThatNeeds() {
        AtomicInteger asked = new AtomicInteger();
        VpcAddressRelays toBackends = new VpcAddressRelays(
                new VpcContainerLeases(ec2, "Test endpoint", fixture.lifecycleManager::getDockerClient),
                fixture.containerBuilder, lifecycleManager, fixture.config, "test-endpoint", "alpine/socat", () -> {
                    asked.incrementAndGet();
                    return "backend-net";
                }, Map.of("member", "test"), fixture.placements, VpcAddressRelayRoutes.none());
        toBackends.recoverAll();
        assertEquals(0, asked.get());

        toBackends.serve(relay("ep1", 5432, 7001), null);

        verify(builder).withDockerNetwork(Optional.of("backend-net"));
        verify(builder).withLabels(argThat(labels -> "test".equals(labels.get("member"))
                && "test-endpoint".equals(labels.get(ContainerStorageHelper.SERVICE_LABEL))));
    }

    @Test
    void aSubnetEc2DoesNotHaveIsNotKnown() {
        assertTrue(relays.knowsSubnet(ACCOUNT, REGION, "subnet-1"));
        assertFalse(relays.knowsSubnet(ACCOUNT, REGION, "subnet-unknown"));
        assertFalse(relays.knowsSubnet(ACCOUNT, REGION, null));
    }

    @Test
    void aRelayOfSeveralPortsListensOnEachAtItsOneAddress() {
        assertEquals("10.0.1.20", relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001),
                new VpcAddressRelays.Forward(443, 7002)), null));

        verify(builder).withEntrypoint(List.of("sh", "-c"));
        verify(builder).withCmd(List.of("socat \"${1}\" \"${2}\" & socat \"${3}\" \"${4}\" & wait", "sh",
                "TCP-LISTEN:80,fork,reuseaddr,nodelay,backlog=4096", "TCP:host.docker.internal:7001,nodelay",
                "TCP-LISTEN:443,fork,reuseaddr,nodelay,backlog=4096", "TCP:host.docker.internal:7002,nodelay"));
        verify(ec2).attachContainerToVpc(ACCOUNT, REGION, "vpc-1", "subnet-1", "relay-1", "10.0.1.20");
        assertTrue(relays.targetsPort(7001));
        assertTrue(relays.targetsPort(7002));
        assertFalse(relays.targetsPort(80));
    }

    // Catches: a port with a target of its own forwarded to the relay's other target.
    @Test
    void aPortCanHaveATargetOfItsOwn() {
        VpcAddressRelays.Forward elsewhere = new VpcAddressRelays.Forward(9098, 7002, "172.30.0.2");
        relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001), elsewhere), null);
        verify(builder).withCmd(List.of("socat \"${1}\" \"${2}\" & socat \"${3}\" \"${4}\" & wait", "sh",
                "TCP-LISTEN:80,fork,reuseaddr,nodelay,backlog=4096", "TCP:host.docker.internal:7001,nodelay",
                "TCP-LISTEN:9098,fork,reuseaddr,nodelay,backlog=4096", "TCP:172.30.0.2:7002,nodelay"));

        relays.serve(relay("lb2", elsewhere), null);
        verify(builder).withCmd(List.of("TCP-LISTEN:9098,fork,reuseaddr,nodelay,backlog=4096",
                "TCP:172.30.0.2:7002,nodelay"));
    }

    // Catches: a relay that hides its clients from a target that reads their names, or one that names them to a target
    // of another service, whose server takes the preface for the client's first bytes.
    @Test
    void onlyAPortThatNamesItsClientsPrecedesTheirConnectionsWithAPreface() {
        relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001, null, true),
                new VpcAddressRelays.Forward(443, 7002)), null);

        verify(builder).withEntrypoint(List.of("sh", "-c"));
        verify(builder).withCmd(List.of("printf '%s' \"${1}\" > /tmp/floci-preface.sh; "
                        + "FLOCI_RELAY_TARGET=\"${4}\" socat \"${3}\" \"${2}\" & socat \"${5}\" \"${6}\" & wait", "sh",
                SocatProxyPreface.script("\"$FLOCI_RELAY_TARGET\""),
                "EXEC:'sh /tmp/floci-preface.sh',nofork",
                "TCP-LISTEN:80,fork,reuseaddr,nodelay,backlog=4096", "TCP:host.docker.internal:7001,nodelay",
                "TCP-LISTEN:443,fork,reuseaddr,nodelay,backlog=4096", "TCP:host.docker.internal:7002,nodelay"));
    }

    // Catches: a server that believes the preface of a container that is none of its relays, or refuses the first
    // connections of one that is, as those come while Docker still answers the start.
    @Test
    void aRelayNamesItsClientsToItsTargetFromBeforeItStartsUntilItIsRemoved() {
        List<Boolean> beforeTheStart = new ArrayList<>();
        doAnswer(invocation -> {
            invocation.<Consumer<String>>getArgument(1).accept("relay-1");
            beforeTheStart.add(relays.namesClientsTo("relay-1", 7001));
            fixture.present.add("relay-1");
            return new ContainerLifecycleManager.ContainerInfo("relay-1", Map.of());
        }).when(lifecycleManager).createAndStart(any(ContainerSpec.class), any(Consumer.class));

        relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001, null, true),
                new VpcAddressRelays.Forward(443, 7002)), null);

        assertEquals(List.of(true), beforeTheStart);
        assertTrue(relays.anyTo(7001));
        assertTrue(relays.anyTo(7002));
        assertFalse(relays.anyTo(80));
        assertTrue(relays.namesClientsTo("relay-1", 7001));
        assertFalse(relays.namesClientsTo("relay-1", 7002), "that port's target reads no preface");
        assertFalse(relays.namesClientsTo("relay-1", 80));
        assertFalse(relays.namesClientsTo("another", 7001));
        assertTrue(relays.namesClientsAt("10.0.1.20", 7001));
        assertFalse(relays.namesClientsAt("10.0.1.20", 7002));
        assertFalse(relays.namesClientsAt("172.18.0.9", 7001), "the relay's address on another network");

        relays.stop("lb1");

        assertFalse(relays.anyTo(7001));
        assertFalse(relays.namesClientsTo("relay-1", 7001));
        assertFalse(relays.namesClientsAt("10.0.1.20", 7001));
    }

    @Test
    void aRelayThatDidNotStartNamesNoClients() {
        doAnswer(invocation -> {
            invocation.<Consumer<String>>getArgument(1).accept("relay-x");
            throw new IllegalStateException("start refused");
        }).when(lifecycleManager).createAndStart(any(ContainerSpec.class), any(Consumer.class));

        assertThrows(IllegalStateException.class, () -> relays.serve(
                relay("lb1", new VpcAddressRelays.Forward(80, 7001, null, true)), null));

        assertFalse(relays.namesClientsTo("relay-x", 7001));
    }

    // Catches: a relay kept that sends no preface to a target that waits for one.
    @Test
    void aRelayThatHidItsClientsIsReplacedByOneThatNamesThem() {
        relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001)), null);

        assertEquals("10.0.1.20",
                relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001, null, true)), null));

        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        assertTrue(relays.namesClientsTo("relay-2", 7001));
    }

    @Test
    void aRelayOfNoPortHoldsItsAddressWithNothingListening() {
        assertEquals("10.0.1.20", relays.serve(relay("lb1"), null));

        verify(builder).withEntrypoint(List.of("tail"));
        verify(builder).withCmd(List.of("-f", "/dev/null"));
        assertEquals(Optional.of("10.0.1.20"), relays.address("lb1"));
        assertTrue(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
    }

    @Test
    void anotherSetOfPortsReplacesTheRelayAtItsAddress() {
        relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001)), null);

        assertEquals("10.0.1.20", relays.serve(relay("lb1", new VpcAddressRelays.Forward(80, 7001),
                new VpcAddressRelays.Forward(443, 7002)), null));

        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        verify(ec2).attachContainerToVpc(ACCOUNT, REGION, "vpc-1", "subnet-1", "relay-2", "10.0.1.20");
        assertTrue(relays.targetsPort(7002));
    }

    @Test
    void aRelayWrittenDownWithASinglePortIsReadAsOneForward() throws Exception {
        ObjectMapper mapper = StorageJson.mapper();
        String written = "{\"relay\":{\"id\":\"ep1\",\"accountId\":\"" + ACCOUNT + "\",\"region\":\"" + REGION
                + "\",\"vpcId\":\"vpc-1\",\"subnetId\":\"subnet-1\",\"port\":5432,"
                + "\"targetHost\":\"host.docker.internal\",\"targetPort\":7001,\"name\":\"endpoint ep1\"},"
                + "\"address\":\"10.0.1.20\"}";

        VpcAddressRelays.Placement placement = mapper.readValue(written, VpcAddressRelays.Placement.class);

        assertEquals(new VpcAddressRelays.Placement(relay("ep1", 5432, 7001), "10.0.1.20"), placement);
    }

    @Test
    void aRelayOfSeveralPortsReadsBackAsItWasWritten() throws Exception {
        ObjectMapper mapper = StorageJson.mapper();
        VpcAddressRelays.Placement placement = new VpcAddressRelays.Placement(relay("lb1",
                new VpcAddressRelays.Forward(80, 7001), new VpcAddressRelays.Forward(443, 7002, "172.30.0.2"),
                new VpcAddressRelays.Forward(8443, 7003, null, true)), "10.0.1.20");

        assertEquals(placement, mapper.readValue(mapper.writeValueAsString(placement),
                VpcAddressRelays.Placement.class));
        assertEquals(new VpcAddressRelays.Forward(80, 7001), mapper.readValue("{\"port\":80,\"targetPort\":7001}",
                VpcAddressRelays.Forward.class), "one written down before a port could have its own target");
        assertEquals(new VpcAddressRelays.Placement(relay("lb1"), "10.0.1.21"), mapper.readValue(
                mapper.writeValueAsString(new VpcAddressRelays.Placement(relay("lb1"), "10.0.1.21")),
                VpcAddressRelays.Placement.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void storedPlacementsAreKeptByTheRelaysAccountAndId() {
        AccountAwareStorageBackend<VpcAddressRelays.Placement> store = mock(AccountAwareStorageBackend.class);
        VpcAddressRelays.Placements placements = VpcAddressRelays.Placements.stored(store);
        VpcAddressRelays.Placement placement = new VpcAddressRelays.Placement(relay("ep1", 5432, 7001), "10.0.1.20");
        when(store.scanAllAccounts()).thenReturn(List.of(placement));

        placements.put(placement);
        placements.remove(placement);

        verify(store).putForAccount(ACCOUNT, "ep1", placement);
        verify(store).deleteForAccount(ACCOUNT, "ep1");
        assertEquals(List.of(placement), placements.all());
    }

    @Test
    void aSameNamedContainerLeftBehindIsRemovedBeforeTheRelayStarts() {
        relays.serve(relay("ep1", 5432, 7001), null);

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeIfExistsStrict(relays.containerName("ep1"));
        order.verify(lifecycleManager).createAndStart(any(ContainerSpec.class), any(Consumer.class));
        verify(builder).withName(relays.containerName("ep1"));
    }

    @Test
    void aRelayServingTheEndpointTheSameWayIsKept() {
        relays.serve(relay("ep1", 5432, 7001), null);

        assertEquals("10.0.1.20", relays.serve(relay("ep1", 5432, 7001), null));

        verify(lifecycleManager, times(1)).createAndStart(any(ContainerSpec.class), any(Consumer.class));
    }

    @Test
    void aRelayThatIsGoneIsStartedAgainAtItsAddress() {
        relays.serve(relay("ep1", 5432, 7001), null);
        fixture.present.remove("relay-1");

        assertEquals("10.0.1.20", relays.serve(relay("ep1", 5432, 7001), null));

        verify(lifecycleManager, times(2)).createAndStart(any(ContainerSpec.class), any(Consumer.class));
        verify(ec2).attachContainerToVpc(ACCOUNT, REGION, "vpc-1", "subnet-1", "relay-2", "10.0.1.20");
    }

    @Test
    void aRelayToAnotherTargetReplacesTheOldOneAtItsAddress() {
        relays.serve(relay("ep1", 5432, 7001), null);

        assertEquals("10.0.1.20", relays.serve(relay("ep1", 5432, 7002), null));

        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        verify(ec2).releaseVpcPrivateIp(ACCOUNT, REGION, "subnet-1", "10.0.1.20");
        verify(ec2).attachContainerToVpc(ACCOUNT, REGION, "vpc-1", "subnet-1", "relay-2", "10.0.1.20");
        verify(builder).withCmd(List.of("TCP-LISTEN:5432,fork,reuseaddr,nodelay,backlog=4096",
                "TCP:host.docker.internal:7002,nodelay"));
    }

    @Test
    void anEndpointIsServedAgainAtThePreferredAddressItHeldBefore() {
        assertEquals("10.0.1.31", relays.serve(relay("ep1", 5432, 7001), "10.0.1.31"));

        verify(ec2, never()).allocateVpcPrivateIp(any(), any(), any());
    }

    @Test
    void aSubnetWithNoAddressToGiveServesNothing() {
        doReturn(Optional.empty()).when(ec2).allocateVpcPrivateIp(ACCOUNT, REGION, "subnet-1");

        assertThrows(IllegalStateException.class, () -> relays.serve(relay("ep1", 5432, 7001), null));

        assertEquals(Optional.empty(), relays.address("ep1"));
        assertFalse(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
    }

    @Test
    void aRelayThatDoesNotStartGivesItsAddressBack() {
        doAnswer(invocation -> {
            invocation.<Consumer<String>>getArgument(1).accept("relay-x");
            throw new IllegalStateException("start refused");
        }).when(lifecycleManager).createAndStart(any(ContainerSpec.class), any(Consumer.class));

        assertThrows(IllegalStateException.class, () -> relays.serve(relay("ep1", 5432, 7001), null));

        verify(ec2).releaseVpcPrivateIp(ACCOUNT, REGION, "subnet-1", "10.0.1.20");
        assertFalse(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
        assertEquals(Optional.empty(), relays.address("ep1"));
        assertEquals(List.of(), fixture.placements.all());
    }

    @Test
    void aRelayThatMayHaveStartedAndCouldNotBeRemovedIsStoppedAndStaysTrackedUntilAStopRemovesIt() {
        doAnswer(invocation -> {
            invocation.<Consumer<String>>getArgument(1).accept("relay-x");
            fixture.present.add("relay-x");
            throw new IllegalStateException("start reply lost");
        }).when(lifecycleManager).createAndStart(any(ContainerSpec.class), any(Consumer.class));
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-x");

        assertThrows(IllegalStateException.class, () -> relays.serve(relay("ep1", 5432, 7001), null));

        verify(lifecycleManager).stop("relay-x", 0);
        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
        assertTrue(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));

        doAnswer(invocation -> fixture.present.remove(invocation.<String>getArgument(0)))
                .when(lifecycleManager).removeIfExistsStrict("relay-x");
        relays.stop("ep1");

        assertEquals(Optional.empty(), relays.address("ep1"));
        verify(ec2).releaseVpcPrivateIp(ACCOUNT, REGION, "subnet-1", "10.0.1.20");
    }

    @Test
    void aServedRelayIsWrittenDownUntilAStopRemovesIt() {
        relays.serve(relay("ep1", 5432, 7001), null);

        assertEquals(1, fixture.placements.all().size());
        assertTrue(relays.targetsPort(7001));

        relays.stop("ep1");

        assertEquals(List.of(), fixture.placements.all());
        assertFalse(relays.targetsPort(7001));
    }

    @Test
    void aRelayDockerDidNotRemoveStaysWrittenDownAndKeepsItsTargetPortTaken() {
        relays.serve(relay("ep1", 5432, 7001), null);
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-1");

        assertThrows(IllegalStateException.class, () -> relays.stop("ep1"));

        assertTrue(relays.targetsPort(7001));
    }

    @Test
    void aRestartRemovesTheRelaysAnEarlierFlociWroteDown() {
        relays.serve(relay("ep1", 5432, 7001), null);
        VpcAddressRelays restarted = fixture.relays("test-endpoint", "floci-net");
        clearInvocations(lifecycleManager);

        restarted.recoverAll();

        verify(lifecycleManager).removeIfExistsStrict(restarted.containerName("ep1"));
        assertEquals(List.of(), fixture.placements.all());
        assertFalse(restarted.targetsPort(7001));
    }

    @Test
    void aRelayARestartCannotRemoveIsHeldWithItsAddressUntilAStopRemovesIt() {
        relays.serve(relay("ep1", 5432, 7001), null);
        fixture.leased.clear();
        VpcAddressRelays restarted = fixture.relays("test-endpoint", "floci-net");
        String name = restarted.containerName("ep1");
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict(name);

        restarted.recoverAll();

        assertEquals(Optional.of("10.0.1.20"), restarted.address("ep1"));
        assertTrue(fixture.leased.contains("10.0.1.20"));
        assertTrue(restarted.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
        assertTrue(restarted.targetsPort(7001));

        doAnswer(invocation -> null).when(lifecycleManager).removeIfExistsStrict(name);
        restarted.stop("ep1");

        assertEquals(Optional.empty(), restarted.address("ep1"));
        assertFalse(fixture.leased.contains("10.0.1.20"));
        assertFalse(restarted.targetsPort(7001));
    }

    // Catches: a relay an earlier Floci left, which Docker does not confirm removed, kept forwarding to that Floci's
    // target while it holds its address.
    @Test
    void aRelayARestartCannotRemoveIsStoppedSoItForwardsNothing() {
        relays.serve(relay("ep1", 5432, 7001), null);
        fixture.leased.clear();
        VpcAddressRelays restarted = fixture.relays("test-endpoint", "floci-net");
        String name = restarted.containerName("ep1");
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict(name);
        when(lifecycleManager.stop(name, 0)).thenReturn(true);

        restarted.recoverAll();

        InOrder order = inOrder(lifecycleManager, ec2);
        order.verify(lifecycleManager).stop(name, 0);
        order.verify(ec2).reserveVpcPrivateIp(ACCOUNT, REGION, "subnet-1", "10.0.1.20");
        assertEquals(Optional.of("10.0.1.20"), restarted.address("ep1"));
    }

    // Catches: a relay Docker does not confirm removed as its endpoint stops, or as another relay replaces it, kept
    // forwarding while it stays tracked.
    @Test
    void aRelayDockerDidNotRemoveIsStoppedSoItForwardsNothing() {
        relays.serve(relay("ep1", 5432, 7001), null);
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-1");

        assertThrows(IllegalStateException.class, () -> relays.stop("ep1"));
        verify(lifecycleManager).stop("relay-1", 0);

        assertThrows(IllegalStateException.class, () -> relays.serve(relay("ep1", 5432, 7002), null));
        verify(lifecycleManager, times(2)).stop("relay-1", 0);
        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
    }

    @Test
    void aRestartRemovesARelayOfThisFlociThatWasNeverWrittenDown() {
        Container survivor = new Container();
        Map<String, String> labels = Map.of("io.floci.service", "test-endpoint",
                "io.floci.resource-id", "ep-lost", "io.floci.owner", "4566");
        setField(survivor, "id", "relay-lost");
        setField(survivor, "labels", labels);
        when(fixture.docker.listContainersCmd().withShowAll(true).withLabelFilter(any(Map.class)).exec())
                .thenReturn(List.of(survivor));

        fixture.relays("test-endpoint", "floci-net").recoverAll();

        verify(lifecycleManager).removeIfExistsStrict("relay-lost");
        verify(lifecycleManager, never()).stop(anyString(), anyInt());

        // Catches: one Docker does not remove left forwarding to what an earlier Floci ran.
        doThrow(new IllegalStateException("Docker is busy")).when(lifecycleManager).removeIfExistsStrict("relay-lost");
        fixture.relays("test-endpoint", "floci-net").recoverAll();
        verify(lifecycleManager).stop("relay-lost", 0);
    }

    @Test
    void stoppingAnEndpointNeverServedAndNeverWrittenDownAsksDockerNothing() {
        relays.stop("never");

        verify(lifecycleManager, never()).removeIfExistsStrict(any(String.class));
    }

    @Test
    void stoppingAnEndpointRemovesItsRelayAndGivesTheAddressBack() {
        relays.serve(relay("ep1", 5432, 7001), null);

        relays.stop("ep1");

        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        verify(ec2).releaseVpcPrivateIp(ACCOUNT, REGION, "subnet-1", "10.0.1.20");
        assertEquals(Optional.empty(), relays.address("ep1"));
        assertFalse(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
    }

    @Test
    void aRelayDockerDidNotRemoveStaysTrackedWithItsAddressUntilALaterStopRemovesIt() {
        relays.serve(relay("ep1", 5432, 7001), null);
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-1");

        assertThrows(IllegalStateException.class, () -> relays.stop("ep1"));

        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
        assertTrue(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
        verify(ec2, never()).releaseVpcPrivateIp(any(), any(), any(), any());

        doAnswer(invocation -> fixture.present.remove(invocation.<String>getArgument(0)))
                .when(lifecycleManager).removeIfExistsStrict("relay-1");
        relays.stop("ep1");

        assertEquals(Optional.empty(), relays.address("ep1"));
        verify(ec2).releaseVpcPrivateIp(ACCOUNT, REGION, "subnet-1", "10.0.1.20");
    }

    @Test
    void anEndpointWhoseOldRelayDockerDidNotRemoveIsNotServedAgain() {
        relays.serve(relay("ep1", 5432, 7001), null);
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-1");

        assertThrows(IllegalStateException.class, () -> relays.serve(relay("ep1", 5432, 7002), null));

        verify(lifecycleManager, times(1)).createAndStart(any(ContainerSpec.class), any(Consumer.class));
        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
    }

    @Test
    void stoppingEveryRelayCarriesOnPastOneDockerDidNotRemove() {
        relays.serve(relay("ep1", 5432, 7001), null);
        relays.serve(relay("ep2", 5432, 7002), null);
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-1");

        relays.stopAll();

        verify(lifecycleManager).removeIfExistsStrict("relay-2");
        assertEquals(Optional.empty(), relays.address("ep2"));
        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
    }

    @Test
    void stoppingEveryRelayRemovesEachOne() {
        relays.serve(relay("ep1", 5432, 7001), null);
        relays.serve(relay("ep2", 5432, 7002), null);
        SideBySideStops stops = new SideBySideStops(2);
        for (String container : List.of("relay-1", "relay-2")) {
            doAnswer(stop -> {
                stops.answer(stop);
                return fixture.present.remove(container);
            }).when(lifecycleManager).removeIfExistsStrict(container);
        }

        relays.stopAll();

        stops.assertBegunTogether();
        verify(lifecycleManager).removeIfExistsStrict("relay-1");
        verify(lifecycleManager).removeIfExistsStrict("relay-2");
        assertFalse(relays.holdsSubnet(ACCOUNT, REGION, "subnet-1"));
    }

    @Test
    void stoppingAnAccountsRelaysLeavesAnotherAccountsAndFailsWhileOneIsNotConfirmedRemoved() {
        relays.serve(relay("ep1", 5432, 7001), null);
        relays.serve(relay("ep2", 5432, 7002), null);
        doThrow(new IllegalStateException("daemon down")).when(lifecycleManager).removeIfExistsStrict("relay-1");

        relays.stopAll("222222222222");
        assertEquals(2, fixture.placements.all().size());

        assertThrows(IllegalStateException.class, () -> relays.stopAll(ACCOUNT));
        assertEquals(Optional.of("10.0.1.20"), relays.address("ep1"));
        assertEquals(Optional.empty(), relays.address("ep2"));

        doAnswer(invocation -> fixture.present.remove(invocation.<String>getArgument(0)))
                .when(lifecycleManager).removeIfExistsStrict("relay-1");
        relays.stopAll(ACCOUNT);
        assertEquals(List.of(), fixture.placements.all());
    }

    @Test
    void stoppingAnEndpointNoRelayServesRemovesNothing() {
        relays.stop("unknown");
        relays.stop(null);

        verify(lifecycleManager, never()).removeIfExistsStrict(any(String.class));
        verify(ec2, never()).releaseVpcPrivateIp(any(), any(), any(), any());
    }

    private static VpcAddressRelays.Relay relay(String id, int port, int targetPort) {
        return new VpcAddressRelays.Relay(id, ACCOUNT, REGION, "vpc-1", "subnet-1", port,
                "host.docker.internal", targetPort, "endpoint " + id);
    }

    private static VpcAddressRelays.Relay relay(String id, VpcAddressRelays.Forward... forwards) {
        return new VpcAddressRelays.Relay(id, ACCOUNT, REGION, "vpc-1", "subnet-1", List.of(forwards),
                "host.docker.internal", "load balancer " + id);
    }

    private static void setField(Container container, String name, Object value) {
        try {
            Field field = Container.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(container, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
