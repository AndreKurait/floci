package io.floci.aws.services.msk;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcRelayFixture;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.msk.iam.MskIamListeners;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.Iam;
import io.floci.aws.services.msk.model.JmxExporter;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.NodeExporter;
import io.floci.aws.services.msk.model.OpenMonitoring;
import io.floci.aws.services.msk.model.Prometheus;
import io.floci.aws.services.msk.model.Sasl;
import io.floci.aws.services.msk.model.Scram;
import io.floci.aws.services.msk.model.Unauthenticated;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MskBrokerAddressesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";
    private static final String ARN = "arn:aws:kafka:eu-west-1:000000000000:cluster/orders/"
            + "6a7b1c2d-3e4f-4a5b-8c9d-0e1f2a3b4c5d-1";

    /** Kafka's port, to the broker's listener that advertises the broker's own name. */
    private static final VpcAddressRelays.Forward KAFKA = new VpcAddressRelays.Forward(9092, 9094);
    private static final VpcAddressRelays.Forward NODE_EXPORTER = new VpcAddressRelays.Forward(11002, 11002);

    private Ec2Service ec2;
    private VpcRelayFixture fixture;
    private EmulatorConfig config;
    private MskIamListeners iamListeners;
    private MskBrokerAddresses addresses;

    @BeforeEach
    void setUp() {
        ec2 = mock(Ec2Service.class);
        fixture = new VpcRelayFixture(ec2);
        when(ec2.supplyWithSubnetReferencesHeld(anyString(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        for (String subnetId : List.of("subnet-a", "subnet-b", "subnet-c")) {
            Subnet subnet = new Subnet();
            subnet.setSubnetId(subnetId);
            subnet.setVpcId("vpc-a");
            subnet.setCidrBlock("10.0.1.0/24");
            when(ec2.requireSubnet(REGION, subnetId)).thenReturn(subnet);
            when(ec2.describeSubnets(REGION, List.of(subnetId), Map.of())).thenReturn(List.of(subnet));
        }
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().msk().enabled()).thenReturn(true);
        when(config.services().msk().mock()).thenReturn(false);
        when(config.services().msk().endpointsInVpc()).thenReturn(Optional.empty());
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);
        iamListeners = mock(MskIamListeners.class);
        addresses = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements, iamListeners);
    }

    // Catches: a broker name that is not the shape MSK gives it, or one two clusters of one name share.
    @Test
    void aBrokersNameIsItsIdOnItsClustersNameWhoseIdFollowsFromTheArn() {
        MskCluster cluster = cluster(ARN, 3, List.of("subnet-a"));
        String id = MskBrokerAddresses.dnsId(ARN);

        assertTrue(id.matches("[a-z0-9]{6}"), id);
        assertEquals("orders." + id + ".c1.kafka.eu-west-1.amazonaws.com", MskBrokerAddresses.clusterHost(cluster));
        assertEquals("b-2.orders." + id + ".c1.kafka.eu-west-1.amazonaws.com",
                MskBrokerAddresses.brokerHost(cluster, 2));
        assertEquals(id, MskBrokerAddresses.dnsId(ARN), "the same cluster keeps its name");
        assertNotEquals(id, MskBrokerAddresses.dnsId(ARN.replace("-1", "-2")), "another cluster named alike");
        MskCluster china = cluster("arn:aws-cn:kafka:cn-north-1:000000000000:cluster/orders/abc-1", 1, List.of());
        assertTrue(MskBrokerAddresses.brokerHost(china, 1).endsWith(".c1.kafka.cn-north-1.amazonaws.com.cn"));
    }

    // Catches: brokers piled into one subnet instead of spread evenly over the cluster's client subnets.
    @Test
    void brokersAreInTheClientSubnetsInTurn() {
        MskCluster cluster = cluster(ARN, 4, List.of("subnet-a", "subnet-b"));

        assertEquals(List.of(1, 2, 3, 4), MskBrokerAddresses.brokerIds(cluster));
        assertEquals(List.of("subnet-a", "subnet-b", "subnet-a", "subnet-b"),
                MskBrokerAddresses.brokerIds(cluster).stream()
                        .map(brokerId -> MskBrokerAddresses.subnetOf(cluster, brokerId)).toList());
        assertNull(MskBrokerAddresses.subnetOf(cluster(ARN, 1, List.of()), 1));
    }

    // Catches: a served broker that its name does not reach, or a relay sending its node exporter port elsewhere.
    @Test
    void eachServedBrokerAnswersItsNameAndTheClustersNameAnswersEveryOne() {
        MskCluster cluster = cluster(ARN, 3, List.of("subnet-a", "subnet-b", "subnet-c"));

        addresses.serve(cluster, "172.17.0.4", null);

        assertEquals(Optional.of(List.of("10.0.1.20")),
                addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 1)));
        assertEquals(Optional.of(List.of("10.0.1.22")),
                addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 3).toUpperCase()));
        assertEquals(Optional.of(List.of("10.0.1.20", "10.0.1.21", "10.0.1.22")),
                addresses.addresses(MskBrokerAddresses.clusterHost(cluster)));
        assertEquals(Optional.of("10.0.1.21"), addresses.address(cluster, 2));
        VpcAddressRelays.Relay relay = fixture.placements.all().stream().map(VpcAddressRelays.Placement::relay)
                .filter(candidate -> candidate.id().equals(MskBrokerAddresses.relayId(ARN, 2)))
                .findFirst().orElseThrow();
        assertEquals("subnet-b", relay.subnetId());
        assertEquals("172.17.0.4", relay.targetHost());
        assertEquals(List.of(KAFKA, NODE_EXPORTER), relay.forwards());
        assertTrue(addresses.addresses("b-1.other.abcdef.c1.kafka.eu-west-1.amazonaws.com").isEmpty());
    }

    // Catches: a client of one VPC answered the brokers served in another, or in another account or Region, or a
    // name no cluster serves.
    @Test
    void aServedNameIsAnsweredInAVpcWithTheBrokersServedThereAlone() {
        MskCluster cluster = cluster(ARN, 3, List.of("subnet-a", "subnet-b", "subnet-c"));
        addresses.serve(cluster, "172.17.0.4", null);
        String name = MskBrokerAddresses.clusterHost(cluster);

        assertEquals(Optional.of(DnsAnswer.records(List.of("10.0.1.20", "10.0.1.21", "10.0.1.22"),
                DnsAnswer.DEFAULT_TTL_SECONDS)),
                addresses.answerInVpc(name.toUpperCase() + ".", 1, ACCOUNT, REGION, "vpc-a"));
        assertEquals(Optional.of(DnsAnswer.noData()), addresses.answerInVpc(name, 28, ACCOUNT, REGION, "vpc-a"));
        assertEquals(Optional.empty(), addresses.answerInVpc(name, 1, ACCOUNT, REGION, "vpc-b"));
        assertEquals(Optional.empty(), addresses.answerInVpc(name, 1, "111111111111", REGION, "vpc-a"));
        assertEquals(Optional.empty(), addresses.answerInVpc(name, 1, ACCOUNT, "us-east-1", "vpc-a"));
        assertEquals(Optional.empty(), addresses.answerInVpc(
                "b-1.other.abcdef.c1.kafka.eu-west-1.amazonaws.com", 1, ACCOUNT, REGION, "vpc-a"));
        assertEquals(Optional.empty(), addresses.answerInVpc(null, 1, ACCOUNT, REGION, "vpc-a"));
    }

    // Catches: a broker whose subnet is full taking its cluster's other brokers down with it.
    @Test
    void aBrokerWhoseSubnetHasNoAddressIsLeftOutAndTheOthersAreServed() {
        when(ec2.allocateVpcPrivateIp(anyString(), anyString(), eq("subnet-b"))).thenReturn(Optional.empty());
        MskCluster cluster = cluster(ARN, 2, List.of("subnet-a", "subnet-b"));

        addresses.serve(cluster, "172.17.0.4", null);

        assertEquals(Optional.of("10.0.1.20"), addresses.address(cluster, 1));
        assertTrue(addresses.address(cluster, 2).isEmpty());
        assertTrue(addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 2)).isEmpty());
        assertEquals(Optional.of(List.of("10.0.1.20")), addresses.addresses(MskBrokerAddresses.clusterHost(cluster)));
    }

    // Catches: a relay container created for every broker of a full subnet, each only to find that no address is left,
    // or a broker that holds its address there not forwarded to again.
    @Test
    void aFullSubnetIsAskedForAnAddressOnceAndABrokerServedThereStaysServed() {
        when(ec2.allocateVpcPrivateIp(anyString(), anyString(), eq("subnet-b"))).thenReturn(Optional.empty());
        addresses.serve(cluster(ARN, 2, List.of("subnet-b", "subnet-a")), "172.17.0.4", null);
        when(ec2.allocateVpcPrivateIp(anyString(), anyString(), eq("subnet-a"))).thenReturn(Optional.empty());
        clearInvocations(ec2);

        addresses.serve(cluster(ARN, 6, List.of("subnet-a")), "172.17.0.5", null);

        verify(ec2, times(1)).allocateVpcPrivateIp(anyString(), anyString(), eq("subnet-a"));
        assertEquals(MskBrokerAddresses.relayId(ARN, 2), onlyRelay().id());
        assertEquals("172.17.0.5", onlyRelay().targetHost());
    }

    // Catches: a container started for each of any number of brokers a request names.
    @Test
    void noMoreBrokersAreServedThanAClusterHasOnAws() {
        MskCluster cluster = cluster(ARN, Integer.MAX_VALUE, List.of("subnet-a"));

        addresses.serve(cluster, "172.17.0.4", null);

        assertEquals(60, fixture.placements.all().size());
        assertTrue(addresses.address(cluster, 60).isPresent());
        assertTrue(addresses.address(cluster, 61).isEmpty());
        assertEquals(60, addresses.bootstrap(cluster).size());
        addresses.discard(cluster);
        assertTrue(fixture.present.isEmpty());
    }

    // Catches: a deleted cluster's relays left holding their addresses, or its names still answered.
    @Test
    void aDiscardedClusterRemovesItsRelaysAndForgetsItsNames() {
        MskCluster cluster = cluster(ARN, 2, List.of("subnet-a", "subnet-b"));
        addresses.serve(cluster, "172.17.0.4", null);

        addresses.discard(cluster);

        assertTrue(fixture.present.isEmpty());
        assertTrue(fixture.leased.isEmpty());
        assertTrue(fixture.placements.all().isEmpty());
        assertTrue(addresses.addresses(MskBrokerAddresses.clusterHost(cluster)).isEmpty());
        assertTrue(addresses.addresses(MskBrokerAddresses.brokerHost(cluster, 1)).isEmpty());
    }

    // Catches: a relay left forwarding its node exporter port once the broker container it was served for exited, or
    // one giving up its address or its name as it stops forwarding.
    @Test
    void aBrokerContainerThatExitsLeavesItsRelaysHoldingTheirAddressesAndNamesWithNothingForwarded() {
        MskCluster cluster = cluster(ARN, 2, List.of("subnet-a", "subnet-b"));
        cluster.setContainerId("broker-1");
        addresses.serve(cluster, "172.17.0.4", null);

        addresses.brokerExited(cluster, "broker-1");

        assertEquals(Optional.of("10.0.1.20"), addresses.address(cluster, 1));
        assertEquals(Optional.of("10.0.1.21"), addresses.address(cluster, 2));
        assertEquals(Optional.of(List.of("10.0.1.20", "10.0.1.21")),
                addresses.addresses(MskBrokerAddresses.clusterHost(cluster)));
        assertEquals(2, fixture.placements.all().size());
        for (VpcAddressRelays.Placement placement : fixture.placements.all()) {
            assertEquals(List.of(), placement.relay().forwards(), placement.toString());
            assertNull(placement.relay().targetHost(), placement.toString());
        }
        assertEquals(List.of("relay-3", "relay-4"), fixture.present, "each relay is replaced by one forwarding nothing");
        // Nothing listens behind the address: the relay runs no socat.
        verify(fixture.builder, times(2)).withEntrypoint(List.of("tail"));
    }

    // Catches: a broker started again not forwarded to, or forwarded to at other addresses than its relays held.
    @Test
    void aBrokerServedAgainAfterItsContainerExitedIsForwardedToAtTheAddressesItsRelaysHeld() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setContainerId("broker-1");
        addresses.serve(cluster, "172.17.0.4", null);
        addresses.brokerExited(cluster, "broker-1");

        cluster.setContainerId("broker-2");
        addresses.serve(cluster, "172.17.0.5", null);

        assertEquals(Optional.of("10.0.1.20"), addresses.address(cluster, 1));
        assertEquals("172.17.0.5", onlyRelay().targetHost());
        assertEquals(List.of(KAFKA, NODE_EXPORTER), onlyRelay().forwards());
        addresses.brokerExited(cluster, "broker-2");
        assertEquals(List.of(), onlyRelay().forwards(), "the new container's exit stops the relay forwarding too");
    }

    // Catches: the exit of a broker container the relays no longer forward to stopping the ones they do, or an exit
    // after the cluster was discarded serving its relay again.
    @Test
    void onlyTheExitOfTheBrokerContainerTheRelaysForwardToStopsThemForwarding() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setContainerId("broker-1");
        addresses.serve(cluster, "172.17.0.4", null);
        cluster.setContainerId("broker-2");
        addresses.serve(cluster, "172.17.0.5", null);

        addresses.brokerExited(cluster, "broker-1");
        assertEquals("172.17.0.5", onlyRelay().targetHost());

        addresses.discard(cluster);
        addresses.brokerExited(cluster, "broker-2");
        assertTrue(fixture.present.isEmpty());
        assertTrue(fixture.placements.all().isEmpty());
        assertTrue(fixture.leased.isEmpty());
    }

    // Catches: an exit reported as the relays are torn down putting a relay back that nothing removes, or one after a
    // reset ends no longer stopping a relay forwarding.
    @Test
    void noExitServesARelayOnceTheRelaysAreTornDownUntilAResetEnds() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setContainerId("broker-1");
        addresses.serve(cluster, "172.17.0.4", null);

        addresses.stopManagedContainers();
        addresses.brokerExited(cluster, "broker-1");

        assertTrue(fixture.present.isEmpty());
        assertTrue(fixture.placements.all().isEmpty());
        addresses.afterReset();
        addresses.serve(cluster, "172.17.0.4", null);
        addresses.brokerExited(cluster, "broker-1");
        assertEquals(List.of(), onlyRelay().forwards());
    }

    // Catches: a relay Docker does not replace as its broker exits left forwarding to the exited broker's address.
    @Test
    @SuppressWarnings("unchecked")
    void aRelayDockerDoesNotReplaceAsItsBrokerExitsIsRemoved() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setContainerId("broker-1");
        addresses.serve(cluster, "172.17.0.4", null);
        doThrow(new IllegalStateException("no relay")).when(fixture.lifecycleManager)
                .createAndStart(any(ContainerSpec.class), any(Consumer.class));

        addresses.brokerExited(cluster, "broker-1");

        assertTrue(fixture.present.isEmpty());
        assertTrue(fixture.placements.all().isEmpty());
        assertTrue(addresses.address(cluster, 1).isEmpty());
    }

    // Catches: a create that failed leaving its relay beside the ones of its retry, whose cluster has another ARN, as
    // Docker did not remove it then.
    @Test
    void aRetriedCreateRemovesTheRelayTheFirstTryLeft() {
        MskCluster first = cluster(ARN, 1, List.of("subnet-a"));
        MskCluster retry = cluster(ARN.replace("6a7b1c2d", "7b8c2d3e"), 1, List.of("subnet-a"));
        addresses.serve(first, "172.17.0.4", null);
        doThrow(new IllegalStateException("Docker is busy")).when(fixture.lifecycleManager)
                .removeIfExistsStrict("relay-1");

        addresses.discard(first);

        assertEquals(List.of("relay-1"), fixture.present);
        verify(fixture.lifecycleManager).stop("relay-1", 0);
        assertTrue(addresses.address(first, 1).isEmpty());

        addresses.serve(retry, "172.17.0.5", null);
        assertEquals(List.of("relay-1", "relay-2"), fixture.present, "Docker is still busy");
        verify(fixture.lifecycleManager, times(2)).stop("relay-1", 0);

        dockerRemoves("relay-1");
        addresses.serve(retry, "172.17.0.5", null);

        assertEquals(List.of("relay-2"), fixture.present);
        assertEquals("172.17.0.5", onlyRelay().targetHost());
        assertEquals(Set.of("10.0.1.21"), fixture.leased);
        assertEquals(Optional.of("10.0.1.21"), addresses.address(retry, 1));
    }

    // Catches: a purge that ends while a relay of the closed account still holds its address.
    @Test
    void purgeAccountFailsUntilDockerConfirmsTheAccountsDiscardedRelaysRemoved() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        addresses.serve(cluster, "172.17.0.4", null);
        doThrow(new IllegalStateException("Docker is busy")).when(fixture.lifecycleManager)
                .removeIfExistsStrict("relay-1");
        addresses.discard(cluster);

        addresses.purgeAccount("999999999999");
        assertThrows(IllegalStateException.class,
                () -> addresses.purgeAccount(AwsArnUtils.parse(ARN).accountId()));
        assertEquals(List.of("relay-1"), fixture.present);

        dockerRemoves("relay-1");
        addresses.purgeAccount(AwsArnUtils.parse(ARN).accountId());
        assertTrue(fixture.present.isEmpty());
        assertTrue(fixture.leased.isEmpty());
    }

    // Catches: a relay Docker may run all the same, as only the answer to its start was lost, left forwarding or its
    // broker reported as served, where a client finds nothing.
    @Test
    @SuppressWarnings("unchecked")
    void aRelayWhoseStartFailedForwardsNothingAndItsBrokerIsNotReported() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        doAnswer(invocation -> {
            invocation.<Consumer<String>>getArgument(1).accept("relay-lost");
            fixture.present.add("relay-lost");
            throw new IllegalStateException("start reply lost");
        }).when(fixture.lifecycleManager).createAndStart(any(ContainerSpec.class), any(Consumer.class));
        doThrow(new IllegalStateException("Docker is busy")).when(fixture.lifecycleManager)
                .removeIfExistsStrict("relay-lost");

        addresses.serve(cluster, "172.17.0.4", null);

        verify(fixture.lifecycleManager, atLeastOnce()).stop("relay-lost", 0);
        assertEquals(List.of(), addresses.bootstrap(cluster));
        assertTrue(addresses.address(cluster, 1).isEmpty());

        dockerRemoves("relay-lost");
        fixture.startsRelaysNormally();
        addresses.serve(cluster(ARN.replace("6a7b1c2d", "7b8c2d3e"), 1, List.of("subnet-a")), "172.17.0.5", null);

        assertEquals(List.of("relay-1"), fixture.present);
        assertEquals("172.17.0.5", onlyRelay().targetHost());
    }

    private void dockerRemoves(String relay) {
        doAnswer(invocation -> fixture.present.remove(relay)).when(fixture.lifecycleManager)
                .removeIfExistsStrict(relay);
    }

    // Catches: a port of the broker's, its admin API's or its other listeners' among them, slipping into what the
    // cluster's VPC reaches, or the node exporter's forwarded while no broker runs it. The list is exact on purpose.
    @Test
    void aBrokersRelayForwardsKafkaAndTheNodeExporterItRunsAndNothingElse() {
        MskCluster monitored = cluster(ARN, 1, List.of("subnet-a"));
        addresses.serve(monitored, "172.17.0.4", null);
        assertEquals(List.of(KAFKA, NODE_EXPORTER), onlyRelay().forwards());
        addresses.discard(monitored);

        JmxExporter jmx = new JmxExporter();
        jmx.setEnabledInBroker(true);
        monitored.getOpenMonitoring().getPrometheus().setJmxExporter(jmx);
        monitored.getOpenMonitoring().getPrometheus().getNodeExporter().setEnabledInBroker(false);
        addresses.serve(monitored, "172.17.0.4", null);
        assertEquals(List.of(KAFKA), onlyRelay().forwards(), "Floci serves no JMX exporter");
        addresses.discard(monitored);

        monitored.setOpenMonitoring(null);
        addresses.serve(monitored, "172.17.0.4", null);
        assertEquals(List.of(KAFKA), onlyRelay().forwards());
    }

    // Catches: a cluster that takes only IAM clients answering clients without credentials beside them; IAM clients
    // sent anywhere but to Floci's listener, which checks them; or a listener left open once nothing forwards to it.
    @Test
    void iamClientsAreForwardedToFlociAndNoOthersWhereOnlyTheyAreTaken() {
        MskIamListeners.Broker broker = new MskIamListeners.Broker("floci-aws-msk-abc123", 9092);
        VpcAddressRelays.Forward iam = new VpcAddressRelays.Forward(9098, 41234, "172.30.0.2");
        MskCluster cluster = iamCluster(null, null);
        cluster.setContainerId("broker-1");
        when(iamListeners.open(any())).thenReturn(Optional.of(new MskIamListeners.Target("172.30.0.2", 41234)));

        addresses.serve(cluster, "172.17.0.4", broker);

        assertEquals(List.of(iam), onlyRelay().forwards());
        verify(iamListeners).open(new MskIamListeners.Cluster(ARN, List.of(MskBrokerAddresses.brokerHost(cluster, 1)),
                broker));
        when(iamListeners.isOpen(ARN)).thenReturn(true);
        assertEquals(List.of(), addresses.bootstrap(cluster));
        assertEquals(List.of(MskBrokerAddresses.brokerHost(cluster, 1) + ":9098"), addresses.iamBootstrap(cluster));
        verify(iamListeners, never()).close(ARN);
        addresses.discard(cluster);
        verify(iamListeners).close(ARN);

        cluster.setOpenMonitoring(nodeExporterInBroker());
        addresses.serve(cluster, "172.17.0.4", broker);
        assertEquals(List.of(iam, NODE_EXPORTER), onlyRelay().forwards());
        addresses.discard(cluster);

        for (MskCluster others : List.of(iamCluster(true, null), iamCluster(null, true), iamCluster(true, true))) {
            addresses.serve(others, "172.17.0.4", broker);
            assertEquals(List.of(KAFKA, iam), onlyRelay().forwards());
            assertEquals(List.of(MskBrokerAddresses.brokerHost(cluster, 1) + ":9092"), addresses.bootstrap(others));
            addresses.discard(others);
        }
    }

    // Catches: a cluster that takes only IAM clients opened to everyone in its VPC when Floci cannot listen for them.
    @Test
    void anIamClusterFlociCannotListenForIsServedToNobody() {
        MskCluster cluster = iamCluster(null, null);
        when(iamListeners.open(any())).thenReturn(Optional.empty());

        addresses.serve(cluster, "172.17.0.4", new MskIamListeners.Broker("floci-aws-msk-abc123", 9092));

        assertEquals(List.of(), onlyRelay().forwards());
        assertEquals(List.of(), addresses.bootstrap(cluster));
        assertEquals(List.of(), addresses.iamBootstrap(cluster));

        MskCluster withoutABroker = iamCluster(null, null);
        addresses.serve(withoutABroker, "172.17.0.4", null);
        assertEquals(List.of(), onlyRelay().forwards());
    }

    // Catches: IAM clients still let through to a broker that was replaced or is gone, or as Floci stops.
    @Test
    void theIamListenerClosesOnceNothingForwardsToIt() {
        when(iamListeners.open(any())).thenReturn(Optional.of(new MskIamListeners.Target("172.30.0.2", 41234)));
        MskIamListeners.Broker broker = new MskIamListeners.Broker("floci-aws-msk-abc123", 9092);
        MskCluster cluster = iamCluster(null, null);
        cluster.setContainerId("broker-1");
        addresses.serve(cluster, "172.17.0.4", broker);

        addresses.brokerExited(cluster, "an-earlier-broker");
        verify(iamListeners, never()).close(ARN);
        addresses.brokerExited(cluster, "broker-1");
        verify(iamListeners).close(ARN);
        assertEquals(List.of(), onlyRelay().forwards());

        when(ec2.allocateVpcPrivateIp(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        MskCluster unserved = cluster(ARN.replace("orders", "stock"), 1, List.of("subnet-b"));
        addresses.serve(unserved, "172.17.0.5", broker);
        verify(iamListeners).close(unserved.getClusterArn());

        addresses.stopManagedContainers();
        verify(iamListeners).closeAll();
    }

    private static MskCluster iamCluster(Boolean scram, Boolean unauthenticated) {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setOpenMonitoring(null);
        ClientAuthentication authentication = new ClientAuthentication();
        authentication.setSasl(new Sasl());
        authentication.getSasl().setIam(new Iam());
        authentication.getSasl().getIam().setEnabled(true);
        if (scram != null) {
            authentication.getSasl().setScram(new Scram());
            authentication.getSasl().getScram().setEnabled(scram);
        }
        if (unauthenticated != null) {
            authentication.setUnauthenticated(new Unauthenticated());
            authentication.getUnauthenticated().setEnabled(unauthenticated);
        }
        cluster.setClientAuthentication(authentication);
        return cluster;
    }

    // Catches: a cluster's brokers left out of its VPC though they can be served there, or relays started for one in no
    // client subnet EC2 has.
    @Test
    void aClusterInClientSubnetsEc2KnowsIsServedInItsVpc() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setOpenMonitoring(null);
        assertTrue(addresses.inVpc(cluster));

        assertFalse(addresses.inVpc(cluster(ARN, 1, List.of())), "no client subnet");
        assertFalse(addresses.inVpc(cluster(ARN, 0, List.of("subnet-a"))), "no broker, as a serverless cluster");
        assertFalse(addresses.inVpc(cluster(ARN, 1, List.of("subnet-unknown"))), "a subnet EC2 does not have");

        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        assertFalse(addresses.inVpc(cluster(ARN, 1, List.of("subnet-a"))), "no Docker-backed VPC networks");
    }

    // Catches: endpoints-in-vpc left unset taken for off, or off still serving brokers in their VPC.
    @Test
    void endpointsInVpcUnsetIsOnAndOffServesNone() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        assertTrue(addresses.enabled(), "unset");
        assertTrue(addresses.inVpc(cluster), "unset");

        when(config.services().msk().endpointsInVpc()).thenReturn(Optional.of(true));
        assertTrue(addresses.enabled());
        assertTrue(addresses.inVpc(cluster));

        when(config.services().msk().endpointsInVpc()).thenReturn(Optional.of(false));
        assertFalse(addresses.enabled());
        assertFalse(addresses.inVpc(cluster));
        assertFalse(addresses.needsImagePull(cluster), "no relay, so no image of one");
    }

    // Catches: on and unset told apart by nothing, so an operator who asked for the brokers in their VPC is not told
    // they are not, or one who asked for nothing is warned about it.
    @Test
    void onlyEndpointsInVpcSetToOnWarnsWhereTheBrokersCannotBeServed() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));

        assertEquals(List.of(), warnings(() -> {
            addresses.recoverRelays();
            addresses.explainNotServed(cluster);
        }), "unset");
        when(config.services().msk().endpointsInVpc()).thenReturn(Optional.of(false));
        assertEquals(List.of(), warnings(() -> {
            addresses.recoverRelays();
            addresses.explainNotServed(cluster);
        }), "off");
        when(config.services().msk().endpointsInVpc()).thenReturn(Optional.of(true));
        assertEquals(1, warnings(addresses::recoverRelays).size(), "at the start");
        assertEquals(1, warnings(() -> addresses.explainNotServed(cluster)).size(), "for the cluster");
    }

    // Catches: a relay an earlier Floci left forwarding to a broker once endpoints-in-vpc is turned off.
    @Test
    void turningEndpointsInVpcOffStillTakesUpTheRelaysAnEarlierFlociLeft() {
        addresses.serve(cluster(ARN, 1, List.of("subnet-a")), "172.17.0.4", null);
        when(config.services().msk().endpointsInVpc()).thenReturn(Optional.of(false));
        MskBrokerAddresses restarted = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements, iamListeners);

        restarted.recoverRelays();

        assertTrue(fixture.placements.all().isEmpty());
    }

    // Catches: bootstrap brokers that name a broker no relay serves, or any once broker 1, whose name every client is
    // given, is not served.
    @Test
    void theBootstrapBrokersInTheVpcAreTheServedOnesWhileBrokerOneIs() {
        when(ec2.allocateVpcPrivateIp(anyString(), anyString(), eq("subnet-b"))).thenReturn(Optional.empty());
        MskCluster cluster = cluster(ARN, 3, List.of("subnet-a", "subnet-b", "subnet-c"));
        assertEquals(List.of(), addresses.bootstrap(cluster));

        addresses.serve(cluster, "172.17.0.4", null);
        assertEquals(List.of(MskBrokerAddresses.brokerHost(cluster, 1) + ":9092",
                MskBrokerAddresses.brokerHost(cluster, 3) + ":9092"), addresses.bootstrap(cluster));

        MskCluster withoutBrokerOne = cluster(ARN.replace("orders", "stock"), 2, List.of("subnet-b", "subnet-a"));
        addresses.serve(withoutBrokerOne, "172.17.0.5", null);
        assertTrue(addresses.address(withoutBrokerOne, 2).isPresent());
        assertEquals(List.of(), addresses.bootstrap(withoutBrokerOne));
    }

    // Catches: relays left on MSK's own network, which does not reach a broker on the one MSK's docker-network names,
    // or that has no such network to join.
    @Test
    void theRelaysJoinTheNetworkMsksSettingNames() {
        Optional<String> named = Optional.of("compose_default");
        when(config.services().msk().dockerNetwork()).thenReturn(named);
        when(config.services().ec2().socatImage()).thenReturn("alpine/socat");
        BackendNetworks backendNetworks = mock(BackendNetworks.class);
        when(backendNetworks.network("msk", named)).thenReturn("compose_default");
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        MskBrokerAddresses onNamed = new MskBrokerAddresses(config, ec2, new RegionResolver(REGION, ACCOUNT),
                fixture.containerBuilder, fixture.lifecycleManager, storageFactory,
                mock(SecurityGroupFirewallManager.class), mock(DockerBridgeAddress.class), backendNetworks,
                iamListeners);
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));

        onNamed.serve(cluster, "floci-aws-msk-abc123", null);

        assertEquals(Optional.of("10.0.1.20"), onNamed.address(cluster, 1));
        verify(fixture.builder).withDockerNetwork(named);
    }

    // Catches: a cluster's create waiting on the download of the relays' image, or a failed download failing it.
    @Test
    void aClusterServedInItsVpcAlsoWaitsForTheRelaysImage() {
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        assertFalse(addresses.needsImagePull(cluster));
        when(fixture.lifecycleManager.needsImagePull("alpine/socat")).thenReturn(true);
        assertTrue(addresses.needsImagePull(cluster));

        doThrow(new IllegalStateException("no registry")).when(fixture.lifecycleManager).pullImage("alpine/socat");
        addresses.pullImage(cluster);

        verify(fixture.lifecycleManager).pullImage("alpine/socat");
    }

    /** The warnings the class logs while {@code action} runs. */
    private static List<String> warnings(Runnable action) {
        return LogCapture.warnings(LogCapture.captureFromThisThread(MskBrokerAddresses.class, action));
    }

    // Catches: a 64-character cluster name, which MSK accepts, giving its brokers a name no DNS query can carry.
    @Test
    void aClusterNameLongerThanADnsLabelIsCutToOne() {
        String name = "a".repeat(64);
        MskCluster cluster = cluster(ARN, 1, List.of("subnet-a"));
        cluster.setClusterName(name);

        assertEquals("a".repeat(63) + "." + MskBrokerAddresses.dnsId(ARN) + ".c1.kafka.eu-west-1.amazonaws.com",
                MskBrokerAddresses.clusterHost(cluster));
        assertEquals("orders", MskBrokerAddresses.nameLabel("orders"));
        assertEquals("é".repeat(31), MskBrokerAddresses.nameLabel("é".repeat(32)), "two octets a character");
    }

    // Catches: relays an earlier Floci left holding their addresses: one written down, and one Docker still runs that
    // never was, as a Floci without persisted storage leaves; and a Floci that can serve no broker asking Docker.
    @Test
    void aStartTakesUpTheRelaysAnEarlierFlociLeft() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        addresses.recoverRelays();
        verifyNoInteractions(fixture.docker);

        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        Container survivor = mock(Container.class);
        when(survivor.getId()).thenReturn("survivor");
        when(survivor.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "never-written"));
        when(fixture.docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec())
                .thenReturn(List.of(survivor));
        addresses.recoverRelays();
        verify(fixture.lifecycleManager).removeIfExistsStrict("survivor");

        addresses.serve(cluster(ARN, 1, List.of("subnet-a")), "172.17.0.4", null);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        MskBrokerAddresses restarted = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements, iamListeners);
        restarted.recoverRelays();

        String relayId = MskBrokerAddresses.relayId(ARN, 1);
        // Once as it was first served, to clear its name, and once as the restart takes it up.
        verify(fixture.lifecycleManager, times(2))
                .removeIfExistsStrict(argThat((String name) -> name.contains(relayId)));
        assertTrue(fixture.placements.all().isEmpty(), "the written-down relay is taken up");
    }

    /** The one relay written down. */
    private VpcAddressRelays.Relay onlyRelay() {
        List<VpcAddressRelays.Placement> placed = fixture.placements.all();
        assertEquals(1, placed.size(), placed.toString());
        return placed.getFirst().relay();
    }

    // Catches: a disabled MSK listing Docker's containers at startup, with no relay of its own to take up.
    @Test
    void aDisabledMskWithNoRelayWrittenDownLeavesDockerAlone() {
        when(config.services().msk().enabled()).thenReturn(false);

        addresses.recoverRelays();

        verifyNoInteractions(fixture.docker);
    }

    // Catches: a relay written down while MSK was enabled holding its address for as long as MSK is disabled.
    @Test
    void aDisabledMskTakesUpTheRelaysWrittenDown() {
        addresses.serve(cluster(ARN, 1, List.of("subnet-a")), "172.17.0.4", null);
        assertFalse(fixture.placements.all().isEmpty(), "the relay is written down");
        when(config.services().msk().enabled()).thenReturn(false);
        MskBrokerAddresses restarted = new MskBrokerAddresses(config, new RegionResolver(REGION, ACCOUNT),
                fixture.relays(MskBrokerAddresses.SERVICE, null), fixture.placements, iamListeners);

        restarted.recoverRelays();

        assertTrue(fixture.placements.all().isEmpty(), "the written-down relay is taken up");
    }

    /** Open monitoring that has the brokers run the node exporter. */
    static OpenMonitoring nodeExporterInBroker() {
        NodeExporter nodeExporter = new NodeExporter();
        nodeExporter.setEnabledInBroker(true);
        Prometheus prometheus = new Prometheus();
        prometheus.setNodeExporter(nodeExporter);
        OpenMonitoring openMonitoring = new OpenMonitoring();
        openMonitoring.setPrometheus(prometheus);
        return openMonitoring;
    }

    private static MskCluster cluster(String arn, int brokers, List<String> clientSubnets) {
        MskCluster cluster = new MskCluster(arn, "orders", "3.6.0");
        cluster.setNumberOfBrokerNodes(brokers);
        cluster.setAccountId(ACCOUNT);
        BrokerNodeGroupInfo brokerNodeGroupInfo = new BrokerNodeGroupInfo();
        brokerNodeGroupInfo.setClientSubnets(clientSubnets);
        cluster.setBrokerNodeGroupInfo(brokerNodeGroupInfo);
        cluster.setOpenMonitoring(nodeExporterInBroker());
        return cluster;
    }
}
