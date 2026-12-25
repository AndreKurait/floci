package io.floci.aws.core.common.docker;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import io.floci.aws.core.common.docker.WorkloadVpcs.Workload;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link WorkloadVpcs}: which VPC the workload at an address on a network of no VPC is in. */
@Timeout(30)
class WorkloadVpcsTest {

    private static final VpcNetworkOwner X = new VpcNetworkOwner("111111111111", "us-east-1", "vpc-x");
    private static final VpcNetworkOwner Y = new VpcNetworkOwner("222222222222", "us-east-1", "vpc-y");
    private static final String PEER = "172.18.0.7";

    private final EmulatorConfig config = WorkloadVpcLabelTest.floci(4566);
    private final DockerNetworkSubnets subnets = new DockerNetworkSubnets();
    private final List<Container> running = new ArrayList<>();
    private final List<ContainerVpcSource> services = new ArrayList<>();
    private final ClientVpcs clients = mock(ClientVpcs.class);
    private final AtomicInteger containerReads = new AtomicInteger();
    private Runnable onRead = () -> {};
    private BooleanSupplier networkRead = () -> true;

    private final WorkloadVpcs workloads = new WorkloadVpcs(config, () -> {
        containerReads.incrementAndGet();
        onRead.run();
        return List.copyOf(running);
    }, () -> Optional.of(clients), services, subnets, () -> networkRead.getAsBoolean(), System::nanoTime);

    @BeforeEach
    void networks() {
        when(clients.claimOf(anyString())).thenReturn(ClientVpcs.Claim.NONE);
        subnets.ownerReader(network -> Optional.empty());
        subnets.registerOwned("net-x", X, List.of("10.70.0.0/16"));
        subnets.registerOwned("net-y", Y, List.of("10.80.0.0/16"));
        subnets.registerOwners(List.of(network("shared", "172.18.0.0/16"), network("net-x", "10.70.0.0/16"),
                network("net-y", "10.80.0.0/16")), System.nanoTime());
    }

    @Test
    void itsLabelTellsTheVpcOfAContainerOnTheSharedNetworkAlone() {
        running.add(container("fn", Map.of("shared", PEER), labelled(Y)));

        Workload workload = read();

        assertEquals(Optional.of(Y), workload.vpc());
        assertEquals(Map.of(), workload.networks());
        assertFalse(workload.inNoVpc());
    }

    @Test
    void theVpcsNetworkItIsOnAsWellTellsItsVpcAndItsAddressThere() throws Exception {
        running.add(container("fn", Map.of("shared", PEER, "net-y", "10.80.1.5"), madeByFloci()));

        Workload workload = read();

        assertEquals(Optional.of(Y), workload.vpc());
        assertEquals(Map.of(Y, InetAddress.getByName("10.80.1.5")), workload.networks());
    }

    @Test
    void aContainerLabelledAsInNoVpcAndOneFlociDidNotMakeAreInNone() {
        running.add(container("web", Map.of("shared", PEER), Map.of(FlociLabels.MANAGED, "true",
                WorkloadVpcLabel.KEY, WorkloadVpcLabel.NONE)));
        assertTrue(read().inNoVpc());

        running.set(0, container("compose", Map.of("shared", PEER), Map.of("com.docker.compose.service", "app")));
        assertTrue(read().inNoVpc());
    }

    // Catches: a container Floci made whose VPC nothing tells taken for one in no VPC, which is admitted everywhere.
    @Test
    void aContainerFlociMadeWhoseVpcNothingTellsIsNotTakenForOneInNoVpc() {
        for (Map<String, String> labels : List.of(madeByFloci(), Map.of(FlociLabels.MANAGED, "true",
                WorkloadVpcLabel.KEY, WorkloadVpcLabel.UNTOLD))) {
            running.clear();
            running.add(container("untold", Map.of("shared", PEER), labels));

            Workload workload = read();

            assertFalse(workload.inNoVpc(), labels.toString());
            assertEquals(Optional.empty(), workload.vpc(), labels.toString());
        }
    }

    // Catches: an address decided from the container that had it before, after Docker gave it to another's.
    @Test
    void anAddressThatPassedToAnotherContainerIsThatContainersAlone() {
        running.add(container("first", Map.of("shared", PEER), labelled(X)));
        assertEquals(Optional.of(X), read().vpc());

        running.set(0, container("second", Map.of("shared", PEER), labelled(Y)));

        assertEquals(Optional.of(Y), read().vpc());

        running.clear();

        assertEquals(Optional.empty(), workloads.read(ip(PEER)));
    }

    @Test
    void theServiceItIsOfTellsWhereItHasNoLabel() {
        services.add((id, labels) -> "spark".equals(id) ? Optional.of(new Told(Y)) : Optional.empty());
        running.add(container("spark", Map.of("shared", PEER), madeByFloci()));
        assertEquals(Optional.of(Y), read().vpc());

        services.set(0, (id, labels) -> Optional.of(Told.NO_VPC));
        assertTrue(read().inNoVpc());
    }

    @Test
    void aServiceThatFailsOrCannotTellLeavesItUncertain() {
        running.add(container("spark", Map.of("shared", PEER), madeByFloci()));
        ContainerVpcSource fails = (id, labels) -> {
            throw new IllegalStateException("store is down");
        };
        for (ContainerVpcSource source : List.of(fails, (id, labels) -> Optional.of(Told.UNKNOWN))) {
            services.clear();
            services.add((id, labels) -> Optional.of(Told.NO_VPC));
            services.add(source);

            assertUncertain();
        }
    }

    // Catches: a label, a network, a service or an address claim that contradicts another believed over it.
    @Test
    void whatContradictsLeavesItUncertain() {
        running.add(container("both", Map.of("shared", PEER, "net-x", "10.70.1.5"), labelled(Y)));
        assertUncertain();

        running.set(0, container("both", Map.of("shared", PEER, "net-x", "10.70.1.5", "net-y", "10.80.1.5"),
                madeByFloci()));
        assertUncertain();

        running.set(0, container("claimed", Map.of("shared", PEER), labelled(Y)));
        when(clients.claimOf(PEER)).thenReturn(new ClientVpcs.Claim(clientVpc(X), true));
        assertUncertain();

        running.set(0, container("claimed", Map.of("shared", PEER), Map.of()));
        assertUncertain();
    }

    @Test
    void aVpcsNetworkSaysMoreThanALabelThatNamesNone() {
        running.add(container("fn", Map.of("shared", PEER, "net-x", "10.70.1.5"), Map.of()));

        assertEquals(Optional.of(X), read().vpc());
    }

    @Test
    void aServiceThatKnowsItsWorkloadByAddressTells() {
        running.add(container("pod-host", Map.of("shared", PEER), madeByFloci()));
        when(clients.claimOf(PEER)).thenReturn(new ClientVpcs.Claim(clientVpc(Y), true));
        assertEquals(Optional.of(Y), read().vpc());

        // One of them could not be asked, and may know better.
        when(clients.claimOf(PEER)).thenReturn(new ClientVpcs.Claim(clientVpc(Y), false));
        assertUncertain();

        running.set(0, container("compose", Map.of("shared", PEER), Map.of()));
        when(clients.claimOf(PEER)).thenReturn(new ClientVpcs.Claim(null, false));
        assertUncertain();
    }

    // Catches: an instance whose address is its firewall helper's refused, or judged as the helper alone.
    @Test
    void theContainersInItsNetworkNamespaceTellWithIt() {
        running.add(container("helper", Map.of("shared", PEER), Map.of(FlociLabels.MANAGED, "true",
                WorkloadVpcLabel.KEY, WorkloadVpcLabel.UNTOLD)));
        assertUncertain();

        running.add(joined("instance", "helper", labelled(Y)));
        assertEquals(Optional.of(Y), read().vpc());

        running.add(joined("sidecar", "helper", labelled(X)));
        assertUncertain();
    }

    // Two networks with address spaces of their own may each have a container at one address.
    @Test
    void twoContainersAtOneAddressMustAgree() {
        running.add(container("one", Map.of("shared", PEER), labelled(Y)));
        running.add(container("other", Map.of("shared", PEER), labelled(Y)));
        assertEquals(Optional.of(Y), read().vpc());

        running.set(1, container("other", Map.of("shared", PEER), labelled(X)));
        assertUncertain();

        running.set(1, container("other", Map.of("shared", PEER), madeByFloci()));
        assertUncertain();
        when(clients.claimOf(PEER)).thenReturn(new ClientVpcs.Claim(clientVpc(Y), true));
        assertUncertain();
    }

    // Docker lists a container a moment after it has started it, and the connection may be there before.
    @Test
    void anAddressNotListedYetIsLookedForOnceMore() {
        onRead = () -> {
            if (containerReads.get() == 2) {
                running.add(container("new", Map.of("shared", PEER), labelled(Y)));
            }
        };

        assertEquals(Optional.of(Y), read().vpc());
        assertEquals(2, containerReads.get());

        assertEquals(Optional.empty(), workloads.read(ip("172.18.0.99")));
        assertEquals(4, containerReads.get());
    }

    // Catches: a container on a VPC's network Floci has not read about yet taken for one on no VPC's.
    @Test
    void aNetworkNotReadAboutIsReadBeforeItsContainerIsPlaced() {
        running.add(container("fn", Map.of("shared", PEER, "net-new", "10.90.0.5"), Map.of()));
        networkRead = () -> false;
        assertUncertain();

        networkRead = () -> true;
        assertUncertain();

        networkRead = () -> {
            subnets.registerOwned("net-new", Y, List.of("10.90.0.0/16"));
            return true;
        };
        assertEquals(Optional.of(Y), read().vpc());
    }

    @Test
    void aVpcNetworkThatCannotBeToldLeavesItUncertain() {
        subnets.registerOwned("another-flocis", VpcNetworkOwner.UNKNOWN, List.of("10.91.0.0/16"));
        running.add(container("fn", Map.of("shared", PEER, "another-flocis", "10.91.0.5"), Map.of()));

        assertUncertain();
    }

    @Test
    void nothingIsToldWhenTheContainersCannotBeListed() {
        running.add(container("web", Map.of("shared", PEER), Map.of()));
        onRead = () -> {
            throw new IllegalStateException("Docker is not answering");
        };

        assertEquals(Optional.empty(), workloads.read(ip(PEER)));
        assertEquals(1, containerReads.get());
    }

    // Catches: a list of the containers for each connection of a pool that opens at once.
    @Test
    void aBurstOfQuestionsCostsAFewReads() throws Exception {
        running.add(container("fn", Map.of("shared", PEER), labelled(Y)));
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        onRead = () -> {
            firstStarted.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        List<CompletableFuture<Optional<Workload>>> answers = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            answers.add(CompletableFuture.supplyAsync(() -> workloads.read(ip(PEER)), threads));
            firstStarted.await();
            CountDownLatch asking = new CountDownLatch(300);
            for (int i = 0; i < 300; i++) {
                answers.add(CompletableFuture.supplyAsync(() -> {
                    asking.countDown();
                    return workloads.read(ip(PEER));
                }, threads));
            }
            asking.await();
            go.countDown();
            for (CompletableFuture<Optional<Workload>> answer : answers) {
                assertEquals(Optional.of(Y), answer.join().orElseThrow().vpc());
            }
        }
        assertTrue(containerReads.get() <= 4, "reads: " + containerReads.get());
    }

    @Test
    void itsLabelOrTheServiceItIsOfTellsItsSecurityGroupsInItsVpc() {
        WorkloadGroups groups = WorkloadGroups.of("222222222222", List.of("sg-1"));
        running.add(container("job", Map.of("shared", PEER), Map.of(FlociLabels.MANAGED, "true",
                WorkloadVpcLabel.KEY, WorkloadVpcLabel.ofTold(config, new Told(X, groups)))));
        assertEquals(Optional.of(groups), workloads.groupsAt(ip(PEER), X));
        assertEquals(Optional.empty(), workloads.groupsAt(ip(PEER), Y), "a VPC it is not in");

        services.add((id, labels) -> Optional.of(new Told(Y, groups)));
        running.set(0, container("spark", Map.of("net-y", PEER), madeByFloci()));
        assertEquals(Optional.of(groups), workloads.groupsAt(ip(PEER), Y));

        running.set(0, container("spark", Map.of("net-y", PEER), labelled(Y)));
        assertEquals(Optional.empty(), workloads.groupsAt(ip(PEER), Y), "its label names none");
        running.clear();
        assertEquals(Optional.empty(), workloads.groupsAt(ip(PEER), Y), "no container is there");
    }

    // Catches: a workload given the groups of another one that has its address on another network.
    @Test
    void securityGroupsThatDisagreeAreNotKnown() {
        for (Told other : List.of(new Told(X), new Told(X, WorkloadGroups.of("111111111111", List.of("sg-2"))))) {
            running.clear();
            running.add(container("one", Map.of("shared", PEER), Map.of(FlociLabels.MANAGED, "true",
                    WorkloadVpcLabel.KEY, WorkloadVpcLabel.ofTold(config, new Told(X,
                            WorkloadGroups.of("111111111111", List.of("sg-1")))))));
            running.add(container("other", Map.of("elsewhere", PEER), Map.of(FlociLabels.MANAGED, "true",
                    WorkloadVpcLabel.KEY, WorkloadVpcLabel.ofTold(config, other))));

            assertEquals(Optional.empty(), workloads.groupsAt(ip(PEER), X), other.toString());
        }
    }

    private Workload read() {
        return workloads.read(ip(PEER)).orElseThrow();
    }

    private void assertUncertain() {
        Workload workload = read();
        assertFalse(workload.certain(), workload.toString());
        assertFalse(workload.inNoVpc());
        assertEquals(Optional.empty(), workload.vpc());
    }

    private Map<String, String> labelled(VpcNetworkOwner vpc) {
        return Map.of(FlociLabels.MANAGED, "true", WorkloadVpcLabel.KEY, WorkloadVpcLabel.of(config, vpc));
    }

    private static Map<String, String> madeByFloci() {
        return Map.of(FlociLabels.MANAGED, "true");
    }

    private static ClientVpc clientVpc(VpcNetworkOwner vpc) {
        return new ClientVpc(vpc.accountId(), vpc.region(), vpc.vpcId());
    }

    /** A running container as Docker lists it, with its address on each network it is on. */
    static Container container(String id, Map<String, String> networks, Map<String, String> labels) {
        Map<String, Object> attached = new HashMap<>();
        networks.forEach((name, address) -> attached.put(name, Map.of("IPAddress", address)));
        return listed(Map.of("Id", id, "Labels", labels, "HostConfig", Map.of("NetworkMode", "default"),
                "NetworkSettings", Map.of("Networks", attached)));
    }

    /** A running container in the network namespace of the container {@code holder}. */
    static Container joined(String id, String holder, Map<String, String> labels) {
        return listed(Map.of("Id", id, "Labels", labels, "HostConfig", Map.of("NetworkMode", "container:" + holder),
                "NetworkSettings", Map.of("Networks", Map.of())));
    }

    private static Container listed(Map<String, Object> json) {
        return new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .convertValue(json, Container.class);
    }

    static Network network(String name, String subnet) {
        return network(name, subnet, null);
    }

    static Network network(String name, String subnet, String gateway) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getIpam()).thenReturn(new Network.Ipam().withConfig(new Network.Ipam.Config()
                .withSubnet(subnet).withGateway(gateway)));
        return network;
    }

    static InetAddress ip(String literal) {
        return InetAddress.ofLiteral(literal);
    }
}
