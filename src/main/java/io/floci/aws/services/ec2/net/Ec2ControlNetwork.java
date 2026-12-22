package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerNetworkSubnets;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The Docker network an EC2 instance reaches Floci on when Floci runs natively and the instance's VPC network is
 * internal: Floci natively cannot join that network, and it has no route to the host's Docker bridge address. One
 * {@code --internal} bridge with inter-container traffic off, so the instances on it reach the host's address on it,
 * its gateway, where Floci's IMDS, API relay and DNS listen, and neither one another nor any address beyond it. It
 * replaces the network Floci's other containers share, on which an instance would reach every container there.
 *
 * <p>Only for Floci running natively on Linux, with internal VPC networks and security-group enforcement off:
 * enforcement puts each instance in a protected namespace whose firewall filters that network; Floci in a container
 * joins its VPC networks; and Docker Desktop holds a network's gateway in its VM, not on the host.
 *
 * <p>The network carries {@link ContainerStorageHelper#COMPONENT_LABEL} {@value #COMPONENT} and Floci's owner label.
 * One of its name that this Floci did not make, or with other options, is refused, never used. It is kept while
 * Floci runs, as its listeners are bound to its gateway, and removed at shutdown once nothing is on it.
 */
@ApplicationScoped
public class Ec2ControlNetwork {

    private static final Logger LOG = Logger.getLogger(Ec2ControlNetwork.class);

    /** The value of {@link ContainerStorageHelper#COMPONENT_LABEL} on the control network. */
    public static final String COMPONENT = "ec2-control";
    static final String ICC_OPTION = "com.docker.network.bridge.enable_icc";
    static final String MASQUERADE_OPTION = "com.docker.network.bridge.enable_ip_masquerade";
    private static final long LISTENER_WAIT_SECONDS = 10;

    /** Where an instance on the control network is and reaches Floci. */
    public record Placement(String network, String gateway) {}

    /** The embedded DNS server, which the control network's instances need as their resolver, is not listening. */
    private static final class DnsNotListening extends IllegalStateException {
        private DnsNotListening(String message) {
            super(message);
        }
    }

    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final BridgeGatewayRelay relay;
    private final EmbeddedDnsServer dns;
    private final Instance<HostListenerAddresses> listenerAddresses;
    private final Instance<Ec2MetadataServer> metadataServer;

    /** The network once made or adopted; guarded by this object's monitor. */
    private Placement placement;
    /** Whether the DNS listener on the gateway is up; guarded by this object's monitor. */
    private boolean dnsBound;

    @Inject
    public Ec2ControlNetwork(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                             ContainerDetector containerDetector, BridgeGatewayRelay relay, EmbeddedDnsServer dns,
                             Instance<HostListenerAddresses> listenerAddresses,
                             Instance<Ec2MetadataServer> metadataServer) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.relay = relay;
        this.dns = dns;
        this.listenerAddresses = listenerAddresses;
        this.metadataServer = metadataServer;
    }

    /**
     * Whether an instance whose VPC network is internal is placed on the control network: Floci runs natively on
     * Linux, VPC networks are on and internal, and security groups are not enforced. Docker Desktop, which only a
     * Docker read tells, is refused by {@link #require}.
     */
    public boolean applies() {
        EmulatorConfig.Ec2ServiceConfig ec2 = config.services().ec2();
        return ec2.vpcNetworks().enabled() && !ec2.mock() && ec2.vpcNetworks().internal()
                && !config.network().securityGroupEnforcement().enabled()
                && !containerDetector.isRunningInContainer()
                && System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    /** The control network's gateway, once the network is made or adopted. */
    public synchronized Optional<String> gateway() {
        return Optional.ofNullable(placement).map(Placement::gateway);
    }

    /** The control network's name, once it is made or adopted. */
    public synchronized Optional<String> network() {
        return Optional.ofNullable(placement).map(Placement::network);
    }

    /** The Docker name of the control network. */
    public String networkName() {
        return ContainerStorageHelper.dockerName(config, COMPONENT);
    }

    /**
     * The control network, made or adopted, with Floci's IMDS, API relay and DNS listening on its gateway.
     *
     * @throws IllegalStateException when it does not apply, Docker Desktop runs it, the embedded DNS server is not
     *     listening, a network of its name is not this Floci's, the host does not hold its gateway, or a listener
     *     cannot open there: an instance placed on it then would have no way to Floci, so its launch is refused, and
     *     the next one tries again
     */
    public synchronized Placement require() {
        if (placement == null) {
            placement = materialize();
            LOG.infov("EC2 instances on internal VPC networks reach Floci on its control network {0} at {1}",
                    placement.network(), placement.gateway());
        }
        bindListeners(placement);
        return placement;
    }

    void onStart(@Observes StartupEvent event) {
        if (!applies()) {
            return;
        }
        try {
            require();
        } catch (DnsNotListening e) {
            // It opens only as Floci starts, so each launch that needs the network will be refused: said here once.
            LOG.warnv("EC2 instances on internal VPC networks will not start: {0}", e.getMessage());
        } catch (RuntimeException e) {
            // Its listeners may start after this; each launch that needs the network tries again, and is refused
            // while it cannot be had.
            LOG.debugv("EC2 control network not ready at startup: {0}", e.getMessage());
        }
    }

    void onStop(@Observes ShutdownEvent event) {
        Placement made;
        synchronized (this) {
            made = placement;
        }
        if (made == null) {
            return;
        }
        try {
            DockerClient docker = lifecycleManager.getDockerClient();
            Network network = inspect(docker, made.network());
            if (network != null && (network.getContainers() == null || network.getContainers().isEmpty())) {
                docker.removeNetworkCmd(made.network()).exec();
                LOG.infov("Removed the EC2 control network {0}", made.network());
            }
        } catch (RuntimeException e) {
            LOG.debugv("Could not remove the EC2 control network {0}: {1}", made.network(), e.getMessage());
        }
    }

    private Placement materialize() {
        if (!applies()) {
            throw new IllegalStateException("The EC2 control network serves only Floci running natively on Linux,"
                    + " with internal VPC networks and security-group enforcement off");
        }
        if (lifecycleManager.isDockerDesktop()) {
            throw new IllegalStateException("Docker Desktop holds a network's gateway in its VM, where Floci running"
                    + " natively cannot listen");
        }
        // Before the network is made: with no resolver for its instances, nothing is left behind on the refusal.
        requireDnsListening();
        DockerClient docker = lifecycleManager.getDockerClient();
        String name = networkName();
        Network network = inspect(docker, name);
        if (network == null) {
            create(docker, name);
            network = inspect(docker, name);
            if (network == null) {
                throw new IllegalStateException("Docker did not keep the EC2 control network " + name);
            }
        }
        requireOwned(network);
        String gateway = BridgeGatewayRelay.gatewayOf(network);
        if (gateway == null) {
            throw new IllegalStateException("The EC2 control network " + name + " has no IPv4 gateway");
        }
        if (!isLocalAddress(gateway)) {
            throw new IllegalStateException("This host does not hold " + gateway + ", the EC2 control network "
                    + name + "'s gateway, so Floci cannot listen there");
        }
        HostListenerAddresses addresses = listenerAddresses.isResolvable() ? listenerAddresses.get() : null;
        if (addresses != null) {
            addresses.guardBridgeSide(gateway);
        }
        return new Placement(name, gateway);
    }

    /**
     * The gateway's DNS listener shares the port of the one Floci opens for the containers it launches, on the
     * Docker bridge, and cannot open without it.
     */
    private void requireDnsListening() {
        if (dns.getServerIp().isPresent()) {
            return;
        }
        String cause = config.dns().bridgeListenerEnabled()
                ? "it found no docker0 bridge, or could not open port 53 there, which needs root, CAP_NET_BIND_SERVICE"
                        + " or net.ipv4.ip_unprivileged_port_start=53 on this host; allow one of them"
                : "floci.dns.bridge-listener-enabled (FLOCI_DNS_BRIDGE_LISTENER_ENABLED) is false; set it to true";
        throw new DnsNotListening("Floci's embedded DNS server, the resolver of the instances there, is not listening: "
                + cause + " and restart Floci, or run Floci in a container, which joins its VPC networks");
    }

    /** The relay, DNS and IMDS on exactly the gateway; the relay and IMDS only add it once. */
    private void bindListeners(Placement made) {
        await(relay.relayOn(made.gateway()), "The AWS endpoint relay", made);
        if (!dnsBound) {
            dns.resolverOnLocalAddress(made.gateway());
            dnsBound = true;
        }
        if (metadataServer.isResolvable()) {
            Ec2MetadataServer imds = metadataServer.get();
            if (!imds.listenAddresses().contains(made.gateway())) {
                await(imds.syncListeners(), "IMDS", made);
            }
        }
    }

    private static void await(CompletableFuture<Void> opening, String listener, Placement made) {
        try {
            opening.get(LISTENER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while " + listener + " opened on the EC2 control network", e);
        } catch (ExecutionException | TimeoutException e) {
            String cause = e instanceof TimeoutException ? "it did not open within " + LISTENER_WAIT_SECONDS
                    + " seconds" : e.getCause().getMessage();
            throw new IllegalStateException(listener + " could not listen on the EC2 control network's gateway "
                    + made.gateway() + ": " + cause, e);
        }
    }

    private void create(DockerClient docker, String name) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        docker.createNetworkCmd().withName(name).withDriver("bridge").withInternal(true).withEnableIpv6(false)
                .withOptions(Map.of(ICC_OPTION, "false", MASQUERADE_OPTION, "false"))
                .withLabels(ContainerStorageHelper.CONTAINER_LABEL_ALIASES.withLegacyAliases(labels)).exec();
        // Its instances' first queries and connections to Floci's listeners need no read of Docker's networks.
        DockerNetworkSubnets.PROCESS.registerCreated(docker, name);
        LOG.infov("Created the EC2 control network {0}", name);
    }

    /**
     * Refuses a network of the control network's name that is not this Floci's, or that lets its containers reach one
     * another or the world: an instance on it would reach what the control network keeps it from.
     */
    void requireOwned(Network network) {
        Map<String, String> labels = network.getLabels() == null ? Map.of() : network.getLabels();
        Map<String, String> options = network.getOptions() == null ? Map.of() : network.getOptions();
        boolean owned = ContainerStorageHelper.ownerIdentity(config)
                .equals(labels.get(ContainerStorageHelper.OWNER_LABEL))
                && COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL));
        boolean isolated = Boolean.TRUE.equals(network.getInternal()) && "false".equals(options.get(ICC_OPTION))
                && !Boolean.TRUE.equals(network.getEnableIPv6());
        if (!owned || !isolated) {
            throw new IllegalStateException("Docker network " + network.getName() + " exists, but this Floci did not"
                    + " make it as its EC2 control network (internal, with inter-container traffic off), so no"
                    + " instance is placed on it. Remove it, or set floci.docker.resource-namespace so this Floci uses"
                    + " names of its own.");
        }
    }

    private static Network inspect(DockerClient docker, String name) {
        try {
            return docker.inspectNetworkCmd().withNetworkId(name).exec();
        } catch (NotFoundException e) {
            return null;
        }
    }

    private static boolean isLocalAddress(String address) {
        try {
            return NetworkInterface.getByInetAddress(InetAddress.ofLiteral(address)) != null;
        } catch (SocketException | IllegalArgumentException e) {
            return false;
        }
    }
}
