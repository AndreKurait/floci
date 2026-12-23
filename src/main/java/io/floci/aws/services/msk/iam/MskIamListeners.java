package io.floci.aws.services.msk.iam;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.config.ServerCertificateRenewal;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.core.docker.ContainerDetector;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The listeners in Floci that IAM clients of MSK clusters reach through the relays at their brokers' VPC addresses,
 * one for each cluster served there with IAM authentication on. A listener is bound to one address on the network the
 * brokers and those relays are on, takes connections from that network only, and publishes no port. Where Floci has no
 * such address, or anything else fails, the cluster gets no listener, and its relays forward nothing for IAM.
 */
@ApplicationScoped
public class MskIamListeners {

    private static final Logger LOG = Logger.getLogger(MskIamListeners.class);
    /**
     * "To communicate with brokers in a cluster that is set up to use IAM access control, use port 9098 for access
     * from within AWS" (MSK developer guide).
     */
    public static final int PORT = 9098;
    private static final String DOCKER_HOST = "host.docker.internal";

    /** Where a cluster's relays forward IAM clients. */
    public record Target(String host, int port) {
    }

    /** Where Floci itself reaches the cluster's broker, on a listener that asks for no credentials. */
    public record Broker(String host, int port) {
    }

    /**
     * A cluster to listen for.
     *
     * @param arn         its ARN
     * @param brokerNames the names clients connect to, broker 1's first, which every response names
     * @param broker      how Floci reaches the broker
     */
    public record Cluster(String arn, List<String> brokerNames, Broker broker) {
    }

    /**
     * Where a listener binds and who connects there.
     *
     * @param relayTarget the name or address the relays reach {@code bind} at
     * @param peers       the subnets connections are taken from; empty on loopback, which only this host reaches
     */
    record Place(String bind, String relayTarget, List<String> peers) {
        boolean admits(InetAddress peer) {
            return peers.isEmpty() ? peer.isLoopbackAddress()
                    : BridgeGatewayRelay.inAnySubnet(peer.getHostAddress(), peers);
        }
    }

    private final EmulatorConfig config;
    private final MskIamAccess access;
    private final BackendNetworks backendNetworks;
    private final ContainerDetector containerDetector;
    private final ContainerLifecycleManager lifecycleManager;
    private final ServerCertificateRenewal certificates;
    private final Map<String, MskIamListener> listeners = new ConcurrentHashMap<>();

    @Inject
    public MskIamListeners(EmulatorConfig config, MskIamAccess access, BackendNetworks backendNetworks,
                           ContainerDetector containerDetector, ContainerLifecycleManager lifecycleManager,
                           FlociCertificateAuthority authority, CertificateGenerator certificateGenerator) {
        this(config, access, backendNetworks, containerDetector, lifecycleManager,
                new ServerCertificateRenewal(authority, certificateGenerator, Clock.systemUTC()));
    }

    MskIamListeners(EmulatorConfig config, MskIamAccess access, BackendNetworks backendNetworks,
                    ContainerDetector containerDetector, ContainerLifecycleManager lifecycleManager,
                    ServerCertificateRenewal certificates) {
        this.config = config;
        this.access = access;
        this.backendNetworks = backendNetworks;
        this.containerDetector = containerDetector;
        this.lifecycleManager = lifecycleManager;
        this.certificates = certificates;
    }

    /** Listens for the cluster's IAM clients, in place of any listener it had; empty, and logged, when it cannot. */
    public Optional<Target> open(Cluster cluster) {
        close(cluster.arn());
        try {
            String network = backendNetworks.network(RedpandaManager.SERVICE, config.services().msk().dockerNetwork());
            Optional<Place> place = place(network);
            if (place.isEmpty()) {
                LOG.warnv("MSK cluster {0} takes no IAM clients: Floci has no address on Docker network {1}, where "
                        + "its brokers are", cluster.arn(), network);
                return Optional.empty();
            }
            MskIamListener listener = new MskIamListener(AwsArnUtils.parse(cluster.arn()), cluster, place.get(),
                    access, certificates);
            listeners.put(cluster.arn(), listener);
            LOG.infov("MSK cluster {0} takes IAM clients at {1}:{2}", cluster.arn(), place.get().bind(),
                    String.valueOf(listener.port()));
            return Optional.of(new Target(place.get().relayTarget(), listener.port()));
        } catch (Exception e) {
            LOG.warnv(e, "MSK cluster {0} takes no IAM clients: its listener did not open", cluster.arn());
            return Optional.empty();
        }
    }

    /**
     * The one address on {@code network} this Floci has: its container's own there, or, natively, the network's
     * gateway. Docker Desktop has that one in its virtual machine, and brings what a container sends the Docker host
     * to the host's loopback.
     */
    private Optional<Place> place(String network) {
        Network inspected = lifecycleManager.getDockerClient().inspectNetworkCmd().withNetworkId(network).exec();
        List<String> subnets = new ArrayList<>();
        if (inspected.getIpam() != null && inspected.getIpam().getConfig() != null) {
            for (Network.Ipam.Config ipam : inspected.getIpam().getConfig()) {
                if (ipam.getSubnet() != null && !ipam.getSubnet().isBlank()) {
                    subnets.add(ipam.getSubnet());
                }
            }
        }
        if (subnets.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> own = backendNetworks.flociAddressOn(network).filter(address -> !address.isBlank());
        if (own.isPresent()) {
            return Optional.of(new Place(own.get(), own.get(), List.copyOf(subnets)));
        }
        String gateway = BridgeGatewayRelay.gatewayOf(inspected);
        if (gateway != null && isAddressOfThisHost(gateway)) {
            return Optional.of(new Place(gateway, gateway, List.copyOf(subnets)));
        }
        return containerDetector.isRunningInContainer() ? Optional.empty()
                : Optional.of(new Place("127.0.0.1", DOCKER_HOST, List.of()));
    }

    boolean isAddressOfThisHost(String address) {
        return NetworkExposureGuard.isAddressOfThisHost(address);
    }

    /** Whether a listener is open for the cluster. */
    public boolean isOpen(String clusterArn) {
        return listeners.containsKey(clusterArn);
    }

    /** Stops listening for the cluster and ends its clients' connections. */
    public void close(String clusterArn) {
        MskIamListener listener = listeners.remove(clusterArn);
        if (listener != null) {
            listener.close();
        }
    }

    @PreDestroy
    public void closeAll() {
        for (String clusterArn : List.copyOf(listeners.keySet())) {
            close(clusterArn);
        }
    }
}
