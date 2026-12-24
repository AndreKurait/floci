package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ElbV2FrontendManagerTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-west-2";
    private final EmulatorConfig config = StateDirectories.config();
    private final VpcRoutingManager routing = mock(VpcRoutingManager.class);
    private final LoadBalancerProxySources sources = new LoadBalancerProxySources();
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ElbV2FrontendManager manager = new ElbV2FrontendManager(config, lifecycle, routing, sources);
    private final LoadBalancer balancer = new LoadBalancer();

    @Test
    void internalFrontendAddressesAreScopedToTheExactAccountRegionAndVpc() {
        prepare("internal");
        ClientVpc owner = new ClientVpc(ACCOUNT, REGION, "vpc-owned");
        assertEquals(List.of("10.0.1.10"), manager.addresses(balancer, owner));
        for (ClientVpc foreign : List.of(new ClientVpc("222222222222", REGION, "vpc-owned"),
                new ClientVpc(ACCOUNT, "us-east-1", "vpc-owned"), new ClientVpc(ACCOUNT, REGION, "vpc-other"))) {
            assertTrue(manager.addresses(balancer, foreign).isEmpty());
        }
        assertTrue(manager.addresses(balancer, null).isEmpty());
        manager.retire(List.of("eni-owned"));
        assertTrue(manager.addresses(balancer, owner).isEmpty());
    }

    /** The nodes of the load balancer itself keep their callers' addresses, an endpoint of PrivateLink never does. */
    @Test
    void anAddressBelongsToTheNetworkLoadBalancersOwnNodeOrToNone() {
        prepare("internal", "network");
        String arn = balancer.getLoadBalancerArn();
        NetworkInterface endpoint = new NetworkInterface();
        endpoint.setNetworkInterfaceId("eni-endpoint");
        endpoint.setPrivateIpAddress("10.0.1.11");
        manager.preparePrivateLink("222222222222", REGION, "vpc-consumer", arn, endpoint,
                new ElbV2VpcNetworkManager.Attachment("eni-endpoint", "endpoint-helper", "172.16.0.11", "172.16.0.2"));

        assertEquals(Optional.of("eni-owned"), manager.nodeAt(arn, "10.0.1.10"));
        assertEquals(Optional.empty(), manager.nodeAt(arn, "10.0.1.11"));
        assertEquals(Optional.empty(), manager.nodeAt(arn + "2", "10.0.1.10"));
        manager.retire(List.of("eni-owned"));
        assertEquals(Optional.empty(), manager.nodeAt(arn, "10.0.1.10"));
    }

    /**
     * On shutdown VPC routing drains first and refuses new listener publications, and the helper goes with its
     * listeners: the frontend is withdrawn without a command in it.
     */
    @Test
    void aPublicFrontendRetiresWithItsHelperOnceRoutingDrains() {
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenReturn(Optional.of("172.16.0.10"));
        prepare("internet-facing");
        assertEquals(List.of("172.16.0.10"), manager.addresses(balancer, null));
        doThrow(new IllegalStateException("VPC packet routing is shutting down or resetting")).when(routing)
                .publishFrontendListeners(anyList());

        manager.retireWithHelper("eni-owned");
        manager.retireWithHelper("eni-owned");

        assertTrue(manager.addresses(balancer, null).isEmpty());
        assertNull(sources.ticket("172.16.0.10"));
        verifyNoInteractions(lifecycle);
    }

    @Test
    void publicFrontendsUseAnOwnedReachableTransportWithoutChangingVpcPublicAddresses() {
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenReturn(Optional.of("240.0.0.2"));
        when(routing.attachPublicFrontend(eq(ACCOUNT), eq(REGION), any(NetworkInterface.class), eq("owned-helper")))
                .thenReturn("198.51.100.1");
        prepare("internet-facing");
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenReturn(Optional.of("172.16.0.10"));
        assertEquals(List.of("172.16.0.10"), manager.addresses(balancer, null));
        assertEquals(List.of("198.51.100.1"), manager.addresses(balancer,
                new ClientVpc(ACCOUNT, REGION, "vpc-caller")));
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenReturn(Optional.empty());
        assertTrue(manager.addresses(balancer, null).isEmpty());
    }

    @Test
    void slowNamespaceInspectionDoesNotQueueOtherDnsQueries() throws Exception {
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenReturn(Optional.of("240.0.0.2"));
        prepare("internet-facing");
        CountDownLatch inspecting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenAnswer(invocation -> {
            inspecting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return Optional.of("172.16.0.10");
        });
        CompletableFuture<List<String>> first = CompletableFuture.supplyAsync(
                () -> manager.addresses(balancer, null), Thread::startVirtualThread);
        try {
            assertTrue(inspecting.await(5, TimeUnit.SECONDS));
            LoadBalancer other = new LoadBalancer();
            other.setLoadBalancerArn(balancer.getLoadBalancerArn() + "2");
            other.setScheme("internet-facing");
            CompletableFuture<List<String>> second = CompletableFuture.supplyAsync(() -> {
                assertFalse(manager.usesSharedListener(other.getLoadBalancerArn()));
                return manager.addresses(other, null);
            }, Thread::startVirtualThread);
            assertTrue(second.get(2, TimeUnit.SECONDS).isEmpty());
            assertTrue(manager.select("pending", balancer.getLoadBalancerArn(), 443));
        } finally {
            release.countDown();
        }
        assertTrue(first.get(5, TimeUnit.SECONDS).isEmpty(), "DNS must recheck readiness after inspection");
    }

    @Test
    void nativeConnectorsUseSocketMetadataAndOnlyExactListenerAddresses() {
        String connector = ElbV2FrontendManager.connector("172.16.0.2", "172.16.0.10", 443);
        assertTrue(connector.contains("$SOCAT_PEERADDR"));
        assertTrue(connector.contains("$SOCAT_SOCKADDR"));
        assertTrue(connector.contains("socat TCP:172.16.0.2:443,nodelay,bind=172.16.0.10 "));
        assertFalse(connector.contains("Forwarded"));
        String script = ElbV2FrontendManager.listenerScript(443, Set.of("10.0.1.10", "172.16.0.10"));
        assertTrue(script.contains("TCP-LISTEN:443,bind=10.0.1.10,"));
        assertTrue(script.contains("TCP-LISTEN:443,bind=172.16.0.10,"));
        assertFalse(script.contains("0.0.0.0"));
        assertThrows(IllegalArgumentException.class,
                () -> ElbV2FrontendManager.connector("controller.example", "172.16.0.10", 443));
        assertThrows(IllegalArgumentException.class,
                () -> ElbV2FrontendManager.listenerScript(443, Set.of("172.16.0.10; exit 0")));
    }

    @Test
    void oneUnsupportedPortWithdrawsTheWholeAlbUntilEverySupportedListenerIsReady() {
        prepare("internal");
        String arn = balancer.getLoadBalancerArn();
        ClientVpc owner = new ClientVpc(ACCOUNT, REGION, "vpc-owned");
        assertTrue(manager.select("https", arn, 443));
        assertNull(sources.ticket("172.16.0.10"));
        assertTrue(manager.addresses(balancer, owner).isEmpty(), "Pending listener is not ready");
        manager.select("control-port", arn, 1080);
        assertTrue(manager.usesSharedListener(arn));
        assertFalse(manager.usesSharedListener(arn + "-other"));
        manager.publish("control-port", arn, 1080, this, new Backend(10080, false, () -> true));
        manager.reconcileBalancer(arn);
        assertTrue(manager.addresses(balancer, owner).isEmpty());
        assertNull(sources.ticket("172.16.0.10"), "A shared-route ALB has no owned admission");
        assertEquals(arn, manager.forget("control-port"));
        manager.reconcileBalancer(arn);
        assertFalse(manager.usesSharedListener(arn));
        assertNull(sources.ticket("172.16.0.10"), "The remaining unpublished HTTPS listener is still pending");
        assertTrue(manager.addresses(balancer, owner).isEmpty());
        manager.forget("https");
        manager.reconcileBalancer(arn);
        assertEquals(List.of("10.0.1.10"), manager.addresses(balancer, owner));
    }

    @Test
    void publicNetworkBalancerWithoutAPublishedListenerHasNoDnsAddress() {
        when(routing.publicFrontendTransport(ACCOUNT, REGION, "eni-owned")).thenReturn(Optional.of("240.0.0.2"));
        balancer.setSecurityGroups(List.of("sg-owned"));
        prepare("internet-facing", "network");
        assertTrue(manager.addresses(balancer, null).isEmpty());
    }

    @Test
    void internalNetworkBalancerWithoutAPublishedListenerHasNoDnsAddressInItsVpc() {
        balancer.setSecurityGroups(List.of("sg-owned"));
        prepare("internal", "network");
        assertTrue(manager.addresses(balancer, new ClientVpc(ACCOUNT, REGION, "vpc-owned")).isEmpty());
    }

    private void prepare(String scheme) {
        prepare(scheme, "application");
    }

    private void prepare(String scheme, String type) {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        when(routing.enabled()).thenReturn(true);
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
                + ":loadbalancer/app/owned/1");
        balancer.setRegion(REGION);
        balancer.setVpcId("vpc-owned");
        balancer.setType(type);
        balancer.setScheme(scheme);
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-owned");
        eni.setPrivateIpAddress("10.0.1.10");
        eni.setVpcId("vpc-owned");
        manager.prepare(balancer, eni, new ElbV2VpcNetworkManager.Attachment(
                "eni-owned", "owned-helper", "172.16.0.10", "172.16.0.2"));
        manager.reconcile(List.of("eni-owned"));
    }
}
