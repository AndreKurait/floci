package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.VpcAddressRelayRoutes;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.VpcRouteTableListener;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.msk.iam.MskIamListeners;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.NodeExporter;
import io.floci.aws.services.msk.model.OpenMonitoring;
import io.floci.aws.services.msk.model.Prometheus;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * A cluster's brokers, by the DNS names MSK gives them, served in their VPC. As "MSK distributes the broker nodes
 * evenly over the subnets that you specify" (MSK developer guide), broker {@code n} is in the cluster's client subnets
 * in turn, and as a broker is reached on its own address in its subnet, a relay at an address of that subnet forwards
 * Kafka's port 9092 to the cluster's broker on MSK's backend network ({@link BackendNetworks}), which no workload's
 * container is on. While the cluster's open monitoring has its brokers run the node exporter, the relay forwards
 * {@value #NODE_EXPORTER_PORT} too, where "Amazon MSK uses ... port 11002 for the Node Exporter". For a cluster with
 * IAM authentication on it forwards MSK's port for IAM clients to Floci, which checks them before the broker sees
 * anything of theirs ({@link MskIamListeners}); port 9092 is not forwarded when IAM is all the cluster takes. It
 * forwards nothing else ({@link #forwards}). Every broker of a cluster is the one Redpanda broker Floci runs for it, so
 * each relay reaches the same broker, which advertises broker 1's name to the clients that come through any of them.
 *
 * <p>{@code floci.services.msk.endpoints-in-vpc} has three states: unset, brokers are served wherever they can be; on,
 * the same, with a warning where they cannot be; off, none is served.
 *
 * <p>Floci's DNS server answers a served broker's name with its relay's address, and the cluster's own name, the
 * broker's without {@code b-<n>.}, with every served broker's, as the AMP user guide has a scraper find all brokers
 * through "the cluster's base DNS name". A relay's id follows from the cluster and the broker, so nothing is kept
 * beyond the relays' placements.
 *
 * <p>A relay forwards only while the broker container it was served for runs. Once that container exits, each of the
 * cluster's relays keeps its address and its name with nothing forwarded ({@link #brokerExited}), until
 * {@link #serve} forwards it to the broker's address again.
 *
 * <p>A relay Docker does not confirm removed, as its cluster's create fails or its cluster is deleted, is stopped, and
 * removed as the next cluster is served, such as that of the create's retry.
 */
@ApplicationScoped
public class MskBrokerAddresses implements VpcDependencyProvider, ContainerTeardown, Resettable,
        VpcRouteTableListener, AccountPurgeable {

    static final String SERVICE = "msk-broker";
    /** "Amazon MSK uses port 11001 for the JMX Exporter and port 11002 for the Node Exporter" (MSK developer guide). */
    public static final int NODE_EXPORTER_PORT = 11002;
    private static final int RELAY_ID_LENGTH = 20;
    private static final int DNS_ID_LENGTH = 6;
    /** RFC 1035's limit on a label of a DNS name, in octets. */
    private static final int MAX_LABEL_OCTETS = 63;
    private static final String DNS_ID_CHARACTERS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int LOCK_STRIPES = 64;
    /**
     * The most brokers of one cluster that get a relay, each a container of its own: Amazon MSK's quota of brokers per
     * KRaft-based cluster.
     */
    static final int MAX_RELAYED_BROKERS = 60;
    private static final Logger LOG = Logger.getLogger(MskBrokerAddresses.class);

    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final VpcAddressRelays relays;
    private final VpcAddressRelays.Placements placements;
    private final MskIamListeners iamListeners;
    /** The relays behind each served name, lowercase: a broker's name has its own, the cluster's name every one. */
    private final Map<String, List<String>> relayIdsByHost = new ConcurrentHashMap<>();
    /** The broker container each cluster's relays forward to, by cluster ARN, while they forward to it. */
    private final Map<String, String> forwardingTo = new ConcurrentHashMap<>();
    /** The relays Docker has not confirmed removed, by relay id, with their cluster's ARN ({@link #removeRelay}). */
    private final Map<String, String> notRemoved = new ConcurrentHashMap<>();
    /** Locks by cluster, striped so they stay bounded: one cluster's brokers are served or discarded at a time. */
    private final Object[] locks = new Object[LOCK_STRIPES];
    /** Set as the relays are torn down, after which no broker's exit serves a relay; cleared as a reset ends. */
    private volatile boolean tornDown;

    @Inject
    public MskBrokerAddresses(EmulatorConfig config, Ec2Service ec2Service, RegionResolver regionResolver,
                              ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                              StorageFactory storageFactory, SecurityGroupFirewallManager firewallManager,
                              DockerBridgeAddress dockerBridgeAddress, BackendNetworks backendNetworks,
                              MskIamListeners iamListeners) {
        this(config, regionResolver, ec2Service, containerBuilder, lifecycleManager, backendNetworks,
                VpcAddressRelays.Placements.stored(storageFactory.create("msk", "msk-broker-relays.json",
                        new TypeReference<Map<String, VpcAddressRelays.Placement>>() {})),
                VpcAddressRelayRoutes.of(config, ec2Service, firewallManager, dockerBridgeAddress), iamListeners);
    }

    private MskBrokerAddresses(EmulatorConfig config, RegionResolver regionResolver, Ec2Service ec2Service,
                               ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                               BackendNetworks backendNetworks, VpcAddressRelays.Placements placements,
                               VpcAddressRelayRoutes routes, MskIamListeners iamListeners) {
        // The relays join the network the brokers are on, where they reach a broker.
        this(config, regionResolver, new VpcAddressRelays(
                new VpcContainerLeases(ec2Service, "MSK", lifecycleManager::getDockerClient),
                containerBuilder, lifecycleManager, config, SERVICE, config.services().ec2().socatImage(),
                () -> backendNetworks.network(RedpandaManager.SERVICE, config.services().msk().dockerNetwork()),
                BackendNetworks.memberLabels(RedpandaManager.SERVICE), placements, routes), placements, iamListeners);
    }

    MskBrokerAddresses(EmulatorConfig config, RegionResolver regionResolver, VpcAddressRelays relays,
                       VpcAddressRelays.Placements placements, MskIamListeners iamListeners) {
        this.config = config;
        this.regionResolver = regionResolver;
        this.relays = relays;
        this.placements = placements;
        this.iamListeners = iamListeners;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    /**
     * Stops programming the relays' routes as Floci shuts down; a reset keeps them, as its relays are served again.
     */
    @Override
    public void beginShutdown() {
        relays.close();
    }

    /** As {@link #beginShutdown}, should the shutdown teardown not have run. */
    @PreDestroy
    void close() {
        relays.close();
    }

    /**
     * The cluster's own DNS name, {@code <clusterName>.<id>.c1.kafka.<region>.<dnsSuffix>}, which a broker's name
     * extends with {@code b-<n>.}. The MSK developer guide's names, such as
     * {@code b-1.myTestCluster.123z8u.c2.kafka.us-east-1.amazonaws.com}, give two clusters of one name different
     * ids, so the id follows from the cluster's ARN, six letters and digits as in those names, and stays the same
     * across restarts without being stored. No source says what the {@code c<d>} label stands for; Floci uses
     * {@code c1}. A cluster name may be 64 characters long, one more than a DNS label holds, so its label is the
     * name's first 63 octets; the id still tells two such clusters apart.
     */
    public static String clusterHost(MskCluster cluster) {
        String region = AwsArnUtils.parse(cluster.getClusterArn()).region();
        return nameLabel(cluster.getClusterName()) + "." + dnsId(cluster.getClusterArn()) + ".c1.kafka." + region
                + "." + AwsRegions.dnsSuffixFor(region);
    }

    /** The cluster name as a DNS label: as long a start of it as fits {@value #MAX_LABEL_OCTETS} octets. */
    static String nameLabel(String clusterName) {
        String label = clusterName;
        while (label.getBytes(StandardCharsets.UTF_8).length > MAX_LABEL_OCTETS) {
            label = label.substring(0, label.offsetByCodePoints(label.length(), -1));
        }
        return label;
    }

    /** Broker {@code brokerId}'s DNS name, {@code b-<brokerId>.} and its cluster's. */
    public static String brokerHost(MskCluster cluster, int brokerId) {
        return "b-" + brokerId + "." + clusterHost(cluster);
    }

    static String dnsId(String clusterArn) {
        byte[] digest = Digests.sha256(clusterArn.getBytes(StandardCharsets.UTF_8));
        StringBuilder id = new StringBuilder(DNS_ID_LENGTH);
        for (int i = 0; i < DNS_ID_LENGTH; i++) {
            id.append(DNS_ID_CHARACTERS.charAt(Math.floorMod(digest[i], DNS_ID_CHARACTERS.length())));
        }
        return id.toString();
    }

    /** The cluster's broker ids, 1 to its number of broker nodes, as its brokers' names count them. */
    public static List<Integer> brokerIds(MskCluster cluster) {
        return IntStream.rangeClosed(1, cluster.getNumberOfBrokerNodes()).boxed().toList();
    }

    /** The ids of the brokers that can get a relay, the first {@link #MAX_RELAYED_BROKERS} of {@link #brokerIds}. */
    private static List<Integer> relayedBrokerIds(MskCluster cluster) {
        return IntStream.rangeClosed(1, Math.min(cluster.getNumberOfBrokerNodes(), MAX_RELAYED_BROKERS)).boxed()
                .toList();
    }

    /**
     * The client subnet broker {@code brokerId} is in: the cluster's client subnets in turn, as MSK distributes the
     * brokers evenly over them; null for a cluster that names none.
     */
    public static String subnetOf(MskCluster cluster, int brokerId) {
        List<String> subnets = cluster.getBrokerNodeGroupInfo() != null
                ? cluster.getBrokerNodeGroupInfo().getClientSubnets() : null;
        if (subnets == null || subnets.isEmpty()) {
            return null;
        }
        return subnets.get(Math.floorMod(brokerId - 1, subnets.size()));
    }

    /** The cluster's broker instance type, such as {@code kafka.m5.large}; null when it names none. */
    public static String instanceType(MskCluster cluster) {
        return cluster.getBrokerNodeGroupInfo() == null ? null : cluster.getBrokerNodeGroupInfo().getInstanceType();
    }

    /**
     * Whether the cluster's brokers are Express brokers, by their instance type: the MSK developer guide names Express
     * instance types {@code express.<size>}, such as {@code express.m7g.large}.
     */
    public static boolean expressBrokers(MskCluster cluster) {
        String instanceType = instanceType(cluster);
        return instanceType != null && instanceType.startsWith("express.");
    }

    /** Whether the cluster's open monitoring has its brokers run the node exporter. */
    public static boolean runsNodeExporter(MskCluster cluster) {
        NodeExporter nodeExporter = Optional.ofNullable(cluster.getOpenMonitoring())
                .map(OpenMonitoring::getPrometheus)
                .map(Prometheus::getNodeExporter)
                .orElse(null);
        return nodeExporter != null && Boolean.TRUE.equals(nodeExporter.getEnabledInBroker());
    }

    /** Whether brokers can be served in their VPC: outside mock mode, with Docker-backed VPC networks. */
    private boolean vpcsHaveNetworks() {
        return !config.services().msk().mock()
                && config.services().ec2().vpcNetworks().enabled() && !config.services().ec2().mock();
    }

    /** Whether brokers are served in their VPC: where they can be, unless {@code endpoints-in-vpc} is off. */
    public boolean enabled() {
        return config.services().msk().endpointsInVpc().orElse(true) && vpcsHaveNetworks();
    }

    /** Whether {@code endpoints-in-vpc} asks for the brokers in their VPC, rather than being left unset. */
    private boolean askedFor() {
        return config.services().msk().endpointsInVpc().orElse(false);
    }

    /**
     * Whether the cluster's brokers are served in their VPC: they are in client subnets, and EC2 knows the first. One
     * it does not know is as good as none, as a cluster may name any while Floci's EC2 is not used.
     */
    public boolean inVpc(MskCluster cluster) {
        String subnetId = subnetOf(cluster, 1);
        return enabled() && subnetId != null && cluster.getNumberOfBrokerNodes() > 0
                && relays.knowsSubnet(accountId(cluster), region(cluster), subnetId);
    }

    /** Warns that the cluster's brokers are not {@link #inVpc}, when {@code endpoints-in-vpc} asks for them there. */
    public void explainNotServed(MskCluster cluster) {
        if (askedFor()) {
            LOG.warnv("The brokers of MSK cluster {0} are not served in their VPC: it is not a provisioned cluster in "
                    + "client subnets EC2 has, or VPCs have no Docker-backed networks", cluster.getClusterName());
        }
    }

    /** Whether the cluster's first start downloads the image of the relays its brokers are served through. */
    public boolean needsImagePull(MskCluster cluster) {
        return inVpc(cluster) && relays.needsImagePull();
    }

    /** Downloads the relays' image, if the cluster's brokers are served through relays; a failure is only logged. */
    public void pullImage(MskCluster cluster) {
        if (!inVpc(cluster)) {
            return;
        }
        try {
            relays.pullImage();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not download the image of the relays that serve MSK cluster {0} in its VPC",
                    cluster.getClusterName());
        }
    }

    /**
     * Every port a broker is served on at its address, and what is behind it: Kafka's, to the broker's listener that
     * advertises the name of the broker, unless the cluster takes only IAM clients, which that listener cannot check;
     * the port of IAM clients, to Floci's listener for them; and the node exporter's while the cluster's brokers run
     * it. The broker's other ports, among them its admin API's, are never forwarded.
     *
     * @param forIam Floci's listener for the cluster's IAM clients, null while it has none
     */
    static List<VpcAddressRelays.Forward> forwards(MskCluster cluster, MskIamListeners.Target forIam) {
        List<VpcAddressRelays.Forward> forwards = new ArrayList<>();
        if (!RedpandaManager.requiresIam(cluster)) {
            forwards.add(new VpcAddressRelays.Forward(RedpandaManager.KAFKA_PORT,
                    RedpandaManager.KAFKA_VPC_LISTENER_PORT));
        }
        if (forIam != null) {
            forwards.add(new VpcAddressRelays.Forward(MskIamListeners.PORT, forIam.port(), forIam.host()));
        }
        if (runsNodeExporter(cluster)) {
            forwards.add(new VpcAddressRelays.Forward(NODE_EXPORTER_PORT, NODE_EXPORTER_PORT));
        }
        return List.copyOf(forwards);
    }

    /**
     * The cluster's bootstrap brokers in its VPC, {@code <name>:9092} for each broker served there; empty unless
     * broker 1 is, whose name the clients of all of them are given, and for a cluster that takes only IAM clients.
     */
    public List<String> bootstrap(MskCluster cluster) {
        return RedpandaManager.requiresIam(cluster) ? List.of() : names(cluster, RedpandaManager.KAFKA_PORT);
    }

    /** As {@link #bootstrap}, for the cluster's IAM clients, while Floci listens for them. */
    public List<String> iamBootstrap(MskCluster cluster) {
        return iamListeners.isOpen(cluster.getClusterArn()) ? names(cluster, MskIamListeners.PORT) : List.of();
    }

    private List<String> names(MskCluster cluster, int port) {
        if (address(cluster, 1).isEmpty()) {
            return List.of();
        }
        return relayedBrokerIds(cluster).stream().filter(brokerId -> address(cluster, brokerId).isPresent())
                .map(brokerId -> brokerHost(cluster, brokerId) + ":" + port).toList();
    }

    /**
     * Serves each broker of the cluster at an address of its subnet, relayed to the cluster's broker at
     * {@code target} on the brokers' network ({@link RedpandaManager.SiblingBroker#relayTarget}), and makes the
     * names of those served known. A broker whose subnet has no address to give is left out, and logged, as is one
     * Docker does not serve; so is every later broker of that subnet that holds no address yet, and every broker past
     * the first {@value #MAX_RELAYED_BROKERS}. The relays forward while the cluster's broker container, the one it
     * names now, runs ({@link #brokerExited}). The relays Docker did not confirm removed before, of any cluster, are
     * removed first.
     *
     * @param forFloci where Floci reaches the broker to pass on what the cluster's IAM clients send, null when they
     *                 are not served
     */
    public void serve(MskCluster cluster, String target, MskIamListeners.Broker forFloci) {
        removeNotRemoved();
        synchronized (lock(cluster.getClusterArn())) {
            MskIamListeners.Target forIam = forFloci == null ? null
                    : iamListeners.open(new MskIamListeners.Cluster(cluster.getClusterArn(),
                            relayedBrokerIds(cluster).stream().map(id -> brokerHost(cluster, id)).toList(),
                            forFloci)).orElse(null);
            List<VpcAddressRelays.Forward> forwards = forwards(cluster, forIam);
            List<String> served = new ArrayList<>();
            Set<String> fullSubnets = new HashSet<>();
            if (cluster.getNumberOfBrokerNodes() > MAX_RELAYED_BROKERS) {
                LOG.warnv("MSK cluster {0} has {1} brokers; only the first {2} are served in its VPC",
                        cluster.getClusterName(), cluster.getNumberOfBrokerNodes(), MAX_RELAYED_BROKERS);
            }
            for (int brokerId : relayedBrokerIds(cluster)) {
                String relayId = relayId(cluster.getClusterArn(), brokerId);
                String name = brokerName(cluster, brokerId);
                String subnetId = subnetOf(cluster, brokerId);
                if (fullSubnets.contains(subnetId) && relays.address(relayId).isEmpty()) {
                    LOG.warnv("MSK {0} is not served in its VPC: subnet {1} has no address left", name, subnetId);
                    continue;
                }
                // Serving it removes the relay it had.
                notRemoved.remove(relayId);
                String host = brokerHost(cluster, brokerId).toLowerCase(Locale.ROOT);
                try {
                    relays.serve(new VpcAddressRelays.Relay(relayId, accountId(cluster), region(cluster), null,
                            subnetId, forwards, target, name), null);
                    relayIdsByHost.put(host, List.of(relayId));
                    served.add(relayId);
                } catch (VpcAddressRelays.NoAddressException e) {
                    fullSubnets.add(subnetId);
                    LOG.warnv(e, "MSK {0} is not served in its VPC", name);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "MSK {0} is not served in its VPC", name);
                    relayIdsByHost.remove(host);
                    removeRelay(cluster.getClusterArn(), relayId);
                }
            }
            if (!served.isEmpty()) {
                relayIdsByHost.put(clusterHost(cluster).toLowerCase(Locale.ROOT), List.copyOf(served));
            } else {
                relayIdsByHost.remove(clusterHost(cluster).toLowerCase(Locale.ROOT));
            }
            if (!served.isEmpty() && cluster.getContainerId() != null) {
                forwardingTo.put(cluster.getClusterArn(), cluster.getContainerId());
            } else {
                forwardingTo.remove(cluster.getClusterArn());
                iamListeners.close(cluster.getClusterArn());
            }
        }
    }

    /**
     * Stops the cluster's relays forwarding, as its broker container {@code containerId} exited: each keeps its address
     * and its name, with nothing listening behind it, until {@link #serve} forwards it to the broker's address again.
     * Nothing happens for a container other than the one the relays forward to, for a discarded cluster, or once the
     * relays are torn down. A relay Docker does not replace is removed instead, and one Docker does not confirm removed
     * is logged.
     */
    public void brokerExited(MskCluster cluster, String containerId) {
        String clusterArn = cluster.getClusterArn();
        synchronized (lock(clusterArn)) {
            if (tornDown || containerId == null || !forwardingTo.remove(clusterArn, containerId)) {
                return;
            }
            for (int brokerId : relayedBrokerIds(cluster)) {
                holdWithNothingForwarded(cluster, brokerId);
            }
            iamListeners.close(clusterArn);
        }
    }

    private void holdWithNothingForwarded(MskCluster cluster, int brokerId) {
        String relayId = relayId(cluster.getClusterArn(), brokerId);
        Optional<String> address = relays.address(relayId);
        if (address.isEmpty()) {
            return;
        }
        String name = brokerName(cluster, brokerId);
        try {
            relays.serve(new VpcAddressRelays.Relay(relayId, accountId(cluster), region(cluster), null,
                    subnetOf(cluster, brokerId), List.of(), null, name), address.get());
            LOG.infov("MSK {0} keeps {1} with nothing forwarded: its broker container exited", name, address.get());
        } catch (RuntimeException e) {
            LOG.warnv(e, "MSK {0} could not keep its address with nothing forwarded; its relay is removed", name);
            removeRelay(cluster.getClusterArn(), relayId);
        }
    }

    /**
     * Removes a relay, under its cluster's lock. One Docker does not confirm removed is stopped, so that it forwards
     * nothing, and removed as the next cluster is served ({@link #removeNotRemoved}).
     */
    private void removeRelay(String clusterArn, String relayId) {
        try {
            relays.stop(relayId);
            notRemoved.remove(relayId);
        } catch (RuntimeException e) {
            notRemoved.put(relayId, clusterArn);
            LOG.errorv(e, "MSK broker relay {0} stays until Docker confirms it removed", relayId);
        }
    }

    /**
     * Tries again to remove every relay Docker did not confirm removed. Called with no cluster's lock held, as it takes
     * each relay's own cluster's.
     */
    private void removeNotRemoved() {
        notRemoved.forEach((relayId, clusterArn) -> {
            synchronized (lock(clusterArn)) {
                if (notRemoved.containsKey(relayId)) {
                    removeRelay(clusterArn, relayId);
                }
            }
        });
    }

    private static String brokerName(MskCluster cluster, int brokerId) {
        return "broker b-" + brokerId + " of cluster " + cluster.getClusterName();
    }

    private static String region(MskCluster cluster) {
        return AwsArnUtils.parse(cluster.getClusterArn()).region();
    }

    private String accountId(MskCluster cluster) {
        return cluster.getAccountId() != null ? cluster.getAccountId()
                : AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getAccountId());
    }

    /**
     * Forgets the cluster's names and removes its brokers' relays, as the cluster goes. One Docker does not confirm
     * removed stays tracked, holding its address, until the next cluster is served, Floci stops or a restart removes
     * it.
     */
    public void discard(MskCluster cluster) {
        synchronized (lock(cluster.getClusterArn())) {
            forwardingTo.remove(cluster.getClusterArn());
            relayIdsByHost.remove(clusterHost(cluster).toLowerCase(Locale.ROOT));
            for (int brokerId : relayedBrokerIds(cluster)) {
                relayIdsByHost.remove(brokerHost(cluster, brokerId).toLowerCase(Locale.ROOT));
                removeRelay(cluster.getClusterArn(), relayId(cluster.getClusterArn(), brokerId));
            }
            iamListeners.close(cluster.getClusterArn());
        }
    }

    /**
     * The address broker {@code brokerId} is served at in its subnet, while a relay serves it: not that of a relay that
     * only holds it until Docker confirms it removed.
     */
    public Optional<String> address(MskCluster cluster, int brokerId) {
        return addresses(brokerHost(cluster, brokerId)).stream().flatMap(List::stream).findFirst();
    }

    /**
     * The addresses a served name resolves to, those of its brokers served now; empty when the name is no served
     * broker's or cluster's.
     *
     * @param host the name, without a trailing dot, in any case
     */
    Optional<List<String>> addresses(String host) {
        List<String> relayIds = relayIdsByHost.get(host.toLowerCase(Locale.ROOT));
        if (relayIds == null) {
            return Optional.empty();
        }
        return Optional.of(relayIds.stream().map(relays::address).flatMap(Optional::stream).toList());
    }

    /**
     * What a client in one VPC is answered for a served name: the addresses of the name's brokers served in that
     * VPC, for the account and Region that own it. Empty when none is, whichever other VPC serves a broker of that
     * name, so a client of one VPC learns no broker of another's.
     *
     * @param name the name, with or without a trailing dot, in any case
     */
    public Optional<DnsAnswer> answerInVpc(String name, int type, String accountId, String region, String vpcId) {
        if (name == null) {
            return Optional.empty();
        }
        String host = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        List<String> relayIds = relayIdsByHost.get(host.toLowerCase(Locale.ROOT));
        if (relayIds == null) {
            return Optional.empty();
        }
        List<String> addresses = relayIds.stream().map(relays::lease).flatMap(Optional::stream)
                .filter(lease -> lease.accountId().equals(accountId) && lease.region().equals(region)
                        && lease.vpcId().equals(vpcId))
                .map(VpcContainerLeases.Lease::address).toList();
        if (addresses.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(type == 1 ? DnsAnswer.records(addresses, DnsAnswer.DEFAULT_TTL_SECONDS)
                : DnsAnswer.noData());
    }

    static String relayId(String clusterArn, int brokerId) {
        return Digests.sha256Hex(clusterArn + "#" + brokerId).substring(0, RELAY_ID_LENGTH);
    }

    /**
     * As Floci starts, takes up every relay an earlier Floci left ({@link VpcAddressRelays#recoverAll}), whose
     * brokers it does not run again: those written down, and those Docker still runs that never were, as a Floci
     * stopped without persisted storage leaves them. Only when MSK is enabled and brokers can be served in their VPC,
     * or relays are written down from when they could, so a Floci that can serve none asks Docker nothing. Turning
     * {@code endpoints-in-vpc} off leaves none of an earlier Floci's behind.
     */
    void recoverRelays() {
        boolean mskEnabled = config.services().msk().enabled();
        if (mskEnabled && askedFor() && !vpcsHaveNetworks()) {
            LOG.warn("floci.services.msk.endpoints-in-vpc is on, but MSK brokers are not served in their VPC: that "
                    + "needs Docker-backed VPC networks (floci.services.ec2.vpc-networks.enabled) and neither MSK nor "
                    + "EC2 in mock mode");
        }
        if ((mskEnabled && vpcsHaveNetworks()) || !placements.all().isEmpty()) {
            relays.recoverAll();
        }
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return relays.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return relays.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    /** Programs the VPC routes of the broker relays of the route table's VPC. */
    @Override
    public void onRouteTableUpdated(String region, RouteTable routeTable) {
        relays.routeTableUpdated(region, routeTable);
    }

    /** Programs the VPC routes of the broker relays of the VPC, a target of whose routes changed. */
    @Override
    public void onVpcTargetsChanged(String accountId, String region, String vpcId) {
        relays.vpcChanged(accountId, region, vpcId);
    }

    /**
     * Removes every relay. A broker's exit reported from here on serves none ({@link #brokerExited}): one under way
     * finishes first, as each cluster's lock is taken once before the relays go.
     */
    @Override
    public void stopManagedContainers() {
        tornDown = true;
        for (Object lock : locks) {
            synchronized (lock) {
                forwardingTo.clear();
            }
        }
        relays.stopAll();
        iamListeners.closeAll();
        relayIdsByHost.clear();
    }

    /**
     * Removes the relays that Docker did not confirm removed as the account's clusters were discarded, and fails while
     * it still does not: their placements go with the account's records. {@link MskService#purgeAccount} calls this
     * once it has discarded the account's clusters.
     */
    @Override
    public void purgeAccount(String accountId) {
        List<Map.Entry<String, String>> owned = List.copyOf(notRemoved.entrySet()).stream()
                .filter(relay -> accountId.equals(AwsArnUtils.accountOrDefault(relay.getValue(), null))).toList();
        AccountPurgeable.purgeEach(owned, relay -> {
            synchronized (lock(relay.getValue())) {
                if (notRemoved.containsKey(relay.getKey())) {
                    removeRelay(relay.getValue(), relay.getKey());
                }
                if (notRemoved.containsKey(relay.getKey())) {
                    throw new IllegalStateException("Docker did not confirm MSK broker relay " + relay.getKey()
                            + " removed");
                }
            }
        });
    }

    /** Forgets every name, as the clusters go with the wipe; the teardown before it removed the relays. */
    @Override
    public void clear() {
        relayIdsByHost.clear();
    }

    /**
     * Writes down again the relays a reset could not remove, whose placements the storage wipe took, and has the
     * exit of a broker served from here on stop its relays forwarding again ({@link #brokerExited}).
     */
    @Override
    public void afterReset() {
        relays.rewritePlacements();
        tornDown = false;
    }

    private Object lock(String clusterArn) {
        return locks[Math.floorMod(clusterArn.hashCode(), LOCK_STRIPES)];
    }
}
