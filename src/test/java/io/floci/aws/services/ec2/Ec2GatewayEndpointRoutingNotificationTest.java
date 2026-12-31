package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointExtras;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Gateway endpoint is a route-table target, so each change to it reconciles native packet routes. */
class Ec2GatewayEndpointRoutingNotificationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ANOTHERS_VPC = "vpc-0123456789abcdef0";

    @Test
    void gatewayEndpointLifecycleReconcilesRoutingAndInterfaceEndpointsDoNot() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.199.0.0/16", false).getVpcId();
        String table = service.describeRouteTables(REGION, List.of(), Map.of()).stream()
                .filter(candidate -> vpc.equals(candidate.getVpcId())).findFirst().orElseThrow().getRouteTableId();

        service.createVpcEndpoint(REGION, vpc, "com.amazonaws.vpce." + REGION + ".vpce-svc-0123456789abcdef0",
                "Interface", List.of(), List.of(), List.of(), null, null, List.of());
        verify(routing, never()).reconcile();

        String id = service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".s3", "Gateway",
                List.of(table), List.of(), List.of(), null, null, List.of()).getVpcEndpointId();
        verify(routing, times(1)).reconcile();
        service.modifyVpcEndpoint(REGION, id, List.of(), List.of(table), List.of(), List.of(), List.of(),
                List.of(), null, null, null);
        verify(routing, times(2)).reconcile();
        service.deleteVpcEndpoints(REGION, List.of(id));
        verify(routing, times(3)).reconcile();
    }

    @Test
    void anInterfaceEndpointWithAPrivateNameReconcilesOnCreateModifyAndDelete() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.198.0.0/16", false).getVpcId();

        VpcEndpoint endpoint = service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".inspector-scan",
                "Interface", List.of(), List.of(), List.of(), true, null, List.of());
        verify(routing, times(1)).reconcile();
        assertEquals("inspector-scan." + REGION + ".amazonaws.com", Ec2Service.endpointPrivateDnsName(endpoint));
        assertTrue(service.endpointDnsEntries(endpoint).stream()
                .anyMatch(entry -> entry.dnsName().equals(Ec2Service.endpointPrivateDnsName(endpoint))),
                "The routed name is the private name DnsEntries lists");

        service.modifyVpcEndpoint(REGION, endpoint.getVpcEndpointId(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), null, null, false);
        verify(routing, times(2)).reconcile();
        service.deleteVpcEndpoints(REGION, List.of(endpoint.getVpcEndpointId()));
        verify(routing, times(3)).reconcile();
    }

    /** Catches: a call that the endpoint's group refuses, let through while a route to an old address of it remains. */
    @Test
    void theGroupsOfAnEndpointDecideUntilNoRouteLeadsToItsOldAddresses() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.197.0.0/16", false).getVpcId();
        String first = service.createSubnet(REGION, vpc, "10.197.1.0/24", null).getSubnetId();
        String second = service.createSubnet(REGION, vpc, "10.197.2.0/24", null).getSubnetId();
        String id = interfaceEndpoint(service, vpc, first);
        Map<String, String> addresses = service.describeVpcEndpoints(REGION, List.of(id), Map.of()).getFirst()
                .getInterfaceAddresses();
        String old = addresses.get(first);
        assertEquals(List.of(old), decidedByGroups(service, vpc));
        List<List<String>> duringThePass = new ArrayList<>();
        doAnswer(invocation -> duringThePass.add(decidedByGroups(service, vpc))).when(routing).reconcile();

        VpcEndpoint moved = service.modifyVpcEndpoint(REGION, id, List.of(), List.of(), List.of(second),
                List.of(first), List.of(), List.of(), null, null, null);
        String current = moved.getInterfaceAddresses().get(second);
        assertEquals(List.of(current), decidedByGroups(service, vpc));
        service.modifyVpcEndpoint(REGION, id, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
                null, false);
        assertEquals(List.of(), decidedByGroups(service, vpc));
        service.modifyVpcEndpoint(REGION, id, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null,
                null, true);
        service.deleteVpcEndpoints(REGION, List.of(id));

        assertEquals(List.of(List.of(old, current), List.of(current), List.of(current), List.of(current)),
                duringThePass);
        assertEquals(List.of(), decidedByGroups(service, vpc));
    }

    /** Catches: a change of an endpoint that ends early what another change of it still holds. */
    @Test
    void eachOfTwoChangesAtOnceKeepsTheAddressesThatItGivesUp() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.196.0.0/16", false).getVpcId();
        List<String> subnets = Stream.of("10.196.1.0/24", "10.196.2.0/24", "10.196.3.0/24")
                .map(cidr -> service.createSubnet(REGION, vpc, cidr, null).getSubnetId()).toList();
        String id = interfaceEndpoint(service, vpc, subnets.getFirst());
        List<String> held = new ArrayList<>(decidedByGroups(service, vpc));
        HeldRoutes routes = new HeldRoutes(routing);
        List<Thread> changes = new ArrayList<>();
        try {
            for (int next = 1; next < 3; next++) {
                String gives = subnets.get(next - 1);
                String takes = subnets.get(next);
                changes.add(Thread.startVirtualThread(() -> service.modifyVpcEndpoint(REGION, id, List.of(), List.of(),
                        List.of(takes), List.of(gives), List.of(), List.of(), null, null, null)));
                routes.awaitPass();
                await().until(() -> service.describeVpcEndpoints(REGION, List.of(id), Map.of()).getFirst()
                        .getInterfaceAddresses().containsKey(takes));
                held.add(service.describeVpcEndpoints(REGION, List.of(id), Map.of()).getFirst()
                        .getInterfaceAddresses().get(takes));
                assertEquals(held, decidedByGroups(service, vpc));
            }
        } finally {
            routes.release();
        }
        for (Thread change : changes) {
            assertTrue(change.join(Duration.ofSeconds(10)));
        }
        assertEquals(held.subList(2, 3), decidedByGroups(service, vpc));
    }

    private static List<String> decidedByGroups(Ec2Service service, String vpc) {
        return service.serviceEndpoints(ACCOUNT, REGION, vpc).stream()
                .flatMap(endpoint -> endpoint.addresses().stream()).toList();
    }

    /**
     * A pass can take longer than a client of CreateVpcEndpoint waits, and one that repeats the call has two endpoints.
     * So the call doesn't wait for it: the endpoint is {@code pending} until it ends, as AWS answers.
     */
    @Test
    void creatingAnInterfaceEndpointDoesNotWaitForTheRoutes() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        HeldRoutes held = new HeldRoutes(routing);
        String id;
        try {
            VpcEndpoint created = startInterfaceEndpoint(service);
            id = created.getVpcEndpointId();
            held.awaitPass();

            assertEquals("pending", created.getState());
            assertEquals(List.of(created), service.describeVpcEndpoints(REGION, List.of(id),
                    List.of(Map.entry("vpc-endpoint-state", List.of("pending")))));
        } finally {
            held.release();
        }
        await().until(() -> "available".equals(stateOf(service, id)));
        verify(routing, times(1)).reconcile();
    }

    @Test
    void creatingAGatewayEndpointAnswersOnceItsRoutesAreThere() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.189.0.0/16", false).getVpcId();

        VpcEndpoint created = service.startVpcEndpointCreation(REGION, vpc, "com.amazonaws." + REGION + ".s3",
                "Gateway", List.of(), List.of(), List.of(), null, null, List.of(), List.of(), null, false,
                VpcEndpointExtras.NONE);

        assertEquals("available", created.getState());
        verify(routing, times(1)).reconcile();
    }

    /** The call has its answer, so nobody repeats it because another namespace failed the pass that writes the routes. */
    @Test
    void anEndpointWhoseNetworkFailsForTheMomentIsTriedAgain() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        service.endpointNetworkPause = Duration.ofMillis(1);
        doThrow(new IllegalStateException("a namespace is gone")).doThrow(new IllegalStateException("Docker is busy"))
                .doNothing().when(routing).reconcile();

        String id = startInterfaceEndpoint(service).getVpcEndpointId();

        await().until(() -> !"pending".equals(stateOf(service, id)));
        assertEquals("available", stateOf(service, id));
        verify(routing, times(3)).reconcile();
    }

    @Test
    void anEndpointWhoseNetworkCannotBeMadeHasFailedAndCanBeDeleted() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        service.endpointNetworkPause = Duration.ofMillis(1);
        doThrow(new IllegalStateException("Docker is busy")).when(routing).reconcile();

        String id = startInterfaceEndpoint(service).getVpcEndpointId();

        await().until(() -> "failed".equals(stateOf(service, id)));
        verify(routing, times(5)).reconcile();
        doNothing().when(routing).reconcile();
        service.startVpcEndpointDeletion(REGION, List.of(id));
        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty());
    }

    /** A client that repeats a step with its token finds the endpoint of the first call, whatever state it is in. */
    @Test
    void aRequestWithTheClientTokenOfAnEarlierOneReturnsThatOnesEndpoint() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.188.0.0/16", false).getVpcId();
        HeldRoutes held = new HeldRoutes(routing);
        VpcEndpoint first;
        try {
            first = withToken(service, vpc, "once", "inspector-scan", "customer");
            held.awaitPass();
            assertEquals(first, withToken(service, vpc, "once", "inspector-scan", "customer"));
            assertEquals("pending", first.getState());
        } finally {
            held.release();
        }
        await().until(() -> "available".equals(stateOf(service, first.getVpcEndpointId())));
        assertEquals(first, withToken(service, vpc, "once", "inspector-scan", "customer"));
        verify(routing, times(1)).reconcile();

        for (Executable other : List.<Executable>of(() -> withToken(service, vpc, "once", "logs", "customer"),
                () -> withToken(service, vpc, "once", "inspector-scan", "another customer"))) {
            assertEquals("IdempotentParameterMismatch", assertThrows(AwsException.class, other).getErrorCode());
        }
        assertEquals(1, service.describeVpcEndpoints(REGION, List.of(), List.of()).size());
        withToken(service, vpc, "twice", "inspector-scan", "customer");
        withToken(service, vpc, null, "inspector-scan", "customer");
        withToken(service, vpc, null, "inspector-scan", "customer");
        assertEquals(4, service.describeVpcEndpoints(REGION, List.of(), List.of()).size());
    }

    @Test
    void ofTwoRequestsWithOneClientTokenAtOnceOneMakesTheEndpoint() throws Exception {
        Ec2Service service = service(mock(VpcRoutingManager.class));
        String vpc = service.createVpc(REGION, "10.187.0.0/16", false).getVpcId();
        CyclicBarrier together = new CyclicBarrier(8);
        Set<String> made = ConcurrentHashMap.newKeySet();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int caller = 0; caller < 8; caller++) {
                callers.submit(() -> {
                    together.await(5, TimeUnit.SECONDS);
                    return made.add(withToken(service, vpc, "once", "inspector-scan", "customer").getVpcEndpointId());
                });
            }
        }
        assertEquals(1, made.size());
        assertEquals(1, service.describeVpcEndpoints(REGION, List.of(), List.of()).size());
    }

    private static VpcEndpoint withToken(Ec2Service service, String vpc, String token, String name, String team) {
        return service.startVpcEndpointCreation(REGION, vpc, "com.amazonaws." + REGION + "." + name, "Interface",
                List.of(), List.of(), List.of(), true, null, List.of(new Tag("Team", team)), List.of(), null, false,
                new VpcEndpointExtras(null, null, null, null, token));
    }

    /** Catches: an endpoint deleted while its network is made that is stored again, as available, once it is there. */
    @Test
    void anEndpointDeletedWhileItsNetworkIsMadeStaysDeleted() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        HeldRoutes held = new HeldRoutes(routing);
        try {
            String id = startInterfaceEndpoint(service).getVpcEndpointId();
            held.awaitPass();
            assertEquals(List.of(), service.startVpcEndpointDeletion(REGION, List.of(id)).notFound());
        } finally {
            held.release();
        }
        await().during(500, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS)
                .until(() -> service.describeVpcEndpoints(REGION, List.of(), Map.of()).isEmpty());
        verify(routing, times(2)).reconcile();
    }

    /** Catches: an endpoint put back into the wiped stores of an account that is purged while its network is made. */
    @Test
    void anEndpointWhoseAccountIsPurgedWhileItsNetworkIsMadeIsNotStoredAgain() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        AccountAwareStorageBackend<VpcEndpoint> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
        Ec2Service service = service(routing, new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-vpc-endpoints.json", stored));
        HeldRoutes held = new HeldRoutes(routing);
        VpcEndpoint created;
        try {
            created = startInterfaceEndpoint(service);
            held.awaitPass();
            service.purgeAccount(ACCOUNT);
            stored.clear();
        } finally {
            held.release();
        }
        await().until(() -> "deleted".equals(created.getState()));
        assertTrue(stored.scanAllAccounts().isEmpty());
    }

    /** A start makes the network of every stored endpoint, so none is left {@code pending} by the Floci before it. */
    @Test
    void anEndpointPendingWhenFlociStoppedIsAvailableAfterTheNextStart() throws Exception {
        VpcEndpoint interrupted = new VpcEndpoint();
        interrupted.setVpcEndpointId("vpce-0123456789abcdef0");
        interrupted.setRegion(REGION);
        interrupted.setState("pending");
        AccountAwareStorageBackend<VpcEndpoint> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
        stored.putForAccount("111122223333", REGION + "::vpce-0123456789abcdef0", interrupted);
        Ec2Service service = service(mock(VpcRoutingManager.class), new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-vpc-endpoints.json", stored));

        service.settleInterruptedVpcEndpoints();

        assertEquals("available", stored.getForAccount("111122223333", REGION + "::vpce-0123456789abcdef0")
                .orElseThrow().getState());
    }

    private static VpcEndpoint startInterfaceEndpoint(Ec2Service service) {
        String vpc = service.createVpc(REGION, "10.190.0.0/16", false).getVpcId();
        return service.startVpcEndpointCreation(REGION, vpc, "com.amazonaws." + REGION + ".inspector-scan", "Interface",
                List.of(), List.of(), List.of(), true, null, List.of(), List.of(), null, false, VpcEndpointExtras.NONE);
    }

    private static String stateOf(Ec2Service service, String endpointId) {
        return service.describeVpcEndpoints(REGION, List.of(endpointId), List.of()).getFirst().getState();
    }

    /**
     * A pass can take longer than a client of DeleteVpcEndpoints waits, so the call doesn't wait for it. Until it ends
     * the endpoint is {@code deleting}, a policy still reads its tags and the call can be repeated.
     */
    @Test
    void deletingAnEndpointDoesNotWaitForTheRoutes() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String id = taggedEndpoint(service);
        CountDownLatch passing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            passing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(routing).reconcile();
        try {
            assertEquals(List.of(), service.startVpcEndpointDeletion(REGION, List.of(id)).notFound());

            assertTrue(passing.await(5, TimeUnit.SECONDS));
            List<Map.Entry<String, List<String>>> team = List.of(Map.entry("tag:Team", List.of("network")));
            assertEquals("deleting", service.describeVpcEndpoints(REGION, List.of(id), team).getFirst().getState());
            assertEquals("network", service.resourceTags(ACCOUNT, REGION, id).getFirst().getValue());
            assertEquals(List.of("vpce-0123456789abcdef0"),
                    service.startVpcEndpointDeletion(REGION, List.of(id, "vpce-0123456789abcdef0")).notFound());
            assertEquals(List.of(), service.describeVpcEndpoints(REGION, List.of(), Map.of()), "routes to it are gone");
        } finally {
            release.countDown();
        }
        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty());
        assertEquals(List.of(), service.resourceTags(ACCOUNT, REGION, id));
        assertEquals(List.of(id), service.startVpcEndpointDeletion(REGION, List.of(id)).notFound());
        verify(routing, times(2)).reconcile();
    }

    @Test
    void anEndpointTheNetworkKeepsComesBackAsFailedAndCanBeDeletedAgain() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String id = taggedEndpoint(service);
        doThrow(new IllegalStateException("Docker is busy")).doNothing().when(routing).reconcile();

        service.startVpcEndpointDeletion(REGION, List.of(id));

        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), Map.of()).stream()
                .anyMatch(endpoint -> "failed".equals(endpoint.getState())));
        assertEquals("network", service.resourceTags(ACCOUNT, REGION, id).getFirst().getValue());
        service.startVpcEndpointDeletion(REGION, List.of(id));
        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty());
    }

    /**
     * Catches: a VPC deleted, and its addresses given out again, while an endpoint's PrivateLink frontends and packet
     * routes in it are still being removed.
     */
    @Test
    void aVpcWithAnEndpointBeingDeletedCannotBeDeletedUntilTheNetworkIsDone() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.193.0.0/16", false).getVpcId();
        String id = service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".s3", "Gateway", List.of(),
                List.of(), List.of(), null, null, List.of()).getVpcEndpointId();
        HeldRoutes held = new HeldRoutes(routing);
        try {
            service.startVpcEndpointDeletion(REGION, List.of(id));
            held.awaitPass();

            assertEquals("DependencyViolation",
                    assertThrows(AwsException.class, () -> service.deleteVpc(REGION, vpc)).getErrorCode());
        } finally {
            held.release();
        }
        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty());
        service.deleteVpc(REGION, vpc);
    }

    @Test
    void aSubnetWithAnEndpointBeingDeletedCannotBeDeletedUntilTheNetworkIsDone() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.192.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.192.1.0/24", REGION + "a").getSubnetId();
        String id = interfaceEndpoint(service, vpc, subnet);
        HeldRoutes held = new HeldRoutes(routing);
        try {
            service.startVpcEndpointDeletion(REGION, List.of(id));
            held.awaitPass();

            assertEquals("DependencyViolation",
                    assertThrows(AwsException.class, () -> service.deleteSubnet(REGION, subnet)).getErrorCode());
        } finally {
            held.release();
        }
        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty());
        service.deleteSubnet(REGION, subnet);
    }

    @Test
    void anEndpointBeingDeletedKeepsTheAddressesOfItsInterfaces() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.191.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.191.1.0/24", REGION + "a").getSubnetId();
        String id = interfaceEndpoint(service, vpc, subnet);
        String address = service.endpointNetworkInterfaces(REGION).getFirst().getPrivateIpAddress();
        int available = availableAddresses(service, subnet);
        HeldRoutes held = new HeldRoutes(routing);
        try {
            service.startVpcEndpointDeletion(REGION, List.of(id));
            held.awaitPass();

            assertEquals(available, availableAddresses(service, subnet), "its interfaces are still there");
            assertEquals("InvalidIPAddress.InUse", assertThrows(AwsException.class, () -> service
                    .createNetworkInterface(REGION, subnet, null, address, List.of(), List.of(), List.of()))
                    .getErrorCode());
        } finally {
            held.release();
        }
        await().until(() -> service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty());
        assertEquals(available + 1, availableAddresses(service, subnet));
        assertEquals(address, service.createNetworkInterface(REGION, subnet, null, address, List.of(), List.of(),
                List.of()).getPrivateIpAddress());
    }

    /**
     * Catches: an endpoint, and its tags, put back into an account that is purged while its network was being
     * removed, when that fails afterwards. The stores of a purged account are wiped, so nothing is left to remove it.
     */
    @Test
    void anEndpointWhoseNetworkRemovalFailsAfterItsAccountIsPurgedIsNotPutBack() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String id = taggedEndpoint(service);
        HeldRoutes held = new HeldRoutes(routing, true);
        try {
            service.startVpcEndpointDeletion(REGION, List.of(id));
            held.awaitPass();

            service.purgeAccount(ACCOUNT);

            assertEquals(List.of(), service.describeVpcEndpoints(REGION, List.of(), List.of()),
                    "the purge leaves nothing of the account's endpoints");
        } finally {
            held.release();
        }
        await().during(500, TimeUnit.MILLISECONDS).atMost(5, TimeUnit.SECONDS).until(() ->
                service.describeVpcEndpoints(REGION, List.of(), List.of()).isEmpty()
                        && service.resourceTags(ACCOUNT, REGION, id).isEmpty());
    }

    private static String interfaceEndpoint(Ec2Service service, String vpc, String subnet) {
        return service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".inspector-scan", "Interface",
                List.of(), List.of(subnet), List.of(), true, null, List.of()).getVpcEndpointId();
    }

    private static int availableAddresses(Ec2Service service, String subnet) {
        return service.describeSubnets(REGION, List.of(subnet), Map.of()).getFirst().getAvailableIpAddressCount();
    }

    private static String taggedEndpoint(Ec2Service service) {
        String vpc = service.createVpc(REGION, "10.195.0.0/16", false).getVpcId();
        return service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".s3", "Gateway", List.of(),
                List.of(), List.of(), null, null, List.of(new Tag("Team", "network"))).getVpcEndpointId();
    }

    /**
     * An internet gateway is a route target too: its attach and its detach each reconcile native packet routes, and an
     * attach or a detach EC2 refuses reconciles nothing.
     */
    @Test
    void anInternetGatewaysAttachAndDetachReconcileRoutingAndRefusedOnesDoNot() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.197.0.0/16", false).getVpcId();
        String gateway = service.createInternetGateway(REGION).getInternetGatewayId();
        String second = service.createInternetGateway(REGION).getInternetGatewayId();
        clearInvocations(routing);

        service.attachInternetGateway(REGION, gateway, vpc);
        verify(routing, times(1)).reconcile();
        assertEquals("Resource.AlreadyAssociated", assertThrows(AwsException.class,
                () -> service.attachInternetGateway(REGION, gateway, vpc)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.attachInternetGateway(REGION, second, vpc)).getErrorCode());
        assertEquals("Gateway.NotAttached", assertThrows(AwsException.class,
                () -> service.detachInternetGateway(REGION, second, vpc)).getErrorCode());
        verify(routing, times(1)).reconcile();

        service.detachInternetGateway(REGION, gateway, vpc);
        verify(routing, times(2)).reconcile();
        assertEquals("Gateway.NotAttached", assertThrows(AwsException.class,
                () -> service.detachInternetGateway(REGION, gateway, vpc)).getErrorCode());
        verify(routing, times(2)).reconcile();
    }

    /**
     * Until a workload is in the VPC no namespace has a route to its targets: a change to them reconciles nothing, and
     * no NAT gateway is made. Whoever programs routes otherwise still hears of each change. A new interface has the
     * gateways of its subnet made.
     */
    @Test
    void inAVpcWithoutAWorkloadNoChangeReconcilesRoutingOrWaitsForItsNatGateway() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        AtomicInteger tables = new AtomicInteger();
        service.addRouteTableListener((region, table) -> tables.incrementAndGet());
        String vpc = service.createVpc(REGION, "10.196.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.196.1.0/24", REGION + "a").getSubnetId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String internet = service.createInternetGateway(REGION).getInternetGatewayId();
        when(routing.isIdle(vpc)).thenReturn(true);
        when(routing.hasInternetGateway(REGION, vpc)).thenReturn(true);
        clearInvocations(routing);
        tables.set(0);

        service.attachInternetGateway(REGION, internet, vpc);
        NatGateway plain = service.createNatGateway(REGION, subnet, service.allocateAddress(REGION).getAllocationId(),
                "public", null, List.of(), List.of(), null, List.of(), null);
        NatGateway named = service.createNatGateway(REGION, subnet, service.allocateAddress(REGION).getAllocationId(),
                "public", null, List.of(), List.of(), null, List.of(), "one-token");
        service.createRoute(REGION, table, "0.0.0.0/0", null, null, null, plain.getNatGatewayId(), null, null);
        service.deleteRoute(REGION, table, "0.0.0.0/0", null, null);
        service.deleteVpcEndpoints(REGION, List.of(service.createVpcEndpoint(REGION, vpc,
                "com.amazonaws." + REGION + ".s3", "Gateway", List.of(table), List.of(), List.of(), null, null,
                List.of()).getVpcEndpointId()));

        assertEquals("available", plain.getState());
        assertEquals("available", named.getState());
        verify(routing, never()).makeNatsAhead(any(), any(), any(), any());
        verify(routing, never()).createNat(any(), any(), any());
        verify(routing, never()).makeRoutedNats(any());
        verify(routing, never()).reconcile();
        assertTrue(tables.get() >= 2, "the route's creation and deletion");

        service.createNetworkInterface(REGION, subnet, null, null, List.of(), List.of(), List.of());
        verify(routing).makeNatsAhead(ACCOUNT, REGION, vpc, subnet);

        when(routing.isIdle(vpc)).thenReturn(false);
        service.createNatGateway(REGION, subnet, service.allocateAddress(REGION).getAllocationId(), "public", null,
                List.of(), List.of(), null, List.of(), null);
        verify(routing, times(1)).createNat(eq(ACCOUNT), eq(REGION), any());
        verify(routing, times(1)).reconcile();
        service.createRoute(REGION, table, "0.0.0.0/0", null, null, null, named.getNatGatewayId(), null, null);
        verify(routing, times(2)).reconcile();
        InOrder order = inOrder(routing);
        for (int change = 0; change < 2; change++) {
            order.verify(routing).makeRoutedNats(Set.of(vpc));
            order.verify(routing).reconcile();
        }
    }

    /** A route table's change is a change to the packet routes of its VPC, whether or not anything listens to tables. */
    @Test
    void aRouteTableChangeReconcilesRoutingWithoutARouteTableListener() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.195.0.0/16", false).getVpcId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String gateway = service.createInternetGateway(REGION).getInternetGatewayId();
        service.attachInternetGateway(REGION, gateway, vpc);
        clearInvocations(routing);

        service.createRoute(REGION, table, "0.0.0.0/0", null, null, gateway, null, null, null);
        verify(routing, times(1)).makeRoutedNats(Set.of(vpc));
        verify(routing, times(1)).reconcile();
        service.deleteRoute(REGION, table, "0.0.0.0/0", null, null);
        verify(routing, times(2)).reconcile();
    }

    /**
     * A table whose target's state can't be read isn't told to the listeners, which would be told a state that isn't
     * the target's: the packet routes follow the table as stored, and are still told.
     */
    @Test
    void aRouteTableChangeWhoseTargetStateCantBeReadStillReconcilesRoutingAndTellsNoListener() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        UnreadableNatGateways natGateways = new UnreadableNatGateways();
        Ec2Service service = service(routing,
                new InMemoryStorageFactory(ACCOUNT).withStore("ec2-nat-gateways.json", natGateways));
        AtomicInteger told = new AtomicInteger();
        service.addRouteTableListener((region, table) -> told.incrementAndGet());
        String vpc = service.createVpc(REGION, "10.194.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.194.1.0/24", REGION + "a").getSubnetId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String gateway = service.createInternetGateway(REGION).getInternetGatewayId();
        service.attachInternetGateway(REGION, gateway, vpc);
        NatGateway nat = service.createNatGateway(REGION, subnet, service.allocateAddress(REGION).getAllocationId(),
                "public", null, List.of(), List.of(), null, List.of(), null);
        service.createRoute(REGION, table, "0.0.0.0/0", null, null, null, nat.getNatGatewayId(), null, null);
        natGateways.unreadable = true;
        clearInvocations(routing);
        told.set(0);

        service.associateRouteTable(REGION, table, subnet);

        assertEquals(0, told.get(), "the listeners are told no state that was not read");
        verify(routing, times(1)).makeRoutedNats(Set.of(vpc));
        verify(routing, times(1)).reconcile();
    }

    /**
     * Catches: a route to a prefix list that keeps the blocks the list had at the last pass, in the account of the
     * list or in another one whose route names it.
     */
    @Test
    void aChangeOfAPrefixListsEntriesIsOnePassForEveryRouteToIt() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        Ec2Service service = service(routing, storage);
        String list = prefixList(service);
        String vpc = service.createVpc(REGION, "10.193.0.0/16", false).getVpcId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String gateway = service.createInternetGateway(REGION).getInternetGatewayId();
        service.attachInternetGateway(REGION, gateway, vpc);
        List<Optional<List<String>>> atPass = new ArrayList<>();
        // Catches also: the owner's call failed by a NAT gateway of the other account.
        doThrow(new IllegalStateException("no gateway")).when(routing).makeRoutedNats(argThat(vpcs ->
                vpcs.contains(ANOTHERS_VPC)));
        doAnswer(call -> atPass.add(service.blocksOfRoutedPrefixList(REGION, list))).when(routing).reconcile();
        List<PrefixListEntry> second = List.of(new PrefixListEntry("198.51.100.0/24", null));

        service.modifyManagedPrefixList(REGION, list, null, null, null, second, List.of());
        assertEquals(List.of(), atPass, "no route names the list");
        anothersRouteTo(list, storage);
        service.modifyManagedPrefixList(REGION, list, null, null, null, List.of(), List.of("192.0.2.0/24"));
        assertEquals(List.of(Optional.of(List.of("198.51.100.0/24"))), atPass, "another account's route does");
        service.createRoute(REGION, table, null, null, list, gateway, null, null, null);
        atPass.clear();
        clearInvocations(routing);

        service.modifyManagedPrefixList(REGION, list, null, "renamed", null, List.of(), List.of());
        verify(routing, never()).reconcile();
        service.modifyManagedPrefixList(REGION, list, null, null, null,
                List.of(new PrefixListEntry("203.0.113.0/24", null)), List.of());

        assertEquals(List.of(Optional.of(List.of("198.51.100.0/24", "203.0.113.0/24"))), atPass);
        verify(routing).makeRoutedNats(Set.of(vpc));
    }

    /**
     * Catches: the owner of a prefix list whose change fails as another account's namespace refuses its routes, and
     * one who isn't told that a namespace of its own does.
     */
    @Test
    void aNamespaceClosedByAPrefixListsChangeFailsItOnlyForTheListsOwner() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        Ec2Service service = service(routing, storage);
        String list = prefixList(service);
        String vpc = service.createVpc(REGION, "10.193.0.0/16", false).getVpcId();
        String table = service.createRouteTable(REGION, vpc).getRouteTableId();
        String gateway = service.createInternetGateway(REGION).getInternetGatewayId();
        service.attachInternetGateway(REGION, gateway, vpc);
        service.createRoute(REGION, table, null, null, list, gateway, null, null, null);
        anothersRouteTo(list, storage);

        doThrow(closedIn(ANOTHERS_VPC)).when(routing).reconcile();
        service.modifyManagedPrefixList(REGION, list, null, null, null,
                List.of(new PrefixListEntry("198.51.100.0/24", null)), List.of());

        VpcRoutingManager.ClosedNamespaceException own = closedIn(vpc);
        doThrow(own).when(routing).reconcile();
        assertSame(own, assertThrows(VpcRoutingManager.ClosedNamespaceException.class,
                () -> service.modifyManagedPrefixList(REGION, list, null, null, null, List.of(),
                        List.of("192.0.2.0/24"))));
        assertEquals(Optional.of(List.of("198.51.100.0/24")), service.blocksOfRoutedPrefixList(REGION, list));
    }

    /**
     * A stack changes an entry's description by two calls, the first of which takes the entry off. No pass sees the
     * list without it, or its packets would take the next wider route for a moment.
     */
    @Test
    void aChangedDescriptionTakesNoBlockOutOfTheRoutes() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        Ec2Service service = service(routing, storage);
        String list = prefixList(service);
        anothersRouteTo(list, storage);
        List<Optional<List<String>>> atPass = new ArrayList<>();
        doAnswer(call -> atPass.add(service.blocksOfRoutedPrefixList(REGION, list))).when(routing).reconcile();
        Ec2NetworkCfnProvisioner provisioner = new Ec2NetworkCfnProvisioner(service, mock(Ec2IpamService.class),
                mock(Ec2AddressTransferService.class));
        StackResource resource = ProvisionContexts.resource("AWS::EC2::PrefixList", "Routed");
        resource.setPhysicalId(list);

        provisioner.provision(resource, ProvisionContexts.json("""
                {"PrefixListName": "routed", "AddressFamily": "IPv4", "MaxEntries": 3,
                 "Entries": [{"Cidr": "192.0.2.0/24", "Description": "office"}]}
                """), ProvisionContexts.standalone(list, null));
        assertEquals("3", resource.getAttributes().get("Version"));
        assertEquals(List.of(Optional.of(List.of("192.0.2.0/24"))), atPass);

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("5", resource.getAttributes().get("Version"));
        assertEquals(List.of(Optional.of(List.of("192.0.2.0/24")), Optional.of(List.of("192.0.2.0/24"))), atPass);

        atPass.clear();
        provisioner.provision(resource, ProvisionContexts.json("""
                {"PrefixListName": "routed", "AddressFamily": "IPv4", "MaxEntries": 3,
                 "Entries": [{"Cidr": "192.0.2.0/24"}, {"Cidr": "198.51.100.0/24"}]}
                """), ProvisionContexts.standalone(list, null));
        assertEquals(List.of(Optional.of(List.of("192.0.2.0/24", "198.51.100.0/24"))), atPass);
    }

    private static VpcRoutingManager.ClosedNamespaceException closedIn(String vpc) {
        return new VpcRoutingManager.ClosedNamespaceException(
                Map.of("helper", new IllegalStateException("refused")), Set.of(vpc));
    }

    private static String prefixList(Ec2Service service) {
        return service.createManagedPrefixList(REGION, "routed", "IPv4", 3,
                List.of(new PrefixListEntry("192.0.2.0/24", null)), List.of()).getPrefixListId();
    }

    /** Stores a route table of account 222222222222 in {@link #ANOTHERS_VPC} with a route to {@code prefixList}. */
    private static void anothersRouteTo(String prefixList, InMemoryStorageFactory storage) {
        Route route = new Route();
        route.setDestinationPrefixListId(prefixList);
        route.setGatewayId("igw-0123456789abcdef0");
        RouteTable table = new RouteTable();
        table.setRouteTableId("rtb-0123456789abcdef0");
        table.setVpcId(ANOTHERS_VPC);
        table.setRoutes(new ArrayList<>(List.of(route)));
        storage.create("ec2", "ec2-route-tables.json", new TypeReference<Map<String, RouteTable>>() {})
                .putForAccount("222222222222", REGION + "::" + table.getRouteTableId(), table);
    }

    private static Ec2Service service(VpcRoutingManager routing) throws Exception {
        return service(routing, new InMemoryStorageFactory(ACCOUNT));
    }

    /** Catches: a caller that ends many instances waits for a pass over every namespace for each of them. */
    @Test
    void instancesThatEndInOneCallShareOnePass() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        routeThrough(service, routing);
        List<String> told = new ArrayList<>();
        service.addRouteTableListener(targetListener(told));
        List<String> ids = launched(service, 3);
        List<Long> endedAtPass = new ArrayList<>();
        doAnswer(call -> {
            endedAtPass.add(ids.stream().filter(id -> "terminated".equals(state(service, id))).count());
            return null;
        }).when(routing).reconcile();
        told.clear();

        service.terminateInstances(REGION, ids);

        // Without Docker each teardown is part of the call, and has a pass once it gave the interface back.
        assertEquals(List.of(1L, 2L, 3L, 3L), endedAtPass, "One more pass, once none of them is a target");
        assertEquals(6, told.size(), "The listeners hear of each instance from its teardown and from the call");
        for (String id : ids) {
            assertEquals("terminated", state(service, id));
        }
    }

    /** Catches: instances that end without their notification, as the pass they share failed. */
    @Test
    void aFailedPassFailsTheCallThatEndedTheInstances() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        routeThrough(service, routing);
        service.addRouteTableListener(targetListener(new ArrayList<>()));
        List<String> ids = launched(service, 2);
        clearInvocations(routing);
        // The passes of the two teardowns, then the call's own.
        doNothing().doNothing().doThrow(new IllegalStateException("Docker is busy")).when(routing).reconcile();

        List<String> completed = new ArrayList<>();
        assertThrows(IllegalStateException.class, () -> service.terminateInstancesWithCompletion(REGION, ids,
                instance -> completed.add(instance.getInstanceId())));

        verify(routing, times(3)).reconcile();
        assertEquals(ids, completed);
        ids.forEach(id -> assertEquals("terminated", state(service, id)));
    }

    private static List<String> launched(Ec2Service service, int count) {
        String vpc = service.createVpc(REGION, "10.196.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.196.1.0/24", null).getSubnetId();
        return service.runInstances(REGION, "ami-test", "t3.micro", count, count, null, List.of(), subnet, null,
                List.of(), null, null).getInstances().stream()
                .map(io.floci.aws.services.ec2.model.Instance::getInstanceId).toList();
    }

    private static String state(Ec2Service service, String id) {
        return service.describeInstances(REGION, List.of(id), Map.of()).getFirst().getInstances().getFirst()
                .getState().getName();
    }

    private static VpcRouteTableListener targetListener(List<String> told) {
        return new VpcRouteTableListener() {
            @Override
            public void onRouteTableUpdated(String region, RouteTable table) {
            }

            @Override
            public void onVpcTargetsChanged(String account, String region, String vpc) {
                told.add(vpc);
            }
        };
    }

    private static Ec2Service service(VpcRoutingManager routing, InMemoryStorageFactory storage) throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2Service service = new Ec2Service(config, mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), new Ec2ImageCatalog(),
                new Ec2InstanceTypeCatalog(), storage);
        routeThrough(service, routing);
        return service;
    }

    @SuppressWarnings("unchecked")
    private static void routeThrough(Ec2Service service, VpcRoutingManager routing) throws Exception {
        when(routing.enabled()).thenReturn(true);
        Instance<VpcRoutingManager> managers = mock(Instance.class);
        when(managers.get()).thenReturn(routing);
        Field field = Ec2Service.class.getDeclaredField("vpcRoutingManagers");
        field.setAccessible(true);
        field.set(service, managers);
    }

    /**
     * Makes a pass over the packet routes wait: it has started once {@link #awaitPass} returns, and ends at release,
     * with a failure when it was made to fail.
     */
    private static final class HeldRoutes {
        private final CountDownLatch passing = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        HeldRoutes(VpcRoutingManager routing) {
            this(routing, false);
        }

        HeldRoutes(VpcRoutingManager routing, boolean failing) {
            doAnswer(invocation -> {
                passing.countDown();
                assertTrue(released.await(10, TimeUnit.SECONDS));
                if (failing) {
                    throw new IllegalStateException("Docker is busy");
                }
                return null;
            }).when(routing).reconcile();
        }

        void awaitPass() throws InterruptedException {
            assertTrue(passing.await(5, TimeUnit.SECONDS));
        }

        void release() {
            released.countDown();
        }
    }

    private static final class UnreadableNatGateways extends InMemoryStorage<String, NatGateway> {
        private volatile boolean unreadable;

        @Override
        public Optional<NatGateway> get(String key) {
            if (unreadable) {
                throw new IllegalStateException("The NAT gateway store can't be read");
            }
            return super.get(key);
        }
    }
}
