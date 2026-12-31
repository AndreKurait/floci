package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.EndedShareFixture;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.docker.ContainerTeardown;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ElbV2VpcNetworkManagerTest {
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final VpcNetworkManager networks = mock(VpcNetworkManager.class);
    private final ElbV2VpcNetworkManager manager =
            new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks);

    @Test
    void unreadyNativeAlbCannotUseTheEmulatorNetworkInstead() {
        when(firewall.enabled()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        assertThrows(IllegalStateException.class,
                () -> manager.proxy("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/api/123"));
        verifyNoInteractions(ec2, lifecycle);
    }

    @Test
    void disabledEnforcementPreservesExistingDirectConnections() {
        assertEquals(Proxy.NO_PROXY, manager.proxy(
                "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/api/123").javaProxy());
        manager.reconcile(new LoadBalancer(), () -> {
            throw new AssertionError("Disabled networking cannot mutate the load balancer");
        });
        verifyNoInteractions(ec2, lifecycle);
    }

    @Test
    void aLoadBalancerHasThePrivateAddressOfEachInterfaceAsSoonAsItHasTheInterface() {
        LoadBalancer balancer = networkLoadBalancer("a");
        balancer.setBackendNetworkInterfaceIds(List.of("eni-b", "eni-a"));
        assertEquals(List.of(), manager.privateAddresses(balancer), "without protected networks it has none");
        when(firewall.enabled()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        when(ec2.describeNetworkInterfaces("111111111111", "us-east-1", List.of(),
                Map.of("network-interface-id", List.of("eni-b", "eni-a")))).thenReturn(new NetworkInterfaceListResult(
                List.of(networkInterface("10.0.2.9"), networkInterface("10.0.1.9")), null));

        assertEquals(List.of("10.0.1.9", "10.0.2.9"), manager.privateAddresses(balancer));

        balancer.setBackendNetworkInterfaceIds(List.of());
        assertEquals(List.of(), manager.privateAddresses(balancer));
        verifyNoInteractions(lifecycle);
    }

    private static NetworkInterface networkInterface(String address) {
        NetworkInterface eni = new NetworkInterface();
        eni.setPrivateIpAddress(address);
        return eni;
    }

    @Test
    void networkLoadBalancersKeepTheirExistingTransport() {
        when(firewall.enabled()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        assertEquals(Proxy.NO_PROXY, manager.proxy(
                "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/api/123").javaProxy());
    }

    @Test
    void networkLoadBalancerProbesRequireAnInterfaceAndMatchingNetworkOwner() {
        assertTrue(ElbV2VpcNetworkManager.needsBackendInterfaces("network"));
        assertFalse(ElbV2VpcNetworkManager.needsBackendInterfaces("gateway"));
        nativeDocker();
        String origin = "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/api/123";
        LoadBalancer lb = new LoadBalancer();
        lb.setType("network");
        lb.setRegion("us-east-1");
        lb.setVpcId("vpc-a");
        lb.setLoadBalancerArn(origin);
        lb.setSecurityGroups(List.of("sg-node"));
        lb.setAvailabilityZones(List.of());
        manager.reconcile(lb, () -> {});
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn("arn:aws:elasticloadbalancing:us-east-1:222222222222:targetgroup/api/123");
        group.setVpcId("vpc-a");
        assertTrue(assertThrows(IllegalStateException.class, () -> manager.healthProbeProxy(group, origin))
                .getMessage().contains("different network owners"));
        group.setTargetGroupArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:targetgroup/api/123");
        group.setVpcId("vpc-b");
        assertTrue(assertThrows(IllegalStateException.class, () -> manager.healthProbeProxy(group, origin))
                .getMessage().contains("different network owners"));
        group.setVpcId("vpc-a");
        assertTrue(assertThrows(IllegalStateException.class, () -> manager.healthProbeProxy(group, origin))
                .getMessage().contains("not ready"));
    }

    @Test
    void healthProbeRejectsOtherPartitionsServicesAndResourceKinds() {
        nativeDocker();
        String origin = "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/api/123";
        TargetGroup group = new TargetGroup();
        group.setVpcId("vpc-a");
        for (String arn : List.of(
                "arn:aws-cn:elasticloadbalancing:us-east-1:111111111111:targetgroup/api/123",
                "arn:aws:s3:us-east-1:111111111111:targetgroup/api/123",
                "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/api/123")) {
            group.setTargetGroupArn(arn);
            assertTrue(assertThrows(IllegalStateException.class, () -> manager.healthProbeProxy(group, origin))
                    .getMessage().contains("different network owners"));
        }
        group.setTargetGroupArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:targetgroup/api/123");
        for (String arn : List.of(
                "arn:aws:s3:us-east-1:111111111111:loadbalancer/net/api/123",
                "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/api/123")) {
            assertTrue(assertThrows(IllegalStateException.class, () -> manager.healthProbeProxy(group, arn))
                    .getMessage().contains("different network owners"));
        }
    }

    @Test
    void proxyOnlyAcceptsTheControllerAndUsesTheNativeSourceAddress() {
        String config = ElbV2VpcNetworkManager.proxyConfiguration("172.18.0.2", "172.18.0.3", "10.0.1.10");
        assertTrue(config.contains("internal: 172.18.0.3 port = 1080\nexternal: 10.0.1.10\n"));
        assertTrue(config.contains("from: 172.18.0.2/32 to: 172.18.0.3/32"));
        assertTrue(config.contains("command: connect\n"));
        assertFalse(config.contains("command: bind"));
        assertFalse(config.contains("udp"));
        assertFalse(config.contains("from: 0.0.0.0"));
    }

    @Test
    void everyProxyAddressRejectsNamesNetworksAndConfigurationInjection() {
        for (String input : List.of("10.0.0.0/8", "controller.example", "10.0.0.1\nclient pass {")) {
            assertThrows(IllegalArgumentException.class,
                    () -> ElbV2VpcNetworkManager.proxyConfiguration(input, "172.18.0.3", "10.0.1.10"));
            assertThrows(IllegalArgumentException.class,
                    () -> ElbV2VpcNetworkManager.proxyConfiguration("172.18.0.2", input, "10.0.1.10"));
            assertThrows(IllegalArgumentException.class,
                    () -> ElbV2VpcNetworkManager.proxyConfiguration("172.18.0.2", "172.18.0.3", input));
        }
    }

    @Test
    void policyRetirementCanStillWriteToTheHelperNamespace() {
        DockerClient docker = nativeDocker();
        Container helper = helper("first", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(helper));
        LoadBalancer balancer = storedLoadBalancer();
        AtomicBoolean helperExists = new AtomicBoolean(true);
        AtomicBoolean persisted = new AtomicBoolean();
        doAnswer(invocation -> {
            helperExists.set(false);
            return null;
        }).when(lifecycle).removeIfExistsStrict("first");
        doAnswer(invocation -> {
            assertTrue(helperExists.get(), "Policy retirement needs the helper until its writers finish");
            return null;
        }).when(firewall).unregisterForGood(List.of("eni-first"));

        manager.release(balancer, () -> persisted.set(true));

        assertFalse(helperExists.get());
        assertTrue(persisted.get());
        assertTrue(balancer.getBackendNetworkInterfaceIds().isEmpty());
        verify(ec2).releaseNetworkInterfaceFromService("us-east-1", "eni-first");
        verify(ec2).deleteNetworkInterface("us-east-1", "eni-first");
    }

    @Test
    void failedPolicyRetirementKeepsTheNamespaceAndInterfaceForRetry() {
        DockerClient docker = nativeDocker();
        Container helper = helper("first", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(helper));
        LoadBalancer balancer = storedLoadBalancer();
        AtomicBoolean persisted = new AtomicBoolean();
        doThrow(new IllegalStateException("Policy writer not drained")).doNothing()
                .when(firewall).unregisterForGood(List.of("eni-first"));

        assertThrows(IllegalStateException.class, () -> manager.release(balancer, () -> persisted.set(true)));
        assertEquals(List.of("eni-first"), balancer.getBackendNetworkInterfaceIds());
        assertFalse(persisted.get());
        verify(lifecycle, never()).removeIfExistsStrict("first");
        verifyNoInteractions(ec2);

        manager.release(balancer, () -> persisted.set(true));

        assertTrue(balancer.getBackendNetworkInterfaceIds().isEmpty());
        assertTrue(persisted.get());
        verify(lifecycle).removeIfExistsStrict("first");
        verify(ec2).releaseNetworkInterfaceFromService("us-east-1", "eni-first");
        verify(ec2).deleteNetworkInterface("us-east-1", "eni-first");
    }

    @Test
    void shutdownRemovesOnlyOwnedAlbHelpersWithoutDeletingStoredInterfaces() {
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        Container second = helper("second", "this-run/4566", "elbv2");
        Container foreign = helper("foreign", "other-run/4566", "elbv2");
        Container ec2Helper = helper("ec2", "this-run/4566", "ec2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first, second, foreign, ec2Helper), List.of());

        ContainerTeardown teardown = manager;
        teardown.stopManagedContainers();
        teardown.stopManagedContainers();

        verify(lifecycle).removeIfExistsStrict("first");
        verify(lifecycle).removeIfExistsStrict("second");
        verify(lifecycle, never()).removeIfExistsStrict("foreign");
        verify(lifecycle, never()).removeIfExistsStrict("ec2");
        verify(firewall).unregisterAll(List.of("eni-first", "eni-second"));
        verify(firewall, never()).unregister(anyString());
        verifyNoInteractions(ec2);
        assertTrue(manager.teardownOrder() < 0);
    }

    @Test
    void purgingAnAccountRetiresItsHelpersAloneAndOthersCanStillStart() {
        DockerClient docker = nativeDocker();
        Container closed = helper("closed", "this-run/4566", "elbv2");
        Map<String, String> labels = new HashMap<>(closed.getLabels());
        labels.put(ContainerStorageHelper.ACCOUNT_LABEL, "123456789012");
        when(closed.getLabels()).thenReturn(labels);
        Container kept = helper("kept", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(closed, kept));
        doThrow(new IllegalStateException("Docker unavailable")).doNothing()
                .when(lifecycle).removeIfExistsStrict("closed");

        assertThrows(IllegalStateException.class, () -> manager.purgeAccount("123456789012"));
        manager.purgeAccount("123456789012");

        verify(lifecycle, times(2)).removeIfExistsStrict("closed");
        verify(lifecycle, never()).removeIfExistsStrict("kept");
        verify(firewall, times(2)).unregisterAll(List.of("eni-closed"));
        LoadBalancer other = releasedBalancer();
        other.setType("application");
        other.setAvailabilityZones(List.of());
        other.getBackendNetworkInterfaceIds().clear();
        manager.reconcile(other, () -> { });
    }

    @Test
    void anInternetFacingNameHasItsIpv6AddressInsideAVpcTooAndAnInternalOneDoesNot() {
        nativeDocker();
        ElbV2FrontendManager frontends = mock(ElbV2FrontendManager.class);
        when(frontends.enabled()).thenReturn(true);
        ElbV2VpcNetworkManager owner = new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks,
                frontends);
        LoadBalancer balancer = new LoadBalancer();
        when(frontends.externalIpv6Addresses(balancer)).thenReturn(List.of("2001:db8::10"));
        ClientVpc caller = new ClientVpc("111111111111", "us-west-2", "vpc-caller");

        balancer.setScheme("internet-facing");
        assertEquals(List.of("2001:db8::10"), owner.externalIpv6Addresses(balancer, null));
        assertEquals(List.of("2001:db8::10"), owner.externalIpv6Addresses(balancer, caller));
        balancer.setScheme("internal");
        assertEquals(List.of(), owner.externalIpv6Addresses(balancer, caller));
    }

    @Test
    void shutdownRetiresFrontendsWithTheirHelpersAndAResetStopsThemFirst() {
        ElbV2FrontendManager frontends = mock(ElbV2FrontendManager.class);
        ElbV2VpcNetworkManager owner = new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks,
                frontends);
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first));

        owner.stopManagedContainers();
        verify(frontends).retire(List.of("eni-first"));

        owner.beginShutdown();
        owner.stopManagedContainers();
        verify(frontends).retireWithHelper("eni-first");
        verify(frontends).retire(List.of("eni-first"));
        verify(lifecycle, times(2)).removeIfExistsStrict("first");
    }

    @Test
    void failedRemovalStaysVisibleAndDoesNotAbandonOtherHelpers() {
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        Container second = helper("second", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("Docker unavailable")).when(lifecycle).removeIfExistsStrict("first");

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        verify(firewall).unregisterAll(List.of("eni-first", "eni-second"));
        verify(lifecycle).removeIfExistsStrict("second");
        verifyNoInteractions(ec2);
    }

    @Test
    void failedFirewallRetirementStillRemovesTheHelperAndContinues() {
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        Container second = helper("second", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("Batch refresh failed")).when(firewall)
                .unregisterAll(List.of("eni-first", "eni-second"));
        doThrow(new IllegalStateException("Peer refresh failed")).when(firewall).unregister("eni-first");

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        InOrder ordered = inOrder(firewall, lifecycle);
        ordered.verify(firewall).unregisterAll(List.of("eni-first", "eni-second"));
        ordered.verify(firewall).unregister("eni-first");
        ordered.verify(lifecycle).removeIfExistsStrict("first");
        ordered.verify(firewall).unregister("eni-second");
        ordered.verify(lifecycle).removeIfExistsStrict("second");
        verifyNoInteractions(ec2);
    }

    @Test
    void malformedOwnedHelperDoesNotPreventRetirementOfTheOtherOwnedHelpers() {
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        Container malformed = helper("malformed", "this-run/4566", "elbv2");
        when(malformed.getLabels()).thenReturn(Map.of(ContainerStorageHelper.OWNER_LABEL, "this-run/4566",
                ContainerStorageHelper.SERVICE_LABEL, "elbv2",
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true",
                ElbV2VpcNetworkManager.ENI_LABEL, "",
                ElbV2VpcNetworkManager.BALANCER_LABEL, "balancer"));
        Container second = helper("second", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first, malformed, second));

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        verify(firewall, never()).unregisterAll(anyList());
        verify(firewall).unregister("eni-first");
        verify(firewall).unregister("eni-second");
        verify(lifecycle).removeIfExistsStrict("first");
        verify(lifecycle).removeIfExistsStrict("second");
        verify(lifecycle, never()).removeIfExistsStrict("malformed");
        verifyNoInteractions(ec2);
    }

    @Test
    void resetQuiescesReconciliationAndReopensItAfterCleanup() {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        LoadBalancer balancer = new LoadBalancer();
        balancer.setType("application");
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/api/123");
        balancer.setRegion("us-east-1");
        balancer.setAvailabilityZones(List.of());
        manager.beforeReset();
        assertThrows(IllegalStateException.class, () -> manager.reconcile(balancer, () -> {}));
        manager.clear();
        manager.afterReset();
        manager.reconcile(balancer, () -> {});
        verifyNoInteractions(ec2);
    }

    @Test
    void releaseRetiresFirewallBeforeDeletingItsHelperAndInterface() {
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first));
        LoadBalancer balancer = releasedBalancer();

        manager.release(balancer, () -> {});

        InOrder ordered = inOrder(firewall, lifecycle, ec2);
        ordered.verify(firewall).unregisterForGood(List.of("eni-first"));
        ordered.verify(lifecycle).removeIfExistsStrict("first");
        ordered.verify(ec2).releaseNetworkInterfaceFromService("us-east-1", "eni-first");
        ordered.verify(ec2).deleteNetworkInterface("us-east-1", "eni-first");
        assertTrue(balancer.getBackendNetworkInterfaceIds().isEmpty());
    }

    @Test
    void failedFirewallRetirementKeepsTheHelperAndInterfaceForRetry() {
        DockerClient docker = nativeDocker();
        Container first = helper("first", "this-run/4566", "elbv2");
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(first));
        LoadBalancer balancer = releasedBalancer();
        doThrow(new IllegalStateException("Peer reconciliation failed")).when(firewall).unregisterForGood(List.of("eni-first"));

        assertThrows(IllegalStateException.class, () -> manager.release(balancer, () -> {}));

        verify(lifecycle, never()).removeIfExistsStrict(anyString());
        verifyNoInteractions(ec2);
        assertEquals(List.of("eni-first"), balancer.getBackendNetworkInterfaceIds());
    }

    private LoadBalancer releasedBalancer() {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/api/123");
        balancer.setRegion("us-east-1");
        balancer.getBackendNetworkInterfaceIds().add("eni-first");
        return balancer;
    }

    /**
     * On AWS a Network Load Balancer created without security groups has interfaces without any: it filters nothing,
     * and a target's rule that admits its subnets admits its nodes.
     */
    @Test
    void aNetworkLoadBalancerWithoutSecurityGroupsHasNodesThatFilterNothing() {
        LoadBalancer balancer = balancerWithoutGroups("network", "net");

        SecurityGroupNftCompiler.Endpoint node = protectedNode(balancer).endpoint();

        verify(ec2).removeNetworkInterfaceGroupsForService("us-east-1", "eni-node");
        verify(ec2, never()).setNetworkInterfaceGroupsForService(anyString(), anyString(), anyList());
        assertEquals(List.of(), balancer.getSecurityGroups(), "the load balancer still has no security group");
        assertEquals(Set.of(), node.groupIds());
        SecurityGroupPolicy.Peer anyone = new SecurityGroupPolicy.Peer("203.0.113.9", null, null, Set.of());
        for (boolean egress : new boolean[]{false, true}) {
            assertTrue(SecurityGroupPolicy.allows(node.groups(), egress, "tcp", 443, -1, anyone, Map.of()));
        }
    }

    /** An Application Load Balancer takes the default group its interface got from EC2, before a node starts. */
    @Test
    void anApplicationLoadBalancerWithoutSecurityGroupsIsHeldToTheDefaultGroup() {
        LoadBalancer balancer = balancerWithoutGroups("application", "app");
        SecurityGroup byDefault = new SecurityGroup();
        byDefault.setGroupId("sg-default");
        byDefault.setOwnerId("111111111111");
        byDefault.setVpcId("vpc-a");
        when(ec2.describeSecurityGroups(eq("us-east-1"), eq(List.of("sg-default")), anyList(), eq(Map.of())))
                .thenReturn(List.of(byDefault));

        SecurityGroupNftCompiler.Endpoint node = protectedNode(balancer).endpoint();

        assertEquals(List.of("sg-default"), balancer.getSecurityGroups());
        assertEquals(Set.of("sg-default"), node.groupIds());
        assertFalse(SecurityGroupPolicy.allows(node.groups(), false, "tcp", 443, -1,
                new SecurityGroupPolicy.Peer("203.0.113.9", null, null, Set.of()), Map.of()));
    }

    @Test
    void aSecurityGroupMayNameAPrefixListWhoseShareHasEnded() {
        LoadBalancer balancer = balancerWithoutGroups("application", "app");
        balancer.setSecurityGroups(List.of("sg-node"));
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-node");
        when(ec2.describeSecurityGroups(eq("us-east-1"), eq(List.of("sg-node")), anyList(), eq(Map.of())))
                .thenReturn(List.of(group));
        EndedShareFixture.nameTheList(ec2, "111111111111", "us-east-1", group);

        assertEquals(EndedShareFixture.RANGES, protectedNode(balancer).prefixLists());
    }

    private static LoadBalancer balancerWithoutGroups(String type, String prefix) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setType(type);
        balancer.setRegion("us-east-1");
        balancer.setVpcId("vpc-a");
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/" + prefix
                + "/api/123");
        balancer.setAvailabilityZones(List.of(zone("subnet-a")));
        return balancer;
    }

    /** What the firewall is told of the node {@code balancer} gets, whose interface has its VPC's default group. */
    private SecurityGroupFirewallManager.Protection protectedNode(LoadBalancer balancer) {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        NetworkInterface eni = nodeInterface("eni-node", "10.0.1.10");
        eni.setGroups(List.of(new GroupIdentifier("sg-default", "default")));
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenReturn(eni);
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper", "127.0.0.1"));
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("10.0.1.10"));
        ArgumentCaptor<List<SecurityGroupFirewallManager.Protection>> batch = ArgumentCaptor.captor();
        doThrow(new IllegalStateException("the test ends here")).when(firewall).registerAll(batch.capture());

        assertThrows(IllegalStateException.class, () -> manager.reconcile(balancer, () -> {}));

        return batch.getValue().getFirst();
    }

    @Test
    void theFirewallLearnsWhetherANodesIpv6AddressIsInDns() {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenReturn(nodeInterface("eni-node", "10.0.1.10"));
        when(firewall.createNamespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap(), anyMap()))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper", "127.0.0.1"));
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper", "127.0.0.1"));
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("10.0.1.10"));
        ArgumentCaptor<List<SecurityGroupFirewallManager.Protection>> batch = ArgumentCaptor.captor();
        doThrow(new IllegalStateException("the test ends here")).when(firewall).registerAll(batch.capture());

        ElbV2FrontendManager frontends = mock(ElbV2FrontendManager.class);
        ElbV2VpcNetworkManager owner = new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks,
                frontends);
        when(config.tls().httpsPort()).thenReturn(4567);

        for (String[] given : new String[][]{{"internet-facing", "dualstack", "frontends", "true"},
                {"internet-facing", "dualstack", "no frontends", "false"},
                {"internet-facing", "ipv4", "frontends", "false"}, {"internal", "dualstack", "frontends", "false"}}) {
            when(frontends.enabled()).thenReturn("frontends".equals(given[2]));
            LoadBalancer balancer = networkLoadBalancer("named");
            balancer.setSecurityGroups(new ArrayList<>());
            balancer.setAvailabilityZones(List.of(zone("subnet-a")));
            balancer.setScheme(given[0]);
            balancer.setIpAddressType(given[1]);
            assertEquals("the test ends here", assertThrows(IllegalStateException.class,
                    () -> owner.reconcile(balancer, () -> {})).getMessage());
            assertEquals(Boolean.valueOf(given[3]), batch.getValue().getFirst().endpoint().ipv6InDns(),
                    String.join(" ", given));
        }
    }

    @Test
    void guestsWithIpv6GetAWayToTheNodesOfInternetFacingDualstackLoadBalancersAlone() {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenAnswer(invocation -> nodeInterface("eni-node", "10.0.1.10"));
        NetworkInterface withIpv6 = nodeInterface("eni-node", "10.0.1.10");
        withIpv6.setIpv6Addresses(List.of("2001:db8::1"));
        when(ec2.describeNetworkInterfaces("us-east-1", List.of("eni-node"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(withIpv6), null));
        SecurityGroupFirewallManager.Namespace plain = new SecurityGroupFirewallManager.Namespace("plain",
                "127.0.0.1", "fd00::3");
        when(firewall.createNamespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap(), anyMap()))
                .thenReturn(plain);
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenReturn(plain);
        when(firewall.createNamespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap(), anyMap(),
                any(), any(), eq(true)))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper", "127.0.0.1", "fd00::2"));
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), eq("plain"), anyString()))
                .thenReturn(Optional.of("vpc-network"));
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), eq("helper"), anyString(), eq(true)))
                .thenReturn(Optional.of("vpc-network"));
        ArgumentCaptor<List<SecurityGroupFirewallManager.Protection>> batch = ArgumentCaptor.captor();
        doThrow(new IllegalStateException("the test ends here")).when(firewall).registerAll(batch.capture());
        ElbV2FrontendManager frontends = mock(ElbV2FrontendManager.class);
        when(frontends.enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(4567);
        ElbV2VpcNetworkManager owner = new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks,
                frontends);

        int served = 0;
        for (String[] given : new String[][]{{"internet-facing", "dualstack", "true", "made"},
                {"internet-facing", "dualstack", "true", "failed"}, {"internet-facing", "dualstack", "true", "no address"},
                {"internet-facing", "ipv4", "true", "made"},
                {"internal", "dualstack", "true", "made"}, {"internet-facing", "dualstack", "false", "made"}}) {
            boolean made = "made".equals(given[3]);
            when(ec2.serveIpv6Frontend(any(), any(), any(), any(), any(), any())).thenReturn(made);
            boolean addressed = !"no address".equals(given[3]);
            if (addressed) {
                doReturn(List.of("2001:db8::1")).when(ec2).assignIpv6Addresses("us-east-1", "eni-node", List.of(), 1);
            } else {
                doThrow(new AwsException("InvalidParameterValue", "The subnet has no IPv6 block", 400)).when(ec2)
                        .assignIpv6Addresses("us-east-1", "eni-node", List.of(), 1);
            }
            when(config.services().ec2().guestIpv6()).thenReturn(Boolean.valueOf(given[2]));
            LoadBalancer balancer = networkLoadBalancer("reached");
            balancer.setSecurityGroups(new ArrayList<>());
            balancer.setAvailabilityZones(List.of(zone("subnet-a")));
            balancer.setScheme(given[0]);
            balancer.setIpAddressType(given[1]);
            assertEquals("the test ends here", assertThrows(IllegalStateException.class,
                    () -> owner.reconcile(balancer, () -> {})).getMessage());
            boolean asked = "internet-facing dualstack true".equals(String.join(" ", given[0], given[1], given[2]))
                    && addressed;
            served += asked ? 1 : 0;
            assertEquals(asked && made, batch.getValue().getFirst().endpoint().ipv6InVpc(), String.join(" ", given));
            verify(ec2, times(served)).serveIpv6Frontend("us-east-1", "subnet-a", "vpc-network", "helper",
                    "10.0.1.10", "fd00::2");
        }
        verify(ec2, never()).serveIpv6Frontend(any(), any(), any(), eq("plain"), any(), any());
        // Each start ends with an error here, so its helper goes, after its route.
        InOrder order = inOrder(ec2, lifecycle);
        order.verify(ec2).withdrawIpv6Frontend("helper");
        order.verify(lifecycle).removeIfExistsStrict("helper");
    }

    /** The firewall removes the helper of an interface that is unregistered, before this manager looks for it. */
    @Test
    void theWayToANodeGoesBeforeTheFirewallRemovesItsHelper() {
        ArgumentCaptor<Consumer<String>> beforeRemoval = ArgumentCaptor.captor();
        verify(firewall).beforeHelperRemoval(beforeRemoval.capture());
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        beforeRemoval.getValue().accept("helper");
        verify(ec2).withdrawIpv6Frontend("helper");
    }

    /** With the EC2 service itself: the node's address is one of the subnet's like any other interface's. */
    @Test
    void aNodesIpv6AddressIsTakenInTheSubnetAlsoAfterARestartAndFreeOnceTheLoadBalancerIsDeleted() {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        when(firewall.createNamespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap(), anyMap(),
                any(), any(), eq(true)))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper", "127.0.0.1", "fd00::2"));
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), eq(true)))
                .thenReturn(Optional.of("vpc-network"));
        doThrow(new IllegalStateException("the test ends here")).when(firewall).registerAll(anyList());
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().services().ec2().mode()).thenReturn(Optional.empty());
        when(config.tls().httpsPort()).thenReturn(4567);
        when(config.services().ec2().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(true);
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        InMemoryStorageFactory stored = new InMemoryStorageFactory("000000000000");
        Ec2Service before = ec2With(stored);
        Vpc vpc = before.createVpc("us-east-1", "10.111.0.0/16", false, true);
        String block = vpc.getIpv6CidrBlockAssociationSet().getFirst().getIpv6CidrBlock();
        Subnet subnet = before.createSubnet("us-east-1", vpc.getVpcId(), "10.111.1.0/24", "us-east-1a", null,
                block.replace("/56", "/64"));
        Subnet ipv4Only = before.createSubnet("us-east-1", vpc.getVpcId(), "10.111.2.0/24", "us-east-1b");
        LoadBalancer balancer = networkLoadBalancer("addressed");
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/addressed/1");
        balancer.setVpcId(vpc.getVpcId());
        balancer.setSecurityGroups(new ArrayList<>());
        balancer.setBackendNetworkInterfaceIds(new ArrayList<>());
        balancer.setAvailabilityZones(List.of(zone(subnet.getSubnetId()), zone(ipv4Only.getSubnetId())));
        balancer.setScheme("internet-facing");
        balancer.setIpAddressType("dualstack");

        ElbV2VpcNetworkManager first = frontendsWith(before);
        assertEquals("the test ends here", assertThrows(IllegalStateException.class,
                () -> first.reconcile(balancer, () -> {})).getMessage(), "a subnet without IPv6 starts its node, too");

        List<String> given = nodeIpv6(before, balancer, subnet);
        assertEquals(1, given.size());
        assertEquals(List.of(), nodeIpv6(before, balancer, ipv4Only));
        assertEquals("InvalidIPAddress.InUse", refusal(before, subnet, given));

        Ec2Service after = ec2With(stored);
        ElbV2VpcNetworkManager second = frontendsWith(after);
        assertThrows(IllegalStateException.class, () -> second.reconcile(balancer, () -> {}));
        assertEquals(given, nodeIpv6(after, balancer, subnet), "a restart changes no address");
        assertEquals("InvalidIPAddress.InUse", refusal(after, subnet, given));

        second.release(balancer, () -> {});
        assertEquals(List.of(), balancer.getBackendNetworkInterfaceIds());
        assertEquals(given, after.createNetworkInterface("us-east-1", subnet.getSubnetId(), "later", null, List.of(),
                given, null, List.of(), List.of()).getIpv6Addresses(), "it is free again");
    }

    private Ec2Service ec2With(InMemoryStorageFactory stored) {
        return new Ec2Service(config, mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), stored);
    }

    private ElbV2VpcNetworkManager frontendsWith(Ec2Service service) {
        ElbV2FrontendManager frontends = mock(ElbV2FrontendManager.class);
        when(frontends.enabled()).thenReturn(true);
        return new ElbV2VpcNetworkManager(config, service, firewall, lifecycle, networks, frontends);
    }

    private static List<String> nodeIpv6(Ec2Service service, LoadBalancer balancer, Subnet subnet) {
        return service.describeNetworkInterfaces("us-east-1", balancer.getBackendNetworkInterfaceIds(), Map.of())
                .networkInterfaces().stream().filter(eni -> subnet.getSubnetId().equals(eni.getSubnetId()))
                .findFirst().orElseThrow().getIpv6Addresses();
    }

    private static String refusal(Ec2Service service, Subnet subnet, List<String> addresses) {
        return assertThrows(AwsException.class, () -> service.createNetworkInterface("us-east-1", subnet.getSubnetId(),
                "other", null, List.of(), addresses, null, List.of(), List.of())).getErrorCode();
    }

    /** A static address is that of the node's interface, and an interface cannot take another one. */
    @Test
    void aZoneGivenAnotherPrivateAddressGetsAnotherInterfaceAndKeepsTheOneThatHasIt() {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        when(ec2.describeNetworkInterfaces("us-east-1", List.of("eni-old"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(nodeInterface("eni-old", "10.0.1.10")), null));
        when(ec2.createNetworkInterface(eq("us-east-1"), eq("subnet-a"), anyString(), eq("10.0.1.11"), anyList(),
                anyList(), anyList())).thenReturn(nodeInterface("eni-new", "10.0.1.11"));
        doThrow(new IllegalStateException("the test ends here")).when(firewall)
                .createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap());
        LoadBalancer balancer = networkLoadBalancer("static");
        balancer.setBackendNetworkInterfaceIds(new ArrayList<>(List.of("eni-old")));

        balancer.setAvailabilityZones(List.of(zone("subnet-a", "10.0.1.10")));
        assertThrows(IllegalStateException.class, () -> manager.reconcile(balancer, () -> {}));
        assertEquals(List.of("eni-old"), balancer.getBackendNetworkInterfaceIds());

        balancer.setAvailabilityZones(List.of(zone("subnet-a", "10.0.1.11")));
        assertThrows(IllegalStateException.class, () -> manager.reconcile(balancer, () -> {}));
        assertEquals(List.of("eni-old", "eni-new"), balancer.getBackendNetworkInterfaceIds(),
                "the earlier interface stays until the new one runs, so a failure can go back to it");
        verify(ec2, never()).deleteNetworkInterface("us-east-1", "eni-old");
    }

    /** The private address stays with its interface, so a second one for the zone could not have it. */
    @Test
    void aZoneGivenAnotherIpv6AddressKeepsItsInterface() throws Exception {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        NetworkInterface before = nodeInterface("eni-node", "10.0.1.10");
        before.setIpv6Addresses(new ArrayList<>(List.of("2001:db8::1")));
        NetworkInterface both = nodeInterface("eni-node", "10.0.1.10");
        both.setIpv6Addresses(new ArrayList<>(List.of("2001:db8::1", "2001:db8::2")));
        AtomicReference<NetworkInterface> stored = new AtomicReference<>(before);
        when(ec2.describeNetworkInterfaces("us-east-1", List.of("eni-node"), Map.of()))
                .thenAnswer(invocation -> new NetworkInterfaceListResult(List.of(stored.get()), null));
        when(ec2.assignIpv6Addresses("us-east-1", "eni-node", List.of("2001:db8::2"), null))
                .thenAnswer(invocation -> {
                    stored.set(both);
                    return List.of("2001:db8::2");
                });
        doThrow(new IllegalStateException("the test ends here")).when(firewall)
                .createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap());
        LoadBalancer balancer = networkLoadBalancer("static");
        balancer.setSecurityGroups(List.of());
        balancer.setBackendNetworkInterfaceIds(new ArrayList<>(List.of("eni-node")));
        AvailabilityZone zone = zone("subnet-a", "10.0.1.10");
        zone.setIpv6Address("2001:db8::2");
        balancer.setAvailabilityZones(List.of(zone));

        assertThrows(IllegalStateException.class, () -> manager.reconcile(balancer, () -> {}));
        assertEquals(List.of("eni-node"), balancer.getBackendNetworkInterfaceIds());
        verify(ec2, never()).unassignIpv6Addresses(anyString(), anyString(), anyList());

        runs(manager, balancer, new ElbV2VpcNetworkManager.Attachment("eni-node", "helper", "172.18.0.9", "172.18.0.2"));
        manager.reconcile(balancer, () -> {});
        assertEquals(List.of("eni-node"), balancer.getBackendNetworkInterfaceIds());
        verify(ec2).assignIpv6Addresses("us-east-1", "eni-node", List.of("2001:db8::2"), null);
        verify(ec2).unassignIpv6Addresses("us-east-1", "eni-node", List.of("2001:db8::1"));
    }

    @Test
    void aChangeOfTheAddressTypeTakesTheWayToARunningNodeAwayAndMakesItAgain() throws Exception {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        NetworkInterface node = nodeInterface("eni-node", "10.0.1.10");
        node.setIpv6Addresses(List.of("2001:db8::1"));
        when(ec2.describeNetworkInterfaces("us-east-1", List.of("eni-node"), Map.of()))
                .thenAnswer(invocation -> new NetworkInterfaceListResult(List.of(node), null));
        when(ec2.unassignIpv6Addresses("us-east-1", "eni-node", List.of("2001:db8::1"))).thenAnswer(invocation -> {
            node.setIpv6Addresses(List.of());
            return List.of("2001:db8::1");
        });
        when(ec2.assignIpv6Addresses("us-east-1", "eni-node", List.of(), 1)).thenAnswer(invocation -> {
            node.setIpv6Addresses(List.of("2001:db8::2"));
            return List.of("2001:db8::2");
        });
        when(ec2.serveIpv6Frontend("us-east-1", "subnet-a", "vpc-network", "helper", "10.0.1.10", "fd00::2"))
                .thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(4567);
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        ElbV2FrontendManager frontends = mock(ElbV2FrontendManager.class);
        when(frontends.enabled()).thenReturn(true);
        ElbV2VpcNetworkManager owner = new ElbV2VpcNetworkManager(config, ec2, firewall, lifecycle, networks, frontends);
        LoadBalancer balancer = networkLoadBalancer("changed");
        balancer.setScheme("internet-facing");
        balancer.setSecurityGroups(List.of());
        balancer.setBackendNetworkInterfaceIds(new ArrayList<>(List.of("eni-node")));
        balancer.setAvailabilityZones(List.of(zone("subnet-a", "10.0.1.10")));
        runs(owner, balancer, new ElbV2VpcNetworkManager.Attachment("eni-node", "helper", "172.18.0.9", "172.18.0.2",
                "fd00::2", "vpc-network", true));

        List<Boolean> registered = new ArrayList<>();
        doAnswer(invocation -> registered.add(
                invocation.<SecurityGroupNftCompiler.Endpoint>getArgument(0).ipv6InVpc()))
                .when(firewall).register(any(), eq("helper"), anyMap());
        for (String type : List.of("dualstack", "ipv4", "dualstack")) {
            balancer.setIpAddressType(type);
            owner.reconcile(balancer, () -> {});
        }
        assertEquals(List.of(true, false, true), registered);
        verify(ec2).unassignIpv6Addresses("us-east-1", "eni-node", List.of("2001:db8::1"));
        verify(ec2).assignIpv6Addresses("us-east-1", "eni-node", List.of(), 1);
        InOrder order = inOrder(ec2);
        order.verify(ec2).withdrawIpv6Frontend("helper");
        order.verify(ec2).serveIpv6Frontend("us-east-1", "subnet-a", "vpc-network", "helper", "10.0.1.10", "fd00::2");
        verify(ec2, times(1)).serveIpv6Frontend(any(), any(), any(), any(), any(), any());
    }

    /**
     * Catches: an IPv4-only node had the IPv6 address of Docker's network and lost that of its subnet once it was
     * protected, so each namespace that may reach all of IPv6 was written anew when it came and when it went.
     */
    @Test
    void anIpv4OnlyNodeStartsWithoutIpv6AlsoAfterARestartAndAnotherTakesItsPlaceForDualstack() throws Exception {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        NetworkInterface node = nodeInterface("eni-node", "10.0.1.10");
        List<String> calls = new ArrayList<>();
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenAnswer(invocation -> {
                    node.setIpv6Addresses(List.of("2001:db8::1"));
                    return node;
                });
        when(ec2.describeNetworkInterfaces("us-east-1", List.of("eni-node"), Map.of()))
                .thenAnswer(invocation -> new NetworkInterfaceListResult(List.of(node), null));
        when(ec2.unassignIpv6Addresses("us-east-1", "eni-node", List.of("2001:db8::1"))).thenAnswer(invocation -> {
            calls.add("address off");
            node.setIpv6Addresses(List.of());
            return List.of("2001:db8::1");
        });
        when(ec2.assignIpv6Addresses("us-east-1", "eni-node", List.of(), 1)).thenAnswer(invocation -> {
            node.setIpv6Addresses(List.of("2001:db8::2"));
            return List.of("2001:db8::2");
        });
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenAnswer(invocation -> {
                    calls.add("ipv4");
                    return new SecurityGroupFirewallManager.Namespace("helper", "127.0.0.1", null);
                });
        when(firewall.createNamespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap(), anyMap(),
                any(), any(), eq(true))).thenAnswer(invocation -> {
                    calls.add("dualstack");
                    return new SecurityGroupFirewallManager.Namespace("both", "127.0.0.1", "fd00::2");
                });
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of("vpc-network"));
        when(networks.attach(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), eq(true)))
                .thenReturn(Optional.of("vpc-network"));
        ArgumentCaptor<List<SecurityGroupFirewallManager.Protection>> batch = ArgumentCaptor.captor();
        doThrow(new IllegalStateException("the test ends here")).when(firewall).registerAll(batch.capture());
        when(config.tls().httpsPort()).thenReturn(4567);
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        LoadBalancer balancer = networkLoadBalancer("ipv4");
        balancer.setScheme("internet-facing");
        balancer.setSecurityGroups(new ArrayList<>());
        balancer.setAvailabilityZones(List.of(zone("subnet-a")));
        balancer.setIpAddressType("ipv4");
        ElbV2VpcNetworkManager owner = frontendsWith(ec2);

        for (ElbV2VpcNetworkManager floci : List.of(owner, frontendsWith(ec2))) {
            assertThrows(IllegalStateException.class, () -> floci.reconcile(balancer, () -> {}));
            assertEquals(List.of(), batch.getValue().getFirst().endpoint().logicalIpv6Addresses());
            assertNull(batch.getValue().getFirst().endpoint().transportIpv6Address());
        }
        assertEquals(List.of("address off", "ipv4", "ipv4"), calls, "the firewall never knows the address");

        calls.clear();
        runs(owner, balancer, new ElbV2VpcNetworkManager.Attachment("eni-node", "helper", "127.0.0.1", "127.0.0.1",
                null, null, false, true));
        owner.reconcile(balancer, () -> {});
        assertEquals(List.of(), calls, "it goes on while the type stays");
        balancer.setIpAddressType("dualstack");
        assertThrows(IllegalStateException.class, () -> owner.reconcile(balancer, () -> {}));
        assertEquals(List.of("dualstack"), calls);
        assertEquals("fd00::2", batch.getValue().getFirst().endpoint().transportIpv6Address());
        assertEquals(List.of("2001:db8::2"), batch.getValue().getFirst().endpoint().logicalIpv6Addresses());
    }

    /** As after a start of the node's processes, which need Docker. */
    @SuppressWarnings("unchecked")
    private static void runs(ElbV2VpcNetworkManager owner, LoadBalancer balancer, ElbV2VpcNetworkManager.Attachment node)
            throws Exception {
        Field attachments = ElbV2VpcNetworkManager.class.getDeclaredField("attachments");
        attachments.setAccessible(true);
        ((Map<String, List<ElbV2VpcNetworkManager.Attachment>>) attachments.get(owner))
                .put(balancer.getLoadBalancerArn(), List.of(node));
    }

    @Test
    void aSubnetIsServedWhileTheLoadBalancersInterfaceHasTheZonesAddresses() {
        nativeDocker();
        LoadBalancer balancer = networkLoadBalancer("static");
        List<AvailabilityZone> zones = List.of(zone("subnet-a", "10.0.1.10"), zone("subnet-b", "10.0.1.10"));
        assertEquals(Set.of(), manager.subnetsServed(balancer, zones));

        balancer.setBackendNetworkInterfaceIds(new ArrayList<>(List.of("eni-old")));
        when(ec2.describeNetworkInterfaces("111111111111", "us-east-1", List.of(),
                Map.of("network-interface-id", List.of("eni-old")))).thenReturn(
                        new NetworkInterfaceListResult(List.of(nodeInterface("eni-old", "10.0.1.10")), null));
        assertEquals(Set.of("subnet-a"), manager.subnetsServed(balancer, zones));
        assertEquals(Set.of(), manager.subnetsServed(balancer, List.of(zone("subnet-a", "10.0.1.11"))));
        AvailabilityZone zone = zone("subnet-a", "10.0.1.10");
        zone.setIpv6Address("2001:db8::1");
        assertEquals(Set.of(), manager.subnetsServed(balancer, List.of(zone)));
    }

    private static NetworkInterface nodeInterface(String id, String address) {
        NetworkInterface eni = networkInterface(address);
        eni.setNetworkInterfaceId(id);
        eni.setSubnetId("subnet-a");
        eni.setVpcId("vpc-a");
        return eni;
    }

    private static AvailabilityZone zone(String subnet, String privateAddress) {
        AvailabilityZone zone = zone(subnet);
        zone.setPrivateIpv4Address(privateAddress);
        return zone;
    }

    /** Interfaces that register together share one refresh of every protected namespace's policy. */
    @Test
    void aLoadBalancersZonesConnectTogetherAndEveryOneEndsBeforeAFailureIsReported() {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        LoadBalancer balancer = new LoadBalancer();
        balancer.setType("network");
        balancer.setRegion("us-east-1");
        balancer.setVpcId("vpc-a");
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/api/123");
        balancer.setSecurityGroups(List.of("sg-node"));
        balancer.setAvailabilityZones(List.of(zone("subnet-a"), zone("subnet-b"), zone("subnet-c")));
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenAnswer(invocation -> {
                    NetworkInterface eni = new NetworkInterface();
                    eni.setNetworkInterfaceId("eni-" + invocation.getArgument(1));
                    eni.setSubnetId(invocation.getArgument(1));
                    return eni;
                });
        CountDownLatch connecting = new CountDownLatch(3);
        Set<String> ended = ConcurrentHashMap.newKeySet();
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenAnswer(invocation -> {
                    connecting.countDown();
                    assertTrue(connecting.await(10, TimeUnit.SECONDS), "every zone must connect at once");
                    ended.add(invocation.getArgument(1));
                    throw new IllegalStateException("no namespace for " + invocation.getArgument(1));
                });

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.reconcile(balancer, () -> {}));

        assertEquals("no namespace for alb-eni-subnet-a", failure.getMessage());
        assertEquals(List.of("no namespace for alb-eni-subnet-b", "no namespace for alb-eni-subnet-c"),
                Arrays.stream(failure.getSuppressed()).map(Throwable::getMessage).toList());
        assertEquals(Set.of("alb-eni-subnet-a", "alb-eni-subnet-b", "alb-eni-subnet-c"), ended);
        assertEquals(List.of("eni-subnet-a", "eni-subnet-b", "eni-subnet-c"), balancer.getBackendNetworkInterfaceIds(),
                "every interface stays recorded for the delete that cleans up");
    }

    @Test
    void loadBalancersStartSideBySideAndAResetWaitsForTheirEnd() throws Exception {
        DockerClient docker = nativeDocker();
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of());
        when(ec2.createNetworkInterface(anyString(), anyString(), anyString(), any(), anyList(), anyList(), anyList()))
                .thenAnswer(invocation -> {
                    NetworkInterface eni = new NetworkInterface();
                    eni.setNetworkInterfaceId("eni-" + invocation.getArgument(1));
                    eni.setSubnetId(invocation.getArgument(1));
                    return eni;
                });
        CountDownLatch starting = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger ended = new AtomicInteger();
        when(firewall.createIpv4Namespace(anyString(), anyString(), anyString(), anyString(), any(), anyMap()))
                .thenAnswer(invocation -> {
                    starting.countDown();
                    assertTrue(finish.await(10, TimeUnit.SECONDS));
                    ended.incrementAndGet();
                    throw new IllegalStateException("the test ends here");
                });
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> starts = Stream.of("first", "second").<Future<?>>map(name -> callers.submit(
                    () -> manager.reconcile(networkLoadBalancer(name), () -> {}))).toList();
            assertTrue(starting.await(10, TimeUnit.SECONDS), "both must start at once");

            Future<Integer> reset = callers.submit(() -> {
                manager.beforeReset();
                return ended.get();
            });
            TimeUnit.MILLISECONDS.sleep(200);
            assertFalse(reset.isDone(), "a reset waits for the starts that have begun");
            finish.countDown();

            assertEquals(2, reset.get(10, TimeUnit.SECONDS));
            for (Future<?> start : starts) {
                assertEquals("the test ends here", assertThrows(ExecutionException.class, start::get).getCause().getMessage());
            }
        }
        assertThrows(IllegalStateException.class, () -> manager.reconcile(networkLoadBalancer("late"), () -> {}));
        assertEquals(2, ended.get(), "nothing starts during a reset");
    }

    private static LoadBalancer networkLoadBalancer(String name) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setType("network");
        balancer.setRegion("us-east-1");
        balancer.setVpcId("vpc-a");
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/net/" + name + "/123");
        balancer.setSecurityGroups(List.of("sg-node"));
        balancer.setAvailabilityZones(List.of(zone("subnet-" + name)));
        return balancer;
    }

    private static AvailabilityZone zone(String subnet) {
        AvailabilityZone zone = new AvailabilityZone();
        zone.setSubnetId(subnet);
        return zone;
    }

    private DockerClient nativeDocker() {
        when(firewall.enabled()).thenReturn(true);
        when(networks.enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("this-run"));
        // Asked from several threads, which cannot have the mock make up an answer at the same time.
        when(config.storage().persistentPath()).thenReturn(null);
        when(config.services().ec2().guestIpv6()).thenReturn(false);
        when(config.services().elbv2().mock()).thenReturn(false);
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        return docker;
    }

    private LoadBalancer storedLoadBalancer() {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setType("application");
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/api/123");
        balancer.setRegion("us-east-1");
        balancer.setBackendNetworkInterfaceIds(new ArrayList<>(List.of("eni-first")));
        return balancer;
    }

    private Container helper(String id, String owner, String service) {
        Container helper = mock(Container.class);
        when(helper.getId()).thenReturn(id);
        when(helper.getLabels()).thenReturn(Map.of(ContainerStorageHelper.OWNER_LABEL, owner,
                ContainerStorageHelper.SERVICE_LABEL, service,
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true",
                ElbV2VpcNetworkManager.ENI_LABEL, "eni-" + id,
                ElbV2VpcNetworkManager.BALANCER_LABEL, "balancer"));
        return helper;
    }
}
