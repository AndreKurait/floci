package io.floci.aws.services.msk;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.PublishedPortAddress;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.msk.iam.MskIamListeners;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

@ApplicationScoped
public class RedpandaManager {

    private static final Logger LOG = Logger.getLogger(RedpandaManager.class);
    /** The service whose backend network the brokers, and what reaches them, are on ({@link BackendNetworks}). */
    public static final String SERVICE = "msk";
    static final int KAFKA_PORT = 9092;
    // Second Kafka listener: published to a host port and advertised with a host-reachable
    // address, for clients outside the Docker network.
    static final int KAFKA_HOST_LISTENER_PORT = 9093;
    /** Third Kafka listener, advertised by the name the broker is served by in its VPC ({@link MskBrokerAddresses}). */
    static final int KAFKA_VPC_LISTENER_PORT = 9094;
    /** Ends a {@code --kafka-addr} listener that answers only clients that authenticate with SASL. */
    private static final String SASL_ONLY = "|sasl";
    static final int ADMIN_PORT = 9644;
    static final String NODE_EXPORTER_SUFFIX = "-node-exporter";
    /** The {@link ContainerStorageHelper#COMPONENT_LABEL} of a node exporter, which shares its broker's identity. */
    static final String NODE_EXPORTER_COMPONENT = "node-exporter";
    static final String HOST_RELAY_SUFFIX = "-host-listener";
    /** The {@link ContainerStorageHelper#COMPONENT_LABEL} of a host listener's relay, with its broker's identity. */
    static final String HOST_RELAY_COMPONENT = "host-listener";

    // Redpanda's Admin API exposes readiness at /v1/status/ready. /ready always returns 404
    private static final String ADMIN_READY_PATH = "/v1/status/ready";
    private static final String ADMIN_SCRAM_USERS_PATH = "/v1/security/users";
    private static final String ADMIN_SCRAM_USER_PATH_TEMPLATE = "/v1/security/users/%s";
    /**
     * Keeps Redpanda's listeners other than Kafka's, none of which checks who calls, on the loopback of a broker that
     * checks its clients ({@link #takesScram}): the admin API, which makes and changes its SCRAM users, the brokers'
     * own RPC, the HTTP proxy and the schema registry. Applied at every start, so to an existing cluster's data too.
     */
    private static final List<String> UNCHECKED_LISTENERS_ON_LOOPBACK = List.of(
            "--set", "redpanda.admin=[{\"address\":\"127.0.0.1\",\"port\":" + ADMIN_PORT + "}]",
            "--rpc-addr", "127.0.0.1:33145",
            "--pandaproxy-addr", "127.0.0.1:8082",
            "--schema-registry-addr", "127.0.0.1:8081");
    /** The variable a request's body is in, for the command that sends it from inside the broker's container. */
    private static final String ADMIN_BODY_VARIABLE = "FLOCI_ADMIN_BODY";
    /** How long a listing by the broker's rpk may take before the broker is taken as unable to answer. */
    private static final int RPK_TIMEOUT_SECONDS = 15;

    /** Docker's default bridge, by the names a setting may give it: it resolves no container names. */
    private static final Set<String> DEFAULT_BRIDGE = Set.of("bridge", "default");

    /** A started broker, and the host port its host listener is published on; null when it has none. */
    private record StartedBroker(Integer hostPort, ContainerInfo info) {
    }

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final PortAllocator portAllocator;
    private final ObjectMapper objectMapper;
    private final BackendNetworks backendNetworks;
    private final MskBrokerAddresses brokerAddresses;
    private final Map<String, Closeable> logStreams = new ConcurrentHashMap<>();
    // Container mode only, keyed like logStreams: the host port the host listener is published
    // on (not recoverable from the bootstrap string, which may be the Docker-network address).
    private final Map<String, Integer> hostListenerPorts = new ConcurrentHashMap<>();
    /** The relays of host listeners Docker has not confirmed removed, by container name. */
    private final Set<String> hostRelaysNotRemoved = ConcurrentHashMap.newKeySet();
    /** The listings whose last run failed, by cluster ARN and command, each warned of once until it answers again. */
    private final Set<String> failedListings = ConcurrentHashMap.newKeySet();
    private volatile boolean dockerUnavailableLogged;

    @Inject
    public RedpandaManager(ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           ContainerLogStreamer logStreamer,
                           ContainerDetector containerDetector,
                           EmulatorConfig config,
                           RegionResolver regionResolver,
                           PortAllocator portAllocator,
                           ObjectMapper objectMapper,
                           BackendNetworks backendNetworks,
                           MskBrokerAddresses brokerAddresses) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.portAllocator = portAllocator;
        this.objectMapper = objectMapper;
        this.backendNetworks = backendNetworks;
        this.brokerAddresses = brokerAddresses;
    }

    /**
     * Attempts {@link #startContainer} and reports the broker as unavailable instead of
     * propagating the failure, when the cause is that no Docker daemon is reachable from Floci:
     * Floci running inside Docker without a mounted socket, or a stopped daemon on the host. A
     * failure raised while the daemon <em>is</em> reachable is a genuine container problem and
     * still propagates, so nothing changes for a Floci that can start Redpanda containers.
     *
     * @return {@code true} when the container started, {@code false} when no Docker daemon is
     *         reachable
     */
    public boolean tryStartContainer(MskCluster cluster) {
        try {
            startContainer(cluster);
            dockerUnavailableLogged = false;
            return true;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). MSK metadata operations "
                        + "keep working and clusters still reach ACTIVE, but they have no backing "
                        + "Kafka broker until a daemon becomes reachable.", e.getMessage());
            }
            return false;
        }
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /**
     * Whether the cluster's first start downloads the broker's image, its node exporter's when it runs one, or its
     * host listener's relay's when it has one.
     */
    public boolean needsImagePull(MskCluster cluster) {
        return lifecycleManager.needsImagePull(config.services().msk().defaultImage())
                || (relaysHostListener(cluster)
                        && lifecycleManager.needsImagePull(config.services().ec2().socatImage()))
                || (MskBrokerAddresses.runsNodeExporter(cluster)
                        && lifecycleManager.needsImagePull(config.services().msk().nodeExporterImage()));
    }

    /**
     * Downloads the images the cluster's first start needs. A node exporter image that cannot be downloaded is only
     * logged, as the cluster runs without its node exporter then.
     */
    public void pullImages(MskCluster cluster) {
        lifecycleManager.pullImage(config.services().msk().defaultImage());
        if (relaysHostListener(cluster)) {
            lifecycleManager.pullImage(config.services().ec2().socatImage());
        }
        if (!MskBrokerAddresses.runsNodeExporter(cluster)) {
            return;
        }
        try {
            lifecycleManager.pullImage(config.services().msk().nodeExporterImage());
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not download the node exporter image of MSK cluster {0}", cluster.getClusterName());
        }
    }

    public void startContainer(MskCluster cluster) {
        String image = config.services().msk().defaultImage();
        LOG.infov("Starting Redpanda container for MSK cluster: {0} using image {1}", cluster.getClusterName(), image);

        String containerName = containerName(cluster);

        // Cleanup stale containers: the broker the cluster's record names, and what this Floci created under its names.
        // A name held by anything else fails the start and is kept.
        removeHostRelaysNotRemoved();
        ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycleManager, hostRelayName(cluster), true);
        removeRecorded(cluster.getContainerId());
        ContainerStorageHelper.removeStaleContainerStrict(config, lifecycleManager, containerName, true);

        // Redpanda embeds broker addresses in Kafka protocol responses (Metadata,
        // FindCoordinator, ...) and clients reconnect directly to whatever address
        // it advertises. Without --advertise-kafka-addr, Redpanda advertises its own
        // self-perceived loopback (127.0.0.1:9092), which no client outside the
        // container can ever reach — so we must resolve and pass the externally
        // reachable address up front. The host port has to be known before the
        // container starts (the flag is a startup arg), so in native mode we
        // pre-allocate it ourselves instead of letting Docker assign one dynamically.
        //
        // One advertised address cannot serve every client, so Redpanda gets up to three listeners. A
        // Kafka client is always handed the address of the listener it connected through:
        //   internal (9092): <containerName>:9092, for the containers on the broker's network,
        //                    which resolve it through Docker's embedded DNS, or map it to the
        //                    broker's address ({@link #siblingBroker}) where names do not resolve
        //   host     (9093): published to a pre-allocated host port and advertised as
        //                    <bootstrap-hostname or localhost>:<port>, for clients on the Docker host,
        //                    Floci itself among them when it runs natively; not every cluster has one
        //                    ({@link #hasHostListener})
        //   vpc      (9094): b-1.<the cluster's DNS name>:9092, for clients of the VPC addresses
        //                    the brokers are served at ({@link MskBrokerAddresses})
        // The broker is on MSK's backend network, which no workload's container joins. With Floci
        // in a container that network is internal and carries no published port, so a relay
        // publishes the host listener then, and forwards nothing else.
        // On a cluster that takes only SCRAM clients ({@link #requiresScram}), every listener a
        // client is given asks for SASL. One that has SCRAM users keeps what could change them
        // inside its container ({@link #UNCHECKED_LISTENERS_ON_LOOPBACK}).
        boolean inContainer = containerDetector.isRunningInContainer();
        String network = backendNetworks.network(SERVICE, dockerNetwork());
        StartedBroker started = hasHostListener(cluster)
                ? startWithHostListener(cluster, image, containerName, network)
                : new StartedBroker(null, lifecycleManager.createAndStart(
                        brokerSpec(cluster, image, containerName, network, false, null)));
        Integer kafkaHostPort = started.hostPort();
        ContainerInfo info = started.info();
        cluster.setContainerId(info.containerId());
        cluster.setBootstrapBrokersSaslIam(null);

        if (kafkaHostPort == null) {
            // Its brokers' names in their VPC are all a client is given, once they are served
            // there ({@link #reportInVpc}).
            cluster.setBootstrapBrokers(null);
        } else if (inContainer) {
            String hostListenerAddr = hostListenerHostname() + ":" + kafkaHostPort;
            hostListenerPorts.put(clusterIdentityKey(cluster), kafkaHostPort);
            // On MSK's own network the internal listener is out of every client's reach, so
            // GetBootstrapBrokers reports the host listener, and the brokers' names in their VPC
            // once they are served there ({@link #reportInVpc}). On a network the operator pinned
            // the backends to, it reports the internal listener by the name the broker advertises
            // for it, a hostname as on AWS: a client that bootstrapped from the container IP would
            // be handed that name by the first Metadata response anyway. When the host listener
            // was asked for explicitly, both listeners are listed: a client connects through
            // whichever entry it can reach, and the broker then advertises that listener's
            // address. The container name fails fast on the host, where it does not resolve,
            // while an unroutable IP would wait for a connect timeout. It goes first for callers
            // that read only the first entry.
            if (onOwnNetwork()) {
                cluster.setBootstrapBrokers(hostListenerAddr);
            } else {
                String internalListenerAddr = containerName + ":" + KAFKA_PORT;
                cluster.setBootstrapBrokers(explicitBootstrapHostname().isPresent()
                        ? internalListenerAddr + "," + hostListenerAddr
                        : internalListenerAddr);
            }
            LOG.infov("Redpanda host listener for MSK cluster {0} published at {1}",
                    cluster.getClusterName(), hostListenerAddr);
        } else {
            EndpointInfo hostListener = info.getEndpoint(KAFKA_HOST_LISTENER_PORT);
            cluster.setBootstrapBrokers(hostListener.host() + ":" + hostListener.port());
        }
        LOG.infov("Redpanda container {0} started. Bootstrap: {1}", info.containerId(), cluster.getBootstrapBrokers());

        // Attach log streaming (new feature)
        String shortId = info.containerId().length() >= 8
                ? info.containerId().substring(0, 8)
                : info.containerId();
        String logGroup = "/aws/msk/cluster/" + cluster.getClusterName();
        String logStream = logStreamer.generateLogStreamName(shortId);
        String region = regionResolver.regionOf(cluster.getClusterArn());

        String account = AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getDefaultAccountId());
        Closeable logHandle = logStreamer.attachPolledForAccount(
                account, info.containerId(), logGroup, logStream, region, "msk:" + cluster.getClusterName());
        if (logHandle != null) {
            logStreams.put(clusterIdentityKey(cluster), logHandle);
        }
    }

    /** The network the operator named for the brokers, {@code floci.services.msk.docker-network}. */
    private Optional<String> dockerNetwork() {
        return config.services().msk().dockerNetwork();
    }

    /** Whether the brokers are on MSK's own backend network, rather than one the operator pinned them to. */
    private boolean onOwnNetwork() {
        return backendNetworks.pinnedNetwork(dockerNetwork()).isEmpty();
    }

    /**
     * Whether the cluster's broker has a listener for clients on the Docker host. One published there answers every
     * container that reaches the host, whatever its account or VPC, so with Floci in a container a cluster whose
     * brokers are served in their VPC has it only when it is asked for, by the hostname it advertises: as on AWS, its
     * brokers are reached from their VPC. Natively it always has one, on loopback while Floci itself is, and on a
     * network the operator chose the broker keeps every listener it had there.
     */
    private boolean hasHostListener(MskCluster cluster) {
        return !containerDetector.isRunningInContainer() || !onOwnNetwork()
                || explicitBootstrapHostname().isPresent() || !brokerAddresses.inVpc(cluster);
    }

    /**
     * Whether a relay publishes the cluster's host listener: when it has one and Floci's container joins the brokers'
     * network, which is internal then. Everywhere else the broker publishes the port itself.
     */
    private boolean relaysHostListener(MskCluster cluster) {
        return hasHostListener(cluster) && backendNetworks.joinsBackendNetwork(dockerNetwork());
    }

    /** The network the brokers are on, by name, whether or not it is made yet. */
    private String brokerNetwork() {
        return backendNetworks.pinnedNetwork(dockerNetwork())
                .orElseGet(() -> backendNetworks.networkName(SERVICE));
    }

    /**
     * Starts a broker whose host listener is published. allocate() cannot see a non-Docker process holding a host port
     * when Floci runs in a container, so Docker can still refuse the port it picked. allocateAndStart then moves on to
     * the next port in the range, and releases the port when anything else fails before the container starts, volume
     * setup included. Once it returns, the running container holds the port until stopContainer releases it.
     */
    private StartedBroker startWithHostListener(MskCluster cluster, String image, String containerName,
                                                String network) {
        String publishingNetwork = relaysHostListener(cluster) ? backendNetworks.publishingNetwork(SERVICE) : null;
        return portAllocator.allocateAndStart(
                config.services().msk().kafkaHostPortBase(),
                config.services().msk().kafkaHostPortMax(),
                port -> startOnHostPort(cluster, network, publishingNetwork, port,
                        brokerSpec(cluster, image, containerName, network, publishingNetwork == null, port)));
    }

    /**
     * Starts the broker for one candidate host port. Its host listener's relay, when it has one, starts first: it holds
     * the port, so a port Docker refuses is found before the broker runs, and {@link PortAllocator#allocateAndStart}
     * moves on to the next. A try that fails removes its relay ({@link #removeHostRelay}), also one whose own start
     * failed, as Docker may run it all the same.
     */
    private StartedBroker startOnHostPort(MskCluster cluster, String network, String publishingNetwork,
                                          int kafkaHostPort, ContainerSpec broker) {
        if (publishingNetwork == null) {
            return new StartedBroker(kafkaHostPort, lifecycleManager.createAndStart(broker));
        }
        ContainerSpec relay = hostRelaySpec(cluster, network, publishingNetwork, kafkaHostPort);
        try {
            lifecycleManager.createAndStart(relay);
            return new StartedBroker(kafkaHostPort, lifecycleManager.createAndStart(broker));
        } catch (RuntimeException e) {
            removeHostRelay(hostRelayName(cluster));
            throw e;
        }
    }

    /**
     * Removes the relay of a host listener. One Docker does not confirm removed is stopped, so that it listens on the
     * Docker host no longer, and removed as the next broker starts, its cluster is deleted or Floci stops. A container
     * under the relay's name that this Floci did not create is left alone.
     */
    private void removeHostRelay(String relay) {
        String relayId = null;
        try {
            relayId = ContainerStorageHelper.ownExactNameContainerId(config, lifecycleManager, relay).orElse(null);
            if (relayId != null) {
                lifecycleManager.removeIfExistsStrict(relayId);
            }
            hostRelaysNotRemoved.remove(relay);
        } catch (RuntimeException e) {
            hostRelaysNotRemoved.add(relay);
            boolean stopped = relayId != null && lifecycleManager.stop(relayId, 0);
            LOG.errorv(e, "MSK host listener relay {0} stays until Docker confirms it removed; stopped: {1}", relay,
                    stopped);
        }
    }

    /** Removes a container the cluster's record names, unless it is another Floci's, or fails while it may be there. */
    private void removeRecorded(String containerId) {
        ContainerStorageHelper.recordedContainerId(config, lifecycleManager, containerId, SERVICE)
                .ifPresent(lifecycleManager::removeIfExistsStrict);
    }

    /** Tries again to remove every host listener's relay Docker did not confirm removed. */
    void removeHostRelaysNotRemoved() {
        hostRelaysNotRemoved.forEach(this::removeHostRelay);
    }

    /**
     * The relay that publishes the broker's host listener: it forwards {@value #KAFKA_HOST_LISTENER_PORT} to the same
     * port of the broker, by its container's name, and nothing else. It is on the broker's network, where it reaches
     * the broker, and on MSK's publishing network, whose published port Docker carries, and routes nothing between.
     */
    private ContainerSpec hostRelaySpec(MskCluster cluster, String network, String publishingNetwork,
                                        int kafkaHostPort) {
        return containerBuilder.newContainer(config.services().ec2().socatImage())
                .withName(hostRelayName(cluster))
                .withNetworkMode(publishingNetwork)
                .withJoinedNetwork(network)
                .withNetworkSysctl("net.ipv4.ip_forward", "0")
                .withEntrypoint(List.of("socat"))
                .withCmd(List.of(SocatTcpRelay.listen(KAFKA_HOST_LISTENER_PORT),
                        SocatTcpRelay.connect(containerName(cluster), KAFKA_HOST_LISTENER_PORT)))
                .withPortBinding(KAFKA_HOST_LISTENER_PORT, kafkaHostPort)
                .withLabels(identityLabels(cluster))
                .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, HOST_RELAY_COMPONENT))
                .withLabels(BackendNetworks.publisherLabels(SERVICE))
                .withLogRotation()
                .build();
    }

    private Map<String, String> identityLabels(MskCluster cluster) {
        return ContainerStorageHelper.ownedIdentityLabels(config, SERVICE, cluster.getClusterName(),
                AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getAccountId()),
                regionResolver.regionOf(cluster.getClusterArn()));
    }

    /**
     * Adds the names the brokers are served by in their VPC ({@link MskBrokerAddresses#bootstrap}) to the cluster's
     * bootstrap brokers. A client connects through whichever entry it can reach. The names are first, as a client in
     * the VPC gets them from AWS, except where an address that reached the cluster before is, for callers that read
     * only the first entry. With Floci in a container the host listener is listed after them when the broker has one
     * ({@link #hasHostListener}). The names IAM clients connect to ({@link MskBrokerAddresses#iamBootstrap}) are
     * reported on their own.
     */
    public void reportInVpc(MskCluster cluster, List<String> names, List<String> iamNames) {
        if (!iamNames.isEmpty()) {
            cluster.setBootstrapBrokersSaslIam(String.join(",", iamNames));
            LOG.infov("MSK cluster {0} is served to IAM clients in its VPC. Bootstrap: {1}",
                    cluster.getClusterName(), cluster.getBootstrapBrokersSaslIam());
        }
        if (names.isEmpty()) {
            return;
        }
        String inVpc = String.join(",", names);
        String reported = cluster.getBootstrapBrokers();
        if (!containerDetector.isRunningInContainer() || !onOwnNetwork()) {
            cluster.setBootstrapBrokers(reported + "," + inVpc);
        } else {
            cluster.setBootstrapBrokers(reported == null ? inVpc : inVpc + "," + reported);
        }
        LOG.infov("MSK cluster {0} is served in its VPC. Bootstrap: {1}", cluster.getClusterName(),
                cluster.getBootstrapBrokers());
    }

    /**
     * Whether the cluster's broker was started and no client has an address of it: it has no host listener
     * ({@link #hasHostListener}), and none of the brokers' names in their VPC was reported ({@link #reportInVpc}).
     */
    public boolean isOutOfReach(MskCluster cluster) {
        return cluster.getContainerId() != null && !hasAddress(cluster);
    }

    private static boolean hasAddress(MskCluster cluster) {
        return cluster.getBootstrapBrokers() != null || cluster.getBootstrapBrokersSaslIam() != null;
    }

    /** Whether the cluster turns SASL/SCRAM on, so its broker has users whose credentials it checks. */
    static boolean takesScram(MskCluster cluster) {
        ClientAuthentication authentication = cluster.getClientAuthentication();
        return authentication != null && authentication.getSasl() != null
                && authentication.getSasl().getScram() != null
                && Boolean.TRUE.equals(authentication.getSasl().getScram().getEnabled());
    }

    /**
     * Whether the cluster's clients must authenticate with SASL/SCRAM: it turns SCRAM on and does not turn
     * unauthenticated access on. AWS has the two together only on a cluster that asks for both, so an
     * {@code unauthenticated} left unset is off.
     */
    static boolean requiresScram(MskCluster cluster) {
        return takesScram(cluster) && !takesUnauthenticated(cluster);
    }

    /**
     * Whether the broker's own listeners can check none of the cluster's clients: it turns IAM authentication on, and
     * neither SASL/SCRAM nor unauthenticated access. Floci checks IAM clients itself, in the cluster's VPC.
     */
    static boolean requiresIam(MskCluster cluster) {
        return takesIam(cluster) && !takesScram(cluster) && !takesUnauthenticated(cluster);
    }

    private static boolean takesUnauthenticated(MskCluster cluster) {
        ClientAuthentication authentication = cluster.getClientAuthentication();
        return authentication != null && authentication.getUnauthenticated() != null
                && Boolean.TRUE.equals(authentication.getUnauthenticated().getEnabled());
    }

    /** Whether the cluster turns IAM authentication on, which AWS allows beside SASL/SCRAM. */
    static boolean takesIam(MskCluster cluster) {
        ClientAuthentication authentication = cluster.getClientAuthentication();
        return authentication != null && authentication.getSasl() != null
                && authentication.getSasl().getIam() != null
                && Boolean.TRUE.equals(authentication.getSasl().getIam().getEnabled());
    }

    /**
     * The cluster's internal listener, which a container on the brokers' network, such as its Kafka REST bridge,
     * bootstraps from; empty while the cluster has no broker container, as in mock mode.
     *
     * @throws IllegalStateException when that listener asks for credentials, which the bridge has none of: the cluster
     *                               takes only SCRAM clients, on a network the operator pinned the brokers to
     */
    public Optional<String> internalBootstrap(MskCluster cluster) {
        if (cluster.getContainerId() == null) {
            return Optional.empty();
        }
        if (internalListenerRequiresScram(cluster)) {
            throw new IllegalStateException("MSK cluster " + cluster.getClusterName() + " takes only SASL/SCRAM "
                    + "clients, and its broker is on Docker network " + brokerNetwork() + ", where Floci's Kafka REST "
                    + "bridge cannot reach it without credentials. To read the cluster from a pipe or a streaming "
                    + "view, leave its broker on MSK's own network: unset floci.services.msk.docker-network, and turn "
                    + "off floci.docker.backends-on-docker-network.");
        }
        return Optional.of(containerName(cluster) + ":" + KAFKA_PORT);
    }

    /**
     * Whether the internal listener asks for SASL as the others do: only where workloads' containers reach it, on a
     * network the operator pinned the brokers to. On MSK's own network only Floci's containers do.
     */
    private boolean internalListenerRequiresScram(MskCluster cluster) {
        return requiresScram(cluster) && !onOwnNetwork();
    }

    /**
     * Builds the broker's container spec for one candidate host port. The port is part of the
     * Redpanda startup args, so the spec is rebuilt for each port {@link PortAllocator#allocateAndStart}
     * tries; null for a broker without a host listener.
     */
    private ContainerSpec brokerSpec(MskCluster cluster, String image, String containerName, String network,
                                     boolean publishesHostListener, Integer kafkaHostPort) {
        boolean inContainer = containerDetector.isRunningInContainer();
        String forClients = requiresScram(cluster) ? SASL_ONLY : "";
        String forFloci = internalListenerRequiresScram(cluster) ? SASL_ONLY : "";
        String hostListener = "";
        String advertisedHostListener = "";
        if (kafkaHostPort != null) {
            hostListener = ",host://0.0.0.0:" + KAFKA_HOST_LISTENER_PORT + forClients;
            // A natively running Floci dials the host listener where the port is published, so it
            // advertises that address and not a configured bootstrap hostname.
            advertisedHostListener = ",host://" + (inContainer ? hostListenerHostname() : publishedHostname())
                    + ":" + kafkaHostPort;
        }

        // Build command
        List<String> cmd = new ArrayList<>(List.of(
                "redpanda", "start", "--overprovisioned", "--smp", "1",
                "--memory", "512M", "--reserve-memory", "0M",
                "--kafka-addr",
                "internal://0.0.0.0:" + KAFKA_PORT + forFloci + hostListener
                        + ",vpc://0.0.0.0:" + KAFKA_VPC_LISTENER_PORT + forClients,
                "--advertise-kafka-addr",
                "internal://" + containerName + ":" + KAFKA_PORT + advertisedHostListener
                        + ",vpc://" + MskBrokerAddresses.brokerHost(cluster, 1) + ":" + KAFKA_PORT));
        if (takesScram(cluster)) {
            cmd.addAll(UNCHECKED_LISTENERS_ON_LOOPBACK);
        }

        // Build container spec. The internal and VPC listeners stay on the Docker network and only
        // the host listener is published. The broker resolves the name it advertises itself, which
        // the default bridge's DNS does not, so a client in its container (rpk) follows the
        // metadata it answers.
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withExtraHost(containerName, "127.0.0.1")
                .withNetworkMode(network)
                .withLogRotation()
                .withPushedLogs()
                .withLabels(identityLabels(cluster))
                .withLabels(BackendNetworks.memberLabels(SERVICE));

        specBuilder.withExposedPort(KAFKA_PORT).withExposedPort(KAFKA_VPC_LISTENER_PORT);
        if (publishesHostListener) {
            specBuilder.withPortBinding(KAFKA_HOST_LISTENER_PORT, kafkaHostPort);
        } else if (kafkaHostPort != null) {
            specBuilder.withExposedPort(KAFKA_HOST_LISTENER_PORT);
        }
        // The admin API asks for no credentials and only Floci uses it, from inside the container
        // of a broker that has SCRAM users ({@link #execAdminRequest}).
        if (!takesScram(cluster)) {
            if (inContainer) {
                specBuilder.withExposedPort(ADMIN_PORT);
            } else if (lifecycleManager.loopbackPortsOutOfReach()) {
                specBuilder.withDynamicPort(ADMIN_PORT);
            } else {
                specBuilder.withLoopbackPortBinding(ADMIN_PORT, 0);
            }
        }

        // Handle persistence mounting
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.applyOwnedNamedVolume(specBuilder, lifecycleManager,
                    resolveVolumeName(cluster), "/var/lib/redpanda/data");
        } else {
            // Legacy host-path mode: host-persistent-path is an absolute path
            String hostDataPath = legacyCompatibleHostPath(cluster).toAbsolutePath().toString();
            ContainerStorageHelper.ensureHostDir(containerDetector, hostDataPath);
            specBuilder.withBind(hostDataPath, "/var/lib/redpanda/data");
        }

        specBuilder.withCmd(cmd);
        return specBuilder.build();
    }

    public boolean isReady(MskCluster cluster) {
        if (!hasAddress(cluster)) {
            return false;
        }

        try {
            if (takesScram(cluster)) {
                return execAdminRequest(cluster, ADMIN_READY_PATH, "GET", null, 1).status() == 200;
            }
            String adminUrl = adminBaseUrl(cluster) + ADMIN_READY_PATH;
            HttpURLConnection conn = (HttpURLConnection) URI.create(adminUrl).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(1000);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /** Whether the cluster's broker was started and is gone or stopped; false when Docker does not answer. */
    public boolean hasBrokerExited(MskCluster cluster) {
        return cluster.getContainerId() != null
                && lifecycleManager.probeContainer(cluster.getContainerId()) == ContainerLiveness.NOT_RUNNING;
    }

    /**
     * Starts the cluster's node exporter in its broker's network namespace, where it answers on
     * {@value MskBrokerAddresses#NODE_EXPORTER_PORT} at the broker's address, as MSK's open monitoring serves it on
     * each broker; the ID of its container.
     */
    public String startNodeExporter(MskCluster cluster) {
        String name = containerName(cluster) + NODE_EXPORTER_SUFFIX;
        removeRecorded(cluster.getNodeExporterContainerId());
        ContainerStorageHelper.removeStaleContainerStrict(config, lifecycleManager, name, true);
        Map<String, String> labels = new HashMap<>(identityLabels(cluster));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, NODE_EXPORTER_COMPONENT);
        ContainerSpec spec = containerBuilder.newContainer(config.services().msk().nodeExporterImage())
                .withName(name)
                .withLabels(labels)
                .withNetworkMode("container:" + cluster.getContainerId())
                .withCmd(List.of("--web.listen-address=:" + MskBrokerAddresses.NODE_EXPORTER_PORT))
                .withLogRotation()
                .build();
        String containerId = lifecycleManager.createAndStart(spec).containerId();
        LOG.infov("Node exporter {0} of MSK cluster {1} started on port {2}", containerId, cluster.getClusterName(),
                String.valueOf(MskBrokerAddresses.NODE_EXPORTER_PORT));
        return containerId;
    }

    /**
     * Calls {@code onExit} with the cluster and the id of its broker container, the one it names now, once that
     * container exits, as Docker reports it ({@link ContainerExitWatcher}); a removal by Floci is an exit too.
     */
    public void onBrokerExit(MskCluster cluster, BiConsumer<MskCluster, String> onExit) {
        String containerId = cluster.getContainerId();
        if (containerId == null) {
            return;
        }
        ContainerExitWatcher.watch(lifecycleManager.getDockerClient(), lifecycleManager.getStreamingDockerClient(),
                containerId, status -> onExit.accept(cluster, containerId));
    }

    /**
     * Removes the cluster's containers: the relay that publishes its broker first, so nothing is forwarded to a broker
     * that is going, then its node exporter, then its broker. Another Floci's, which a copied record names, stay.
     */
    public void stopContainer(MskCluster cluster) {
        // By name, whether or not this cluster has one: finding out asks Docker about Floci's own container, which must
        // not keep the broker from being removed. A cluster whose broker did not start may have left one too.
        String hostRelay = hostRelayName(cluster);
        if (hostRelaysNotRemoved.contains(hostRelay)
                || (cluster.getContainerId() != null && containerDetector.isRunningInContainer())) {
            removeHostRelay(hostRelay);
        }
        if (cluster.getNodeExporterContainerId() != null) {
            // It lives in the broker's network namespace, so it goes first.
            ContainerStorageHelper.stopAndRemoveRecorded(config, lifecycleManager,
                    cluster.getNodeExporterContainerId(), SERVICE, null);
            cluster.setNodeExporterContainerId(null);
        }
        // A broker started again lists anew, and is warned of anew if it cannot.
        failedListings.removeIf(listing -> listing.startsWith(cluster.getClusterArn() + " "));
        if (cluster.getContainerId() == null) {
            return;
        }

        // Close log stream
        Closeable logHandle = logStreams.remove(clusterIdentityKey(cluster));

        if (ContainerStorageHelper.stopAndRemoveRecorded(config, lifecycleManager, cluster.getContainerId(), SERVICE,
                logHandle)) {
            LOG.infov("Redpanda container {0} stopped and removed", cluster.getContainerId());
        }

        releaseKafkaHostPort(cluster);
    }

    /** As {@link #stopContainer}, and fails while Docker does not confirm the broker removed. */
    public void requireStopped(MskCluster cluster) {
        stopContainer(cluster);
        if (cluster.getContainerId() != null) {
            removeRecorded(cluster.getContainerId());
            ContainerStorageHelper.ownContainerIds(config, lifecycleManager, containerName(cluster))
                    .forEach(lifecycleManager::removeIfExistsStrict);
        }
    }

    /**
     * As {@link #stopContainer} and {@link #removeClusterStorage}, for a cluster whose record is about to go with its
     * closed account: fails while Docker does not confirm its containers gone, or keeps its volume.
     */
    void purge(MskCluster cluster) {
        List<String> containers = Stream.of(cluster.getNodeExporterContainerId(), cluster.getContainerId())
                .filter(Objects::nonNull).toList();
        stopContainer(cluster);
        // Each is gone already unless Docker failed above.
        containers.forEach(container ->
                ContainerStorageHelper.recordedContainerId(config, lifecycleManager, container, SERVICE)
                        .ifPresent(own -> lifecycleManager.stopAndRemoveStrict(own, null)));
        String hostRelay = hostRelayName(cluster);
        if (hostRelaysNotRemoved.contains(hostRelay)) {
            throw new IllegalStateException("Docker did not confirm MSK host listener relay " + hostRelay + " removed");
        }
        ContainerStorageHelper.removeOwnedNamedVolumeStrict(config, lifecycleManager, resolveVolumeName(cluster));
    }

    /**
     * The admin base URL of a broker without SCRAM users, resolved from the persisted container id the same way
     * container start resolves endpoints: the bound host port in native mode, the container's
     * reachable address in container mode. Nothing is kept in memory, so it still works for a
     * cluster left in CREATING by a Floci process that was killed and restarted, and an IP is
     * used rather than the container name, which Docker's default bridge network does not resolve.
     *
     * <p>The network startContainer put the broker on is preferred: a broker that publishes the
     * host listener can be on the default bridge as well, and the bridge address is not one Floci
     * in a container can reach.
     */
    String adminBaseUrl(MskCluster cluster) {
        EndpointInfo admin = lifecycleManager.resolveEndpoint(cluster.getContainerId(), ADMIN_PORT, brokerNetwork());
        return "http://" + admin.host() + ":" + admin.port();
    }

    /**
     * How a container on the brokers' network reaches the cluster's broker: its internal listener, by the name the
     * broker advertises for it, and the broker's address on that network, which a container on a network that resolves
     * no container names, as Docker's default bridge, maps that name to. Empty while no broker runs: none was started,
     * its container is gone, or it is stopped and so has no address. Throws when Docker does not answer.
     */
    public Optional<SiblingBroker> siblingBroker(MskCluster cluster) {
        if (cluster.getContainerId() == null) {
            return Optional.empty();
        }
        String address;
        try {
            address = lifecycleManager.resolveContainerNetworkIp(cluster.getContainerId(), brokerNetwork());
        } catch (NotFoundException expected) {
            // Its container was removed, as by a Docker reset: no broker runs until the cluster starts one again.
            return Optional.empty();
        }
        if (address == null || address.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new SiblingBroker(containerName(cluster), KAFKA_PORT, address,
                !DEFAULT_BRIDGE.contains(brokerNetwork())));
    }

    /**
     * Where Floci itself reaches the cluster's broker on a listener that asks for no credentials, to pass on what the
     * cluster's IAM clients send once it has checked them. In a container that is the internal listener, as for any
     * container on the brokers' network. Natively it is the host listener, or, where that one asks for SASL/SCRAM, the
     * internal one at the container's address. Empty for a cluster with IAM authentication off, and where every
     * listener in reach asks for SASL/SCRAM: such a cluster's IAM clients are not served.
     */
    public Optional<MskIamListeners.Broker> brokerForIam(MskCluster cluster, SiblingBroker sibling) {
        if (!takesIam(cluster)) {
            return Optional.empty();
        }
        if (internalListenerRequiresScram(cluster)) {
            LOG.warnv("MSK cluster {0} takes no IAM clients: its broker is on Docker network {1}, where every "
                    + "listener asks for SASL/SCRAM", cluster.getClusterName(), brokerNetwork());
            return Optional.empty();
        }
        if (containerDetector.isRunningInContainer()) {
            return Optional.of(new MskIamListeners.Broker(sibling.relayTarget(), sibling.port()));
        }
        if (requiresScram(cluster)) {
            return Optional.of(new MskIamListeners.Broker(sibling.address(), sibling.port()));
        }
        String hostListener = cluster.getBootstrapBrokers().split(",", 2)[0];
        int port = hostListener.lastIndexOf(':');
        return Optional.of(new MskIamListeners.Broker(hostListener.substring(0, port),
                Integer.parseInt(hostListener.substring(port + 1))));
    }

    /**
     * The names of the cluster's topics, its internal ones too, as the broker's rpk lists them
     * ({@code rpk topic list --internal --format json}): those a client's metadata request is told of. Empty while no
     * broker runs or it cannot answer, as while it starts.
     */
    public Optional<List<String>> listTopics(MskCluster cluster) {
        return rpkNames(cluster, "name", "rpk", "topic", "list", "--internal", "--format", "json");
    }

    /**
     * The IDs of the cluster's groups, as the broker's rpk lists them ({@code rpk group list --format json}, which rpk
     * takes from Redpanda v26.2.1). Empty while no broker runs or it cannot answer, as while it starts.
     */
    public Optional<List<String>> listGroups(MskCluster cluster) {
        return rpkNames(cluster, "group", "rpk", "group", "list", "--format", "json");
    }

    /**
     * The {@code field} of each entry the broker's rpk lists as JSON with {@code cmd}; empty when it cannot. A broker
     * that runs and fails to list is warned of once, with what rpk said, until it lists again: what reads the listing
     * decides nothing anew meanwhile, and an image whose rpk takes no {@code --format} would never list.
     */
    private Optional<List<String>> rpkNames(MskCluster cluster, String field, String... cmd) {
        if (cluster.getContainerId() == null) {
            return Optional.empty();
        }
        ContainerExec.Result result;
        try {
            result = ContainerExec.run(lifecycleManager.getDockerClient(), cluster.getContainerId(), cmd,
                    RPK_TIMEOUT_SECONDS);
        } catch (NotFoundException expected) {
            // Its container was removed, as by a Docker reset: no broker answers until the cluster starts one again.
            return Optional.empty();
        }
        String listing = cluster.getClusterArn() + " " + String.join(" ", cmd);
        Optional<List<String>> names = result.timedOut() || result.exitCode() != 0 ? Optional.empty()
                : names(objectMapper, result.stdout(), field);
        if (names.isPresent()) {
            failedListings.remove(listing);
        } else if (failedListings.add(listing)) {
            LOG.warnv("The broker of MSK cluster {0} did not list with {1}{2}: {3}", cluster.getClusterName(),
                    String.join(" ", cmd), result.timedOut() ? " in time" : "", result.summary());
        } else {
            LOG.debugv("The broker of MSK cluster {0} still does not list with {1}", cluster.getClusterName(),
                    String.join(" ", cmd));
        }
        return names;
    }

    /**
     * The {@code field} of each entry of {@code listed}, the JSON list rpk prints with {@code --format json}
     * ({@code [{"name":"orders","partitions":3,"replicas":1}]}); empty when it is no JSON list or an entry has no
     * {@code field} text, as a listing missing an entry would leave what it names undecided.
     */
    static Optional<List<String>> names(ObjectMapper objectMapper, String listed, String field) {
        JsonNode entries;
        try {
            entries = objectMapper.readTree(listed);
        } catch (JacksonException expected) {
            // rpk printed an error, not the list: the caller logs it and reads nothing until the broker answers.
            return Optional.empty();
        }
        if (entries == null || !entries.isArray()) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        for (JsonNode entry : entries) {
            if (!entry.path(field).isString()) {
                return Optional.empty();
            }
            names.add(entry.path(field).stringValue(null));
        }
        return Optional.of(List.copyOf(names));
    }

    /**
     * A broker's internal listener, {@code name:port}, and the address the name stands for on the brokers' network.
     *
     * @param resolvable whether the containers on that network resolve the name
     */
    public record SiblingBroker(String name, int port, String address, boolean resolvable) {

        /** One whose network resolves no container names. */
        public SiblingBroker(String name, int port, String address) {
            this(name, port, address, false);
        }

        public String bootstrap() {
            return name + ":" + port;
        }

        /**
         * What a relay forwards to: the name where it resolves, which stays this broker's, as Docker may give its
         * address to another cluster's broker once this one is gone.
         */
        public String relayTarget() {
            return resolvable ? name : address;
        }
    }

    private String containerName(MskCluster cluster) {
        return ContainerStorageHelper.resourceName(config, "msk", cluster.getVolumeId(), cluster.getClusterName());
    }

    private String hostRelayName(MskCluster cluster) {
        return containerName(cluster) + HOST_RELAY_SUFFIX;
    }

    private void releaseKafkaHostPort(MskCluster cluster) {
        if (containerDetector.isRunningInContainer()) {
            Integer hostPort = hostListenerPorts.remove(clusterIdentityKey(cluster));
            if (hostPort != null) {
                portAllocator.release(hostPort);
            }
            return;
        }
        String bootstrap = cluster.getBootstrapBrokers();
        if (bootstrap == null) {
            return;
        }
        // The host listener is the first entry; the brokers' names in their VPC may follow it.
        String hostListener = bootstrap.split(",", 2)[0];
        int separatorIndex = hostListener.lastIndexOf(':');
        if (separatorIndex < 0) {
            return;
        }
        try {
            portAllocator.release(Integer.parseInt(hostListener.substring(separatorIndex + 1)));
        } catch (NumberFormatException e) {
            // bootstrap string not in host:port form - nothing to release
        }
    }

    public void removeClusterStorage(MskCluster cluster) {
        ContainerStorageHelper.removeOwnedNamedVolume(config, lifecycleManager, resolveVolumeName(cluster));
    }

    /**
     * The hostname the host listener advertises: the configured bootstrap hostname, else
     * {@link #publishedHostname()}.
     */
    private String hostListenerHostname() {
        return explicitBootstrapHostname().orElseGet(this::publishedHostname);
    }

    /**
     * Where the published Kafka port answers on the Docker host: {@code localhost}, or the one address Floci
     * publishes container ports on when that is all it binds. A client is sent to the advertised address after
     * bootstrapping, so it has to be one the port answers on.
     */
    private String publishedHostname() {
        return PublishedPortAddress.specificHost(lifecycleManager.defaultPublishedHostIp()).orElse("localhost");
    }

    /** The configured bootstrap hostname, treating a blank value as unset. */
    private Optional<String> explicitBootstrapHostname() {
        return config.services().msk().bootstrapHostname().filter(h -> !h.isBlank());
    }

    private String clusterIdentityKey(MskCluster cluster) {
        return cluster.getClusterArn() != null ? cluster.getClusterArn() : cluster.getClusterName();
    }

    private String clusterStorageId(MskCluster cluster) {
        String account = AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getDefaultAccountId());
        String region = regionResolver.regionOf(cluster.getClusterArn());
        return ContainerStorageHelper.dockerName(config,
                "msk-" + account + "-" + region + "-" + cluster.getClusterName());
    }

    private Path legacyCompatibleHostPath(MskCluster cluster) {
        Path scopedPath = ContainerStorageHelper.hostResourcePath(config, "msk", clusterStorageId(cluster));
        Path legacyPath = ContainerStorageHelper.hostResourcePath(config, "msk", cluster.getClusterName());
        return cluster.getResourceRegion() == null && Files.exists(legacyPath)
                ? legacyPath
                : scopedPath;
    }

    /**
     * The cluster's Docker volume name, backfilled once for records written before the field existed:
     * those predate the {@code floci-aws-} migration, so their data is in the legacy-named volume
     * and must keep resolving there. Never use the live helper here, which would strand that data
     * under a freshly created volume.
     */
    private String resolveVolumeName(MskCluster cluster) {
        if (cluster.getDockerVolumeName() == null || cluster.getDockerVolumeName().isBlank()) {
            cluster.setDockerVolumeName(ContainerStorageHelper.legacyResourceName(
                    config, "msk", cluster.getVolumeId(), cluster.getClusterName()));
        }
        return cluster.getDockerVolumeName();
    }

    public void createUser(MskCluster cluster, String username, String password) {
        byte[] payload;
        try {
            // Amazon MSK supports only SCRAM-SHA-512 for SCRAM authentication
            payload = objectMapper.writeValueAsBytes(Map.of(
                "username", username, "password", password, "algorithm", "SCRAM-SHA-512"));
        } catch (JacksonException e) {
            throw new AwsException("InternalServerErrorException", "Failed to serialize SCRAM credentials.", 500);
        }
        String encodedUsername = URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20");
        AdminResponse response = listUsers(cluster).contains(username)
            ? sendAdminRequest(cluster, ADMIN_SCRAM_USER_PATH_TEMPLATE.formatted(encodedUsername), "PUT", payload)
            : sendAdminRequest(cluster, ADMIN_SCRAM_USERS_PATH, "POST", payload);
        
        int status = response.status();
        if (status < 200 || status >= 300) {
            throw new AwsException("InternalServerErrorException",
                "Kafka user creation failed with HTTP status " + status + ".", 500);
        }
    }

    public void deleteUser(MskCluster cluster, String username) {
        String encodedUsername = URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20");
        AdminResponse response = sendAdminRequest(cluster, ADMIN_SCRAM_USER_PATH_TEMPLATE.formatted(encodedUsername), "DELETE", null);
        int status = response.status();
        if (status != 404 && (status < 200 || status >= 300)) {
            throw new AwsException("InternalServerErrorException",
                "Kafka user deletion failed with HTTP status " + status + ".", 500);
        }
    }

    public Set<String> listUsers(MskCluster cluster) {
        AdminResponse response = sendAdminRequest(cluster, ADMIN_SCRAM_USERS_PATH, "GET", null);
        if (response.status() != 200) {
            throw new AwsException("InternalServerErrorException", "Unable to list Kafka SCRAM users.", 500);
        }
        JsonNode users;
        try {
            users = objectMapper.readTree(response.body());
        } catch (JacksonException e) {
            throw new AwsException("InternalServerErrorException", "Invalid Kafka user list response.", 500);
        }
        if (users == null || !users.isArray()) {
            throw new AwsException("InternalServerErrorException", "Invalid Kafka user list response.", 500);
        }
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode user : users) {
            if (user.isString()) {
                result.add(user.stringValue(null));
            }
        }
        return result;
    }

    private record AdminResponse(int status, byte[] body) {
    }

    AdminResponse sendAdminRequest(MskCluster cluster, String path, String method, byte[] payload) {
        if (cluster.getContainerId() == null || !hasAddress(cluster)) {
            throw new AwsException("ServiceUnavailableException", "Cluster has no backing Kafka broker.", 503);
        }
        if (takesScram(cluster)) {
            return execAdminRequest(cluster, path, method, payload, 5);
        }
        String adminUrl;
        try {
            adminUrl = adminBaseUrl(cluster);
        } catch (RuntimeException e) {
            LOG.warnv("Failed to resolve the admin endpoint of container {0} for MSK cluster {1}: {2}",
                    cluster.getContainerId(), cluster.getClusterName(), e.getMessage());
            throw new AwsException("ServiceUnavailableException", "Cluster has no backing Kafka broker.", 503);
        }
        String url = path.startsWith("/") ? adminUrl + path : adminUrl + "/" + path;
        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
            try {
                connection.setRequestMethod(method);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                if (payload != null) {
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream output = connection.getOutputStream()) {
                        output.write(payload);
                    }
                }
                int status = connection.getResponseCode();
                byte[] body = new byte[0];
                InputStream responseStream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                if (responseStream != null) {
                    try (InputStream input = responseStream) {
                        body = input.readAllBytes();
                    }
                }
                return new AdminResponse(status, body);
            } finally {
                connection.disconnect();
            }
        } catch (IOException e) {
            // Do not include the broker response or exception text: either can contain credentials.
            throw new AwsException("ServiceUnavailableException", "Unable to contact the Kafka management API.", 503);
        }
    }

    /**
     * Sends a request to the admin API of a broker that has SCRAM users from inside its container, the only place that
     * API answers ({@link #UNCHECKED_LISTENERS_ON_LOOPBACK}). The payload, which can hold a password, is only in the
     * environment of the command that sends it, so in no argument, which Docker reports in its events.
     */
    private AdminResponse execAdminRequest(MskCluster cluster, String path, String method, byte[] payload,
                                           int timeoutSeconds) {
        List<String> cmd = new ArrayList<>();
        List<String> env = List.of();
        if (payload != null) {
            cmd.addAll(List.of("sh", "-c", "printf %s \"$" + ADMIN_BODY_VARIABLE + "\" | \"$@\"", "sh"));
            env = List.of(ADMIN_BODY_VARIABLE + "=" + new String(payload, StandardCharsets.UTF_8));
        }
        cmd.addAll(List.of("curl", "--silent", "--noproxy", "*", "--max-time", String.valueOf(timeoutSeconds),
                "--globoff", "--path-as-is", "--request", method, "--write-out", "\n%{http_code}"));
        if (payload != null) {
            cmd.addAll(List.of("--header", "Content-Type: application/json", "--data-binary", "@-"));
        }
        cmd.add("http://127.0.0.1:" + ADMIN_PORT + path);
        ContainerExec.Result result;
        try {
            result = ContainerExec.run(lifecycleManager.getDockerClient(), cluster.getContainerId(),
                    cmd.toArray(String[]::new), env, timeoutSeconds + 5);
        } catch (RuntimeException e) {
            // Its text is left out, as the other transport's is.
            LOG.debugv("Could not run a command in container {0} of MSK cluster {1}: {2}", cluster.getContainerId(),
                    cluster.getClusterName(), e.getClass().getSimpleName());
            throw new AwsException("ServiceUnavailableException", "Cluster has no backing Kafka broker.", 503);
        }
        int status = result.stdout().lastIndexOf('\n') + 1;
        if (result.exitCode() != 0 || status == 0) {
            throw new AwsException("ServiceUnavailableException", "Unable to contact the Kafka management API.", 503);
        }
        return new AdminResponse(Integer.parseInt(result.stdout().substring(status).trim()),
                result.stdout().substring(0, status - 1).getBytes(StandardCharsets.UTF_8));
    }
}
