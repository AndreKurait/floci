package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.stubbing.Answer;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A transit gateway's router follows its attachments, associations, propagations and static routes, and each change
 * programs again the VPC tables that route to the gateway; a VPC route to the gateway goes through the router's address
 * on the table's VPC network, and is a blackhole once the gateway has no attachment there.
 */
class Ec2TransitGatewayRoutersTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final TransitGatewayRouters routers = mock(TransitGatewayRouters.class);
    private final List<String> programmed = new CopyOnWriteArrayList<>();
    private Ec2Service service;
    private String vpcA;
    private String vpcB;
    private String subnetA;
    private String subnetB;
    private String tableA;
    private String gateway;
    private String defaultTable;

    @BeforeEach
    void setUp() {
        when(routers.enabled()).thenReturn(true);
        when(routers.ensure(anyString(), any())).thenReturn(true);
        when(routers.address(anyString(), any(), anyString(), anyString())).thenReturn(Optional.empty());
        service = Ec2ServiceFixtures.mockModeService(storage);
        service.setTransitGatewayRouters(routers);
        vpcA = service.createVpc(REGION, "10.81.0.0/16", false).getVpcId();
        vpcB = service.createVpc(REGION, "10.82.0.0/16", false).getVpcId();
        subnetA = service.createSubnet(REGION, vpcA, "10.81.1.0/24", REGION + "a").getSubnetId();
        subnetB = service.createSubnet(REGION, vpcB, "10.82.1.0/24", REGION + "a").getSubnetId();
        tableA = service.createRouteTable(REGION, vpcA).getRouteTableId();
        TransitGateway created = service.createTransitGateway(REGION, "hub", null, List.of());
        gateway = created.getTransitGatewayId();
        defaultTable = created.getOptions().getAssociationDefaultRouteTableId();
    }

    @Test
    void theRouterFollowsTheGatewaysAttachmentsAndRoutes() throws Exception {
        String attachA = attach(vpcA, subnetA);
        String attachB = attach(vpcB, subnetB);
        String other = service.createTransitGatewayRouteTable(REGION, gateway, List.of())
                .getTransitGatewayRouteTableId();
        service.createTransitGatewayRoute(REGION, other, "10.99.0.0/16", null, true);
        service.createTransitGatewayRoute(REGION, defaultTable, "10.81.5.0/24", attachB, false);
        service.awaitRouterUpdates();

        // Associated with the default table and propagating into it, as the gateway's defaults ask.
        TransitGatewayRouters.Topology attached = lastTopology();
        assertEquals(Set.of(new TransitGatewayRouters.Attachment(attachA, side(vpcA), defaultTable),
                new TransitGatewayRouters.Attachment(attachB, side(vpcB), defaultTable)),
                Set.copyOf(attached.attachments()));
        assertEquals(Set.of(new TransitGatewayRouters.StaticRoute(defaultTable, "10.81.5.0/24", attachB),
                new TransitGatewayRouters.StaticRoute(other, "10.99.0.0/16", null)), Set.copyOf(attached.routes()));
        assertEquals(Set.of(new TransitGatewayRouters.Propagation(defaultTable, attachA),
                new TransitGatewayRouters.Propagation(defaultTable, attachB)), Set.copyOf(attached.propagations()));

        service.disassociateTransitGatewayRouteTable(REGION, defaultTable, attachB);
        service.associateTransitGatewayRouteTable(REGION, other, attachB);
        service.disableTransitGatewayRouteTablePropagation(REGION, defaultTable, attachA);
        service.awaitRouterUpdates();

        TransitGatewayRouters.Topology moved = lastTopology();
        assertEquals(Set.of(new TransitGatewayRouters.Attachment(attachA, side(vpcA), defaultTable),
                new TransitGatewayRouters.Attachment(attachB, side(vpcB), other)), Set.copyOf(moved.attachments()));
        assertEquals(List.of(new TransitGatewayRouters.Propagation(defaultTable, attachB)), moved.propagations());

        service.deleteTransitGatewayVpcAttachment(REGION, attachB);
        service.awaitRouterUpdates();

        // Gone from the attachments; the static route to it is a blackhole now.
        TransitGatewayRouters.Topology detached = lastTopology();
        assertEquals(List.of(new TransitGatewayRouters.Attachment(attachA, side(vpcA), defaultTable)),
                detached.attachments());
        assertEquals(Set.of(new TransitGatewayRouters.StaticRoute(defaultTable, "10.81.5.0/24", null),
                new TransitGatewayRouters.StaticRoute(other, "10.99.0.0/16", null)), Set.copyOf(detached.routes()));

        service.deleteTransitGatewayVpcAttachment(REGION, attachA);
        service.deleteTransitGatewayRoute(REGION, other, "10.99.0.0/16");
        service.deleteTransitGatewayRoute(REGION, defaultTable, "10.81.5.0/24");
        service.deleteTransitGatewayRouteTable(REGION, other);
        service.deleteTransitGateway(REGION, gateway);
        service.awaitRouterUpdates();

        // Each queued update reads the state as it runs: the deletes before them may each find the gateway gone.
        verify(routers, atLeastOnce()).remove(gateway);
    }

    /** Once per VPC whose tables route to the gateway, as each change of the router changes where its routes go. */
    @Test
    void aChangeProgramsTheTablesRoutingToTheGatewayAgain() throws Exception {
        attach(vpcA, subnetA);
        attach(vpcB, subnetB);
        service.createRoute(REGION, tableA, "10.82.0.0/16", null, null, null, null, null, null, null, null, gateway);
        // A second table of A routing to it, which the first one's notification covers.
        String secondA = service.createRouteTable(REGION, vpcA).getRouteTableId();
        service.createRoute(REGION, secondA, "10.83.0.0/16", null, null, null, null, null, null, null, null, gateway);
        service.awaitRouterUpdates();
        service.addRouteTableListener((region, table) -> programmed.add(region + " " + table.getVpcId()));

        service.createTransitGatewayRoute(REGION, defaultTable, "10.84.0.0/16", null, true);
        service.awaitRouterUpdates();

        assertEquals(List.of(REGION + " " + vpcA), programmed);
    }

    /** Through the router's address on the table's VPC network; a blackhole once the attachment there is deleted. */
    @Test
    void aVpcRouteToTheGatewayGoesThroughItsRouter() throws Exception {
        String attachA = attach(vpcA, subnetA);
        attach(vpcB, subnetB);
        service.createRoute(REGION, tableA, "10.82.0.0/16", null, null, null, null, null, null, null, null, gateway);
        // Stubbed once the updates have run, which call the mock on their own thread.
        service.awaitRouterUpdates();
        when(routers.address(gateway, ACCOUNT, REGION, vpcA)).thenReturn(Optional.of("10.81.0.2"));

        assertEquals(List.of(new VpcRoutes.Entry("10.82.0.0/16", "10.81.0.2", null, true)), routesOfA());

        service.deleteTransitGatewayVpcAttachment(REGION, attachA);
        service.awaitRouterUpdates();

        assertEquals(List.of(new VpcRoutes.Entry("10.82.0.0/16", null, null)), routesOfA());
    }

    /** Forgotten at once; their containers removed on the thread set-ups run on, so the reset waits for none. */
    @Test
    void aResetRemovesEveryRouter() throws Exception {
        service.clear();
        verify(routers).reset();

        service.awaitRouterUpdates();
        InOrder order = inOrder(routers);
        order.verify(routers).reset();
        order.verify(routers).retainOnly(Set.of());
    }

    @Test
    void aRestartKeepsTheRoutersOfAttachedGatewaysOnly() throws Exception {
        attach(vpcA, subnetA);
        attach(vpcB, subnetB);
        // A gateway without attachments routes nothing.
        service.createTransitGateway(REGION, "empty", null, List.of());
        Ec2Service restarted = Ec2ServiceFixtures.mockModeService(storage);
        TransitGatewayRouters restartedRouters = mock(TransitGatewayRouters.class);
        when(restartedRouters.enabled()).thenReturn(true);
        restarted.setTransitGatewayRouters(restartedRouters);

        restarted.restoreTransitGatewayRouters();
        restarted.awaitRouterUpdates();

        InOrder order = inOrder(restartedRouters);
        order.verify(restartedRouters).retainOnly(Set.of(gateway));
        order.verify(restartedRouters).restoring(anyString(), any());
        order.verify(restartedRouters).ensure(anyString(), any());
        verify(restartedRouters).ensure(anyString(), any());
        verify(restartedRouters, never()).remove(anyString());
    }

    @ParameterizedTest(name = "reset aborts before storage wipe={0}")
    @ValueSource(booleans = {false, true})
    void resetDrainsRouterSetupAndKeepsNewSetupSuspendedUntilTeardownFinishes(boolean abortReset) throws Exception {
        VpcNetworkManager networks = mock(VpcNetworkManager.class);
        EmulatorConfig resetConfig = Ec2ServiceFixtures.mockModeConfig();
        when(resetConfig.services().ec2().enabled()).thenReturn(true);
        Ec2Service resetting = new Ec2Service(resetConfig, mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(ACCOUNT), networks);
        TransitGatewayRouters resetRouters = mock(TransitGatewayRouters.class);
        when(resetRouters.enabled()).thenReturn(true);
        resetting.setTransitGatewayRouters(resetRouters);
        String vpc = resetting.createVpc(REGION, "10.83.0.0/16", false).getVpcId();
        String subnet = resetting.createSubnet(REGION, vpc, "10.83.1.0/24", "us-east-1a").getSubnetId();
        TransitGateway created = resetting.createTransitGateway(REGION, null, null, List.of());
        String tgw = created.getTransitGatewayId();
        String routingTable = created.getOptions().getAssociationDefaultRouteTableId();
        resetting.awaitRouterUpdates();
        clearInvocations(resetRouters);
        CountDownLatch setupEntered = new CountDownLatch(1);
        CountDownLatch releaseSetup = new CountDownLatch(1);
        CountDownLatch resetStarted = new CountDownLatch(1);
        CountDownLatch networksResetting = new CountDownLatch(1);
        CountDownLatch releaseNetworks = new CountDownLatch(1);
        AtomicBoolean setupFinished = new AtomicBoolean();
        when(resetRouters.ensure(anyString(), any())).thenAnswer(invocation -> {
            setupEntered.countDown();
            assertTrue(releaseSetup.await(10, TimeUnit.SECONDS));
            setupFinished.set(true);
            return true;
        });
        doAnswer(invocation -> {
            assertTrue(setupFinished.get(), "network teardown must follow completion of router setup");
            networksResetting.countDown();
            assertTrue(releaseNetworks.await(10, TimeUnit.SECONDS));
            if (abortReset) {
                throw new IllegalStateException("simulated reset failure before storage wipe");
            }
            return null;
        }).when(networks).resetNetworks();
        try (ExecutorService resets = Executors.newSingleThreadExecutor()) {
            resetting.createTransitGatewayVpcAttachment(REGION, tgw, vpc, List.of(subnet), null, List.of());
            assertTrue(setupEntered.await(5, TimeUnit.SECONDS));
            resetting.createTransitGatewayRoute(REGION, routingTable, "10.98.0.0/16", null, true);
            Future<?> reset = resets.submit(() -> {
                resetStarted.countDown();
                resetting.beforeReset();
            });
            assertTrue(resetStarted.await(5, TimeUnit.SECONDS));
            assertFalse(networksResetting.await(100, TimeUnit.MILLISECONDS));
            releaseSetup.countDown();
            assertTrue(networksResetting.await(5, TimeUnit.SECONDS));

            resetting.createTransitGatewayRoute(REGION, routingTable, "10.99.0.0/16", null, true);
            resetting.awaitRouterUpdates();
            verify(resetRouters, times(1)).ensure(anyString(), any());
            releaseNetworks.countDown();
            if (abortReset) {
                ExecutionException failure = assertThrows(ExecutionException.class, () -> reset.get(5, TimeUnit.SECONDS));
                assertEquals("simulated reset failure before storage wipe", failure.getCause().getMessage());
            } else {
                reset.get(5, TimeUnit.SECONDS);
            }
            resetting.afterReset();
            resetting.awaitRouterUpdates();
            verify(resetRouters, times(2)).ensure(anyString(), any());

            resetting.createTransitGatewayRoute(REGION, routingTable, "10.100.0.0/16", null, true);
            resetting.awaitRouterUpdates();
            verify(resetRouters, times(3)).ensure(anyString(), any());
            InOrder order = inOrder(resetRouters, networks);
            order.verify(resetRouters).retainOnly(Set.of());
            order.verify(networks).resetNetworks();
        } finally {
            releaseSetup.countDown();
            releaseNetworks.countDown();
            resetting.afterReset();
            resetting.stopInstanceRoutes();
        }
    }

    @ParameterizedTest(name = "idle resources survive reset={0}")
    @ValueSource(booleans = {false, true})
    void resetReconcilesIdleSurvivorsWithoutConcurrentRouteUpdates(boolean survive) throws Exception {
        VpcNetworkManager networks = mock(VpcNetworkManager.class);
        EmulatorConfig resetConfig = Ec2ServiceFixtures.mockModeConfig();
        when(resetConfig.services().ec2().enabled()).thenReturn(true);
        Ec2Service resetting = new Ec2Service(resetConfig, mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(ACCOUNT), networks);
        TransitGatewayRouters gatewayRouters = mock(TransitGatewayRouters.class);
        VpcPeeringRouters peerRouters = mock(VpcPeeringRouters.class);
        when(gatewayRouters.enabled()).thenReturn(true);
        when(peerRouters.enabled()).thenReturn(true);
        resetting.setTransitGatewayRouters(gatewayRouters);
        resetting.setVpcPeeringRouters(peerRouters);
        try {
            String first = resetting.createVpc(REGION, "10.83.0.0/16", false).getVpcId();
            String second = resetting.createVpc(REGION, "10.84.0.0/16", false).getVpcId();
            String subnet = resetting.createSubnet(REGION, first, "10.83.1.0/24", REGION + "a").getSubnetId();
            String tgw = resetting.createTransitGateway(REGION, null, null, List.of()).getTransitGatewayId();
            String attachment = resetting.createTransitGatewayVpcAttachment(REGION, tgw, first, List.of(subnet),
                    null, List.of()).getTransitGatewayAttachmentId();
            String pcx = resetting.createVpcPeeringConnection(REGION, first, second, null, REGION, List.of())
                    .getVpcPeeringConnectionId();
            resetting.acceptVpcPeeringConnection(REGION, pcx);
            resetting.awaitRouterUpdates();
            clearInvocations(gatewayRouters, peerRouters);
            doThrow(new IllegalStateException("network removal failed before storage wipe"))
                    .when(networks).resetNetworks();

            assertThrows(IllegalStateException.class, resetting::beforeReset);
            verify(gatewayRouters).retainOnly(Set.of());
            verify(peerRouters).retainOnly(Set.of());
            resetting.awaitRouterUpdates();
            verify(gatewayRouters, never()).ensure(anyString(), any());
            verify(peerRouters, never()).ensure(anyString(), any(), any());
            if (!survive) {
                resetting.deleteTransitGatewayVpcAttachment(REGION, attachment);
                resetting.deleteTransitGateway(REGION, tgw);
                resetting.deleteVpcPeeringConnection(REGION, pcx);
            }
            resetting.afterReset();
            resetting.awaitRouterUpdates();
            if (survive) {
                verify(gatewayRouters).ensure(eq(tgw), any());
                verify(peerRouters).ensure(pcx, new VpcPeeringRouters.Side(ACCOUNT, REGION, first),
                        new VpcPeeringRouters.Side(ACCOUNT, REGION, second));
            } else {
                verify(gatewayRouters, never()).ensure(anyString(), any());
                verify(peerRouters, never()).ensure(anyString(), any(), any());
                verify(gatewayRouters).remove(tgw);
                verify(peerRouters).remove(pcx);
            }
        } finally {
            resetting.afterReset();
            resetting.stopInstanceRoutes();
        }
    }

    @Test
    void failedSurvivorScanStillResumesDeferredAndNewRouterUpdates() throws Exception {
        AccountAwareStorageBackend<TransitGateway> gateways = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        InMemoryStorageFactory failureStorage = new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-transit-gateways.json", gateways);
        Ec2Service resetting = Ec2ServiceFixtures.mockModeService(failureStorage);
        TransitGatewayRouters resetRouters = mock(TransitGatewayRouters.class);
        when(resetRouters.enabled()).thenReturn(true);
        when(resetRouters.ensure(anyString(), any())).thenReturn(true);
        resetting.setTransitGatewayRouters(resetRouters);
        try {
            String vpc = resetting.createVpc(REGION, "10.85.0.0/16", false).getVpcId();
            String subnet = resetting.createSubnet(REGION, vpc, "10.85.1.0/24", REGION + "a").getSubnetId();
            TransitGateway created = resetting.createTransitGateway(REGION, null, null, List.of());
            String tgw = created.getTransitGatewayId();
            String routingTable = created.getOptions().getAssociationDefaultRouteTableId();
            resetting.createTransitGatewayVpcAttachment(REGION, tgw, vpc, List.of(subnet), null, List.of());
            resetting.awaitRouterUpdates();
            clearInvocations(resetRouters);
            resetting.beforeReset();
            resetting.createTransitGatewayRoute(REGION, routingTable, "10.98.0.0/16", null, true);
            IllegalStateException scanFailure = new IllegalStateException("survivor scan failed");
            AtomicBoolean failNextScan = new AtomicBoolean(true);
            Answer<Object> failOnce = invocation -> {
                if (failNextScan.getAndSet(false)) {
                    throw scanFailure;
                }
                return invocation.callRealMethod();
            };
            doAnswer(failOnce).when(gateways).scanAllAccounts();
            doAnswer(failOnce).when(gateways).scanAllAccountEntries(any());

            assertEquals(scanFailure, assertThrows(IllegalStateException.class, resetting::afterReset));
            resetting.awaitRouterUpdates();
            verify(resetRouters).ensure(eq(tgw), any());

            resetting.createTransitGatewayRoute(REGION, routingTable, "10.99.0.0/16", null, true);
            resetting.awaitRouterUpdates();
            verify(resetRouters, times(2)).ensure(eq(tgw), any());
            verify(gateways, never()).getForAccountMigratingLegacyKeys(anyString(), anyString(), any(), any());
        } finally {
            resetting.stopInstanceRoutes();
        }
    }

    /** Behind the updates of its attachments, any of which would set the router up again. */
    @Test
    void theRouterOfAClosedAccountsGatewayIsRemovedLast() throws Exception {
        attach(vpcA, subnetA);
        attach(vpcB, subnetB);
        service.awaitRouterUpdates();
        clearInvocations(routers);

        service.purgeAccount(ACCOUNT);

        InOrder order = inOrder(routers);
        order.verify(routers).retire(side(vpcA));
        order.verify(routers).remove(gateway);
        verify(routers).retire(side(vpcB));
        verify(routers, never()).ensure(anyString(), any());

        doThrow(new IllegalStateException("Docker does not answer")).when(routers).remove(gateway);
        assertThrows(IllegalStateException.class, () -> service.purgeAccount(ACCOUNT));
    }

    private String attach(String vpcId, String subnetId) {
        return service.createTransitGatewayVpcAttachment(REGION, gateway, vpcId, List.of(subnetId), null, List.of())
                .getTransitGatewayAttachmentId();
    }

    private List<VpcRoutes.Entry> routesOfA() {
        List<RouteTable> tables = service.describeRouteTables(ACCOUNT, REGION, List.of(tableA), Map.of());
        return VpcRoutes.resolve("test", ACCOUNT, REGION, tables, service, true);
    }

    private TransitGatewayRouters.Topology lastTopology() {
        ArgumentCaptor<TransitGatewayRouters.Topology> topology =
                ArgumentCaptor.forClass(TransitGatewayRouters.Topology.class);
        verify(routers, atLeastOnce()).ensure(eq(gateway), topology.capture());
        return topology.getValue();
    }

    private static VpcRouters.Side side(String vpcId) {
        return new VpcRouters.Side(ACCOUNT, REGION, vpcId);
    }
}
