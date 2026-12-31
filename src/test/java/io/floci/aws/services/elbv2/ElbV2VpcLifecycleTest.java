package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElbV2VpcLifecycleTest {
    private static final String REGION = "us-west-2";
    private final ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final ElbV2Service service = new ElbV2Service(networks);

    @BeforeEach
    void prepare() {
        service.regionResolver = new RegionResolver(REGION, "111111111111");
        service.ec2Service = ec2;
        when(networks.enabled()).thenReturn(true);
        when(ec2.supplyWithSubnetReferencesHeld(eq(REGION), any()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(ec2).runWithSubnetReferencesHeld(eq(REGION), any());
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(ec2).runWithAddressesHeld(any());
        List<Subnet> subnets = List.of(subnet("subnet-a", REGION + "a"), subnet("subnet-b", REGION + "b"));
        ElbV2ServiceTest.stubSecurityGroups(ec2, subnets.getFirst().getVpcId());
        when(ec2.describeSubnetsForNewResources(REGION, List.of("subnet-a", "subnet-b"))).thenReturn(subnets);
        for (Subnet subnet : subnets) {
            when(ec2.requireSubnet(REGION, subnet.getSubnetId())).thenReturn(subnet);
        }
    }

    @Test
    void creationIsNotActiveBeforeTheBackendNetworkIsReady() {
        doAnswer(call -> {
            LoadBalancer balancer = call.getArgument(0);
            assertEquals("provisioning", balancer.getState());
            balancer.getBackendNetworkInterfaceIds().add("eni-owned");
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(networks).reconcile(any(), any());
        LoadBalancer balancer = create();
        assertEquals("active", balancer.getState());
        assertEquals(List.of("eni-owned"), service.getLoadBalancer(REGION,
                balancer.getLoadBalancerArn()).getBackendNetworkInterfaceIds());
    }

    @Test
    void aRequestIsAnsweredBeforeTheNodesRun() {
        AtomicReference<Consumer<RuntimeException>> ended = startsInTheBackground();

        LoadBalancer balancer = request();

        assertEquals("provisioning", balancer.getState());
        assertEquals(List.of("eni-owned"), balancer.getBackendNetworkInterfaceIds());
        assertSame(balancer, request(), "a repeated request finds it as it is");
        ended.get().accept(null);
        assertEquals("active", balancer.getState());
        assertSame(balancer, request());
        verify(networks, times(1)).start(any(), any(), any(), any());
        verify(networks, never()).reconcile(any(), any());
    }

    @Test
    void aLoadBalancerWhoseNodesCannotRunHasFailedAndARepeatedRequestTriesAgain() {
        AtomicReference<Consumer<RuntimeException>> ended = startsInTheBackground();
        LoadBalancer balancer = request();

        ended.get().accept(new IllegalStateException("Docker unavailable"));

        assertEquals("failed", service.getLoadBalancer(REGION, balancer.getLoadBalancerArn()).getState());
        assertSame(balancer, request());
        assertEquals("provisioning", balancer.getState());
        ended.get().accept(null);
        assertEquals("active", balancer.getState());
        verify(networks, times(2)).start(eq(balancer), any(), any(), any());
    }

    @Test
    void aRepeatedRequestThatCannotMakeTheInterfacesKeepsTheFailedLoadBalancerItFound() {
        AtomicReference<Consumer<RuntimeException>> ended = startsInTheBackground();
        LoadBalancer balancer = request();
        ended.get().accept(new IllegalStateException("Docker unavailable"));
        doThrow(new IllegalStateException("no free address")).when(networks).start(any(), any(), any(), any());

        assertEquals("no free address", assertThrows(IllegalStateException.class, this::request).getMessage());

        assertSame(balancer, service.getLoadBalancer(REGION, balancer.getLoadBalancerArn()));
        assertEquals("failed", balancer.getState());
        verify(networks, never()).release(any(), any());
    }

    @Test
    void aRequestThatCannotMakeTheInterfacesLeavesNoLoadBalancer() {
        when(networks.needsNetwork(any())).thenReturn(true);
        doThrow(new IllegalStateException("no free address")).when(networks).start(any(), any(), any(), any());

        assertThrows(IllegalStateException.class, this::request);

        assertTrue(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
    }

    @Test
    void aLoadBalancerDeletedBeforeItsNodesRunLeavesNone() {
        AtomicReference<Consumer<RuntimeException>> ended = startsInTheBackground();
        LoadBalancer balancer = request();
        ArgumentCaptor<BooleanSupplier> wanted = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(networks).start(eq(balancer), any(), wanted.capture(), any());
        assertTrue(wanted.getValue().getAsBoolean());

        service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());

        assertFalse(wanted.getValue().getAsBoolean());
        verify(networks, timeout(20_000)).release(eq(balancer), any());
        ended.get().accept(null);
        verify(networks, times(2)).release(eq(balancer), any());
        assertEquals("provisioning", balancer.getState());
    }

    /** The network manager makes the interface at once, and what the test accepts for it ends the start. */
    private AtomicReference<Consumer<RuntimeException>> startsInTheBackground() {
        AtomicReference<Consumer<RuntimeException>> ended = new AtomicReference<>();
        when(networks.needsNetwork(any())).thenReturn(true);
        doAnswer(call -> {
            List<String> interfaces = call.<LoadBalancer>getArgument(0).getBackendNetworkInterfaceIds();
            if (interfaces.isEmpty()) {
                interfaces.add("eni-owned");
            }
            ended.set(call.getArgument(3));
            return null;
        }).when(networks).start(any(), any(), any(), any());
        return ended;
    }

    private LoadBalancer request() {
        return request(List.of("sg-original"));
    }

    private LoadBalancer request(List<String> securityGroups) {
        return service.createLoadBalancerRequest(REGION, "requested", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), securityGroups, Map.of());
    }

    // Catches: a client that retries its request and is told that its own load balancer has other settings.
    @Test
    void aRepeatedRequestWithoutSecurityGroupsFindsTheLoadBalancerThatTookTheDefaultGroup() {
        startsInTheBackground();
        SecurityGroup byDefault = new SecurityGroup();
        byDefault.setGroupId("sg-default");
        when(ec2.defaultSecurityGroupOf(REGION, "vpc-native")).thenReturn(Optional.of(byDefault));
        LoadBalancer balancer = request(List.of());
        // As ElbV2VpcNetworkManager does once the load balancer's interfaces are there.
        balancer.setSecurityGroups(List.of("sg-default"));

        assertSame(balancer, request(List.of()));
        assertSame(balancer, request(List.of("sg-default")));

        balancer.setSecurityGroups(List.of("sg-default", "sg-other"));
        assertEquals("DuplicateLoadBalancerName",
                assertThrows(AwsException.class, () -> request(List.of())).getErrorCode());
    }

    @Test
    void failedPreparationRemovesTheBalancerOnlyAfterOwnedCleanup() {
        doThrow(new IllegalStateException("proxy failed")).when(networks).reconcile(any(), any());
        doAnswer(call -> {
            LoadBalancer balancer = call.getArgument(0);
            assertSame(balancer, service.getLoadBalancer(REGION, balancer.getLoadBalancerArn()));
            return null;
        }).when(networks).release(any(), any());
        assertThrows(IllegalStateException.class, this::create);
        verify(networks).release(any(), any());
        assertTrue(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
    }

    @Test
    void failedCleanupKeepsTheOwnerAvailableForADeletionRetry() {
        LoadBalancer balancer = create();
        balancer.getBackendNetworkInterfaceIds().add("eni-owned");
        doThrow(new IllegalStateException("Docker unavailable")).when(networks).release(eq(balancer), any());
        assertThrows(IllegalStateException.class, () -> service.deleteLoadBalancer(REGION, balancer.getLoadBalancerArn()));
        assertSame(balancer, service.getLoadBalancer(REGION, balancer.getLoadBalancerArn()));
        assertEquals(List.of("eni-owned"), balancer.getBackendNetworkInterfaceIds());
        doNothing().when(networks).release(eq(balancer), any());
        service.deleteLoadBalancer(REGION, balancer.getLoadBalancerArn());
        assertTrue(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
    }

    @Test
    void aRequestedDeletionIsAnsweredBeforeTheNetworkInterfacesAreGone() throws Exception {
        LoadBalancer balancer = create();
        balancer.getBackendNetworkInterfaceIds().add("eni-owned");
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        doAnswer(call -> {
            assertTrue(blocked.await(20, TimeUnit.SECONDS));
            released.countDown();
            return null;
        }).when(networks).release(eq(balancer), any());

        service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());

        assertEquals("LoadBalancerNotFound", assertThrows(AwsException.class, () -> service.describeLoadBalancers(
                REGION, List.of(balancer.getLoadBalancerArn()), null, null, null)).getErrorCode());
        assertNotEquals(balancer.getLoadBalancerArn(), create().getLoadBalancerArn(), "Its name is free again");
        // Repeated, as a client does that got no answer in time, it succeeds and releases nothing twice.
        service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());
        blocked.countDown();
        assertTrue(released.await(20, TimeUnit.SECONDS));
        verify(networks, times(1)).release(any(), any());
    }

    @Test
    void aRefusedDeletionReleasesNoNetworkInterface() {
        LoadBalancer balancer = create();
        String arn = balancer.getLoadBalancerArn();
        balancer.getBackendNetworkInterfaceIds().add("eni-owned");
        service.modifyLoadBalancerAttributes(REGION, arn, Map.of("deletion_protection.enabled", "true"));

        assertThrows(AwsException.class, () -> service.startLoadBalancerDeletion(REGION, arn));
        assertThrows(AwsException.class, () -> service.deleteLoadBalancer(REGION, arn));

        verify(networks, never()).release(any(), any());
        assertSame(balancer, service.getLoadBalancer(REGION, arn));
    }

    @Test
    void whatCouldNotBeReleasedIsReleasedInTheNextAttempt() {
        LoadBalancer balancer = create();
        balancer.getBackendNetworkInterfaceIds().add("eni-owned");
        doThrow(new IllegalStateException("Docker unavailable")).doNothing().when(networks).release(eq(balancer), any());

        service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());

        verify(networks, timeout(20_000).times(2)).release(eq(balancer), any());
    }

    // Catches: an interface that stays in use for minutes while the log says nothing, or not which one.
    @Test
    void anInterfaceThatIsReleasedLateIsNamedInTheLog() {
        LoadBalancer balancer = create();
        balancer.getBackendNetworkInterfaceIds().addAll(List.of("eni-first", "eni-second"));
        service.slowRelease = Duration.ZERO;
        CountDownLatch ended = new CountDownLatch(1);
        doAnswer(call -> {
            balancer.getBackendNetworkInterfaceIds().remove("eni-first");
            call.<Runnable>getArgument(1).run();
            throw new IllegalStateException("Docker unavailable");
        }).doAnswer(call -> {
            balancer.getBackendNetworkInterfaceIds().remove("eni-second");
            call.<Runnable>getArgument(1).run();
            ended.countDown();
            return null;
        }).when(networks).release(eq(balancer), any());

        List<String> logged = LogCapture.formattedCalling(ElbV2Service.class, () -> {
            service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());
            assertTrue(ended.await(20, TimeUnit.SECONDS));
            return null;
        });

        String free = "The network interfaces [%s] of the deleted load balancer " + balancer.getLoadBalancerArn()
                + " became free after ";
        assertEquals(1, logged.stream().filter(line -> line.startsWith(free.formatted("eni-first"))).count(),
                logged::toString);
        assertEquals(1, logged.stream().filter(line -> line.startsWith(free.formatted("eni-second"))).count(),
                logged::toString);
        assertEquals(1, logged.stream().filter(line -> line.startsWith("The network interfaces [eni-second] of the deleted"
                + " load balancer " + balancer.getLoadBalancerArn() + " are still in use after ")).count(),
                logged::toString);
    }

    @Test
    void anInterfaceThatIsReleasedAtOnceIsNotInTheLog() {
        LoadBalancer balancer = create();
        balancer.getBackendNetworkInterfaceIds().add("eni-owned");
        CountDownLatch ended = new CountDownLatch(1);
        doAnswer(call -> {
            balancer.getBackendNetworkInterfaceIds().clear();
            call.<Runnable>getArgument(1).run();
            ended.countDown();
            return null;
        }).when(networks).release(eq(balancer), any());

        List<String> logged = LogCapture.formattedCalling(ElbV2Service.class, () -> {
            service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());
            assertTrue(ended.await(20, TimeUnit.SECONDS));
            return null;
        });

        assertTrue(logged.stream().noneMatch(line -> line.contains("eni-owned")), logged::toString);
    }

    @Test
    void aFlociThatEndsBeforeTheInterfacesAreGoneReleasesThemAtItsNextStart() throws Exception {
        StorageFactory storage = ElbV2ServiceTest.sharedStorageFactory();
        service.storageFactory = storage;
        service.initializeStorage();
        LoadBalancer balancer = create();
        balancer.getBackendNetworkInterfaceIds().add("eni-owned");
        CountDownLatch ended = new CountDownLatch(1);
        CountDownLatch asked = new CountDownLatch(1);
        doAnswer(call -> {
            asked.countDown();
            ended.await();
            return null;
        }).when(networks).release(any(), any());
        service.startLoadBalancerDeletion(REGION, balancer.getLoadBalancerArn());
        assertTrue(asked.await(20, TimeUnit.SECONDS));

        ElbV2VpcNetworkManager laterNetworks = mock(ElbV2VpcNetworkManager.class);
        ElbV2Service later = new ElbV2Service(laterNetworks);
        later.regionResolver = service.regionResolver;
        later.ec2Service = ec2;
        later.storageFactory = storage;
        later.initializeStorage();
        later.restorePersistedRuntime();

        verify(laterNetworks, timeout(20_000)).release(argThat(left ->
                balancer.getLoadBalancerArn().equals(left.getLoadBalancerArn())
                        && List.of("eni-owned").equals(left.getBackendNetworkInterfaceIds())), any());
        ended.countDown();
    }

    @Test
    void failedSecurityGroupUpdateRestoresThePreviousAssociation() {
        LoadBalancer balancer = create();
        doAnswer(call -> {
            LoadBalancer current = call.getArgument(0);
            if (current.getSecurityGroups().contains("sg-invalid")) {
                throw new IllegalStateException("Unknown security group");
            }
            assertEquals(List.of("sg-original"), current.getSecurityGroups());
            return null;
        }).when(networks).reconcile(eq(balancer), any());
        assertThrows(IllegalStateException.class,
                () -> service.setSecurityGroups(REGION, balancer.getLoadBalancerArn(), List.of("sg-invalid")));
        assertEquals(List.of("sg-original"), balancer.getSecurityGroups());
        assertFalse(service.describeLoadBalancers(REGION, null, null, null, null).isEmpty());
    }

    @Test
    void failedSubnetPreparationRestoresThePreviousSubnetsAndIpSettings() {
        LoadBalancer balancer = create();
        Subnet replacement = subnet("subnet-c", REGION + "c");
        when(ec2.requireSubnet(REGION, "subnet-c")).thenReturn(replacement);
        when(ec2.describeSubnetsForNewResources(REGION, List.of("subnet-a", "subnet-c")))
                .thenReturn(List.of(subnet("subnet-a", REGION + "a"), replacement));
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(ec2).runWithSubnetReferencesHeld(eq(REGION), any());
        doAnswer(call -> {
            LoadBalancer current = call.getArgument(0);
            if (current.getAvailabilityZones().stream().anyMatch(zone -> "subnet-c".equals(zone.getSubnetId()))) {
                throw new IllegalStateException("No namespace capacity");
            }
            return null;
        }).when(networks).reconcile(eq(balancer), any());
        assertThrows(IllegalStateException.class, () -> service.setSubnetsFromRequest(REGION,
                balancer.getLoadBalancerArn(), List.of("subnet-a", "subnet-c"), Map.of(),
                new ElbV2Service.IpSettings("dualstack", "on")));
        assertEquals(List.of("subnet-a", "subnet-b"), balancer.getAvailabilityZones().stream()
                .map(AvailabilityZone::getSubnetId).toList());
        assertEquals("ipv4", balancer.getIpAddressType());
        assertNull(balancer.getEnablePrefixForIpv6SourceNat());
    }

    /** Whoever was given an Elastic IP while the load balancer had left it keeps it. */
    @Test
    void aFailedSubnetChangeGoesBackToTheElasticIpsThatAreStillFree() {
        for (String allocation : List.of("eipalloc-kept", "eipalloc-taken", "eipalloc-released")) {
            Address elasticIp = new Address();
            elasticIp.setPublicIp("203.0.113.10");
            when(ec2.describeAddresses(REGION, List.of(allocation), Map.of())).thenReturn(List.of(elasticIp));
        }
        Map<String, SubnetAddresses> addresses = Map.of("subnet-a", new SubnetAddresses("eipalloc-kept", null, null),
                "subnet-b", new SubnetAddresses("eipalloc-taken", null, null),
                "subnet-c", new SubnetAddresses("eipalloc-released", null, null));
        LoadBalancer balancer = networkLoadBalancer("internet-facing", "ipv4", addresses);
        String association = balancer.getAvailabilityZones().getFirst().getAssociationId();
        failsOn("subnet-d", () -> {
            when(ec2.isElasticIpTaken(REGION, "eipalloc-taken")).thenReturn(true);
            when(ec2.describeAddresses(REGION, List.of("eipalloc-released"), Map.of())).thenReturn(List.of());
        });

        assertThrows(IllegalStateException.class,
                () -> service.setSubnets(REGION, balancer.getLoadBalancerArn(), List.of("subnet-d")));

        assertEquals(Map.of("subnet-a", addresses.get("subnet-a")), ElbV2Service.subnetAddresses(balancer));
        AvailabilityZone kept = balancer.getAvailabilityZones().getFirst();
        assertEquals("203.0.113.10", kept.getIpAddress());
        assertEquals(association, kept.getAssociationId());
        for (AvailabilityZone zone : balancer.getAvailabilityZones().subList(1, 3)) {
            assertNull(zone.getIpAddress());
            assertNull(zone.getAssociationId());
        }
        assertEquals("active", balancer.getState());
    }

    @Test
    void aFailedSubnetChangeGoesBackToTheSubnetAddressesThatAreStillFreeOrOnItsInterface() {
        AwsException inUse = new AwsException("InvalidIPAddress.InUse", "is in use.", 400);
        Map<String, SubnetAddresses> addresses = Map.of(
                "subnet-a", new SubnetAddresses(null, "10.0.1.10", "2001:db8:1::10"),
                "subnet-b", new SubnetAddresses(null, "10.0.2.10", "2001:db8:2::10"),
                "subnet-c", new SubnetAddresses(null, "10.0.3.10", "2001:db8:3::10"));
        addresses.forEach((subnet, given) -> {
            when(ec2.requireFreePrivateIp(REGION, subnet, given.privateIpv4Address(), null))
                    .thenReturn(given.privateIpv4Address());
            when(ec2.requireFreeIpv6Address(REGION, subnet, given.ipv6Address(), null))
                    .thenReturn(given.ipv6Address());
        });
        LoadBalancer balancer = networkLoadBalancer("internal", "dualstack", addresses);
        failsOn("subnet-d", () -> {
            when(networks.subnetsServed(eq(balancer), any())).thenReturn(Set.of("subnet-a"));
            when(ec2.requireFreePrivateIp(REGION, "subnet-a", "10.0.1.10", null)).thenThrow(inUse);
            when(ec2.requireFreeIpv6Address(REGION, "subnet-a", "2001:db8:1::10", null)).thenThrow(inUse);
            when(ec2.requireFreePrivateIp(REGION, "subnet-b", "10.0.2.10", null)).thenThrow(inUse);
            when(ec2.requireFreeIpv6Address(REGION, "subnet-c", "2001:db8:3::10", null)).thenThrow(inUse);
        });

        assertThrows(IllegalStateException.class,
                () -> service.setSubnets(REGION, balancer.getLoadBalancerArn(), List.of("subnet-d")));

        assertEquals(Map.of("subnet-a", addresses.get("subnet-a"),
                        "subnet-b", new SubnetAddresses(null, null, "2001:db8:2::10"),
                        "subnet-c", new SubnetAddresses(null, "10.0.3.10", null)),
                ElbV2Service.subnetAddresses(balancer));
    }

    /** One zone in each of the subnets a, b and c, and a subnet d to move to. */
    private LoadBalancer networkLoadBalancer(String scheme, String ipAddressType,
                                             Map<String, SubnetAddresses> addresses) {
        for (String letter : List.of("a", "b", "c", "d")) {
            when(ec2.requireSubnet(REGION, "subnet-" + letter)).thenReturn(subnet("subnet-" + letter, REGION + letter));
        }
        when(ec2.describeSubnetsForNewResources(eq(REGION), any())).thenAnswer(call -> call.<List<String>>getArgument(1)
                .stream().map(id -> ec2.requireSubnet(REGION, id)).toList());
        return service.createLoadBalancerRequest(REGION, "static", scheme, "network", ipAddressType,
                List.of("subnet-a", "subnet-b", "subnet-c"), List.of(), Map.of(), null, addresses, null);
    }

    private void failsOn(String subnet, Runnable meanwhile) {
        doAnswer(call -> {
            if (call.<LoadBalancer>getArgument(0).getAvailabilityZones().stream()
                    .anyMatch(zone -> subnet.equals(zone.getSubnetId()))) {
                meanwhile.run();
                throw new IllegalStateException("No namespace capacity");
            }
            return null;
        }).when(networks).reconcile(any(), any());
    }

    @Test
    void persistedNetworkIsReconciledBeforeTargetMonitoringResumes() {
        LoadBalancer balancer = create();
        ElbV2HealthChecker health = mock(ElbV2HealthChecker.class);
        service.healthChecker = health;
        service.createTargetGroup(REGION, "restored-target", "HTTP", null, 8080, "vpc-native", "ip",
                "HTTP", "traffic-port", true, "/", 30, 5, 2, 2, "200", "ipv4", Map.of());
        clearInvocations(networks, health);
        service.restorePersistedRuntime();
        InOrder order = inOrder(networks, health);
        order.verify(networks).reconcile(eq(balancer), any());
        order.verify(health).startMonitoring(any());
        assertEquals("active", balancer.getState());
    }

    @Test
    void cloudFormationSnapshotRestorationReconcilesTheRestoredNetwork() {
        LoadBalancer balancer = create();
        Subnet legacy = subnet("subnet-legacy", REGION + "a");
        when(ec2.requireSubnet(REGION, "subnet-legacy")).thenReturn(legacy);
        when(ec2.describeSubnetsForNewResources(REGION, List.of("subnet-a", "subnet-b", "subnet-legacy")))
                .thenReturn(List.of(subnet("subnet-a", REGION + "a"), subnet("subnet-b", REGION + "b"), legacy));
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(ec2).runWithSubnetReferencesHeld(eq(REGION), any());
        clearInvocations(networks);
        service.restoreSubnetSnapshot(REGION, balancer.getLoadBalancerArn(),
                List.of("subnet-a", "subnet-b", "subnet-legacy"), Map.of());
        verify(networks).reconcile(eq(balancer), any());
        assertEquals(List.of("subnet-a", "subnet-b", "subnet-legacy"), balancer.getAvailabilityZones().stream()
                .map(AvailabilityZone::getSubnetId).toList());
    }

    private LoadBalancer create() {
        return service.createLoadBalancerRequest(REGION, "native-alb", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), List.of("sg-original"), Map.of());
    }

    private static Subnet subnet(String id, String zone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setAvailabilityZone(zone);
        subnet.setVpcId("vpc-native");
        subnet.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation("subnet-cidr-assoc-" + id, "2001:db8::/64", "us-east-1"));
        return subnet;
    }

    @Test
    void identicalActiveCreateDoesNotReconcileOrLoseExistingBackend() {
        LoadBalancer first = create();
        first.getBackendNetworkInterfaceIds().add("eni-ready");
        doThrow(new IllegalStateException("unrelated firewall reconciliation blocked"))
                .when(networks).reconcile(eq(first), any());
        assertSame(first, create());
        assertEquals("active", first.getState());
        assertEquals(List.of("eni-ready"), first.getBackendNetworkInterfaceIds());
        verify(networks, times(1)).reconcile(eq(first), any());
    }


    @Test
    void runtimeRestoreReconcilesBeforeReturningToActive() {
        LoadBalancer first = create();
        doAnswer(call -> {
            assertEquals("provisioning", first.getState());
            return null;
        }).when(networks).reconcile(eq(first), any());

        service.restorePersistedRuntime();

        assertEquals("active", first.getState());
        assertSame(first, create());
        verify(networks, times(2)).reconcile(eq(first), any());
    }


    @Test
    void failedRuntimeRestoreDoesNotLeaveAnActiveRetryFastPath() {
        LoadBalancer first = create();
        doThrow(new IllegalStateException("restore unavailable")).when(networks).reconcile(eq(first), any());
        service.restorePersistedRuntime();
        assertEquals("failed", first.getState());
        doNothing().when(networks).reconcile(eq(first), any());
        assertSame(first, create());
        assertEquals("active", first.getState());
        verify(networks, times(3)).reconcile(eq(first), any());
    }


    @Test
    void internalCreateStillRejectsAnExistingNameBeforeReconciliation() {
        LoadBalancer first = create();
        AwsException error = assertThrows(AwsException.class,
                () -> service.createLoadBalancer(REGION, "native-alb", "internal", "application", "ipv4",
                        List.of("subnet-a", "subnet-b"), List.of("sg-original"), Map.of()));
        assertEquals("DuplicateLoadBalancerName", error.getErrorCode());
        assertEquals("active", first.getState());
        verify(networks, times(1)).reconcile(eq(first), any());
    }

    @Test
    void changedCreateStillFailsBeforeRuntimeReconciliation() {
        LoadBalancer first = create();
        AwsException error = assertThrows(AwsException.class,
                () -> service.createLoadBalancerRequest(REGION, "native-alb", "internal", "application", "ipv4",
                        List.of("subnet-a", "subnet-b"), List.of("sg-other"), Map.of()));
        assertEquals("DuplicateLoadBalancerName", error.getErrorCode());
        verify(networks, times(1)).reconcile(eq(first), any());
    }

}
