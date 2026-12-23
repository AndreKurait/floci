package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.ApplicationLoaderThreads;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerNetworkSubnets;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.core.common.docker.RetryTimer;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Startup;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.stream.Collectors;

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
 * One of its name that this Floci did not make, or with other options, is refused, never used: each launch looks at the
 * network again, and one removed since, as {@code docker network prune} removes a network nothing is on, is made
 * again. Floci keeps it while it runs and removes it at shutdown once nothing is on it.
 */
@ApplicationScoped
public class Ec2ControlNetwork {

    private static final Logger LOG = Logger.getLogger(Ec2ControlNetwork.class);

    /** The value of {@link ContainerStorageHelper#COMPONENT_LABEL} on the control network. */
    public static final String COMPONENT = "ec2-control";
    static final String ICC_OPTION = "com.docker.network.bridge.enable_icc";
    static final String MASQUERADE_OPTION = "com.docker.network.bridge.enable_ip_masquerade";
    private static final long LISTENER_WAIT_SECONDS = 10;
    /** After the emulator's own startup steps, which start IMDS, and just before the instances are restored. */
    private static final int BEFORE_THE_INSTANCES = Ec2Startup.RESTORE_PRIORITY - 1;
    /** After the emulator's own shutdown steps, which stop the instances. */
    private static final int AFTER_THE_INSTANCES = Interceptor.Priority.APPLICATION + 600;

    private static final Executor RETRY_THREADS = ApplicationLoaderThreads.virtual(Ec2ControlNetwork.class,
            "floci-ec2-control-network");

    /** Where an instance on the control network is and reaches Floci. */
    public record Placement(String network, String gateway) {}

    /** The network made or adopted, by its Docker ID, which one made again under its name does not share. */
    private record Made(String id, Placement placement, List<String> subnets) {
        private String gateway() {
            return placement.gateway();
        }
    }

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
    private final Predicate<String> hostAddress;
    private final RetryTimer retryTimer;
    /** Cancels the retry waiting after a failed startup; null for none. Guarded by this object's monitor. */
    private Runnable pendingRetry;
    /** Whether the application is stopping, when nothing opens again. Guarded by this object's monitor. */
    private boolean stopped;

    /**
     * The network once made or adopted. Written under this object's monitor and read without it: {@link #require} holds
     * the monitor while it waits for IMDS's listeners, whose own sync, as its retry timer's, reads {@link #gateway}
     * while {@code require} may be waiting for that sync to end.
     */
    private volatile Made made;

    @Inject
    public Ec2ControlNetwork(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                             ContainerDetector containerDetector, BridgeGatewayRelay relay, EmbeddedDnsServer dns,
                             Instance<HostListenerAddresses> listenerAddresses,
                             Instance<Ec2MetadataServer> metadataServer) {
        this(config, lifecycleManager, containerDetector, relay, dns, listenerAddresses, metadataServer,
                NetworkExposureGuard::isAddressOfThisHost, Ec2ControlNetwork::onVirtualThread);
    }

    /**
     * {@code hostAddress} tells whether an IP literal is assigned to one of this host's interfaces; {@code retryTimer}
     * runs the retries after a failed startup.
     */
    Ec2ControlNetwork(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                      ContainerDetector containerDetector, BridgeGatewayRelay relay, EmbeddedDnsServer dns,
                      Instance<HostListenerAddresses> listenerAddresses, Instance<Ec2MetadataServer> metadataServer,
                      Predicate<String> hostAddress, RetryTimer retryTimer) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.relay = relay;
        this.dns = dns;
        this.listenerAddresses = listenerAddresses;
        this.metadataServer = metadataServer;
        this.hostAddress = hostAddress;
        this.retryTimer = retryTimer;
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
    public Optional<String> gateway() {
        return Optional.ofNullable(made).map(Made::gateway);
    }

    /** The control network's name, once it is made or adopted. */
    public Optional<String> network() {
        return Optional.ofNullable(made).map(known -> known.placement().network());
    }

    /** The Docker name of the control network. */
    public String networkName() {
        return ContainerStorageHelper.dockerName(config, COMPONENT);
    }

    /**
     * The control network, made or adopted, with Floci's IMDS, API relay and DNS listening on its gateway, for an
     * instance about to start there. The network is looked at each time: one that is gone is made again, and Floci's
     * listeners go where its gateway does.
     *
     * @throws IllegalStateException when it does not apply, Docker Desktop runs it, the embedded DNS server is not
     *     listening, a network of its name is not this Floci's, the host does not hold its gateway, or a listener is
     *     not open there: an instance placed on it then would have no way to Floci, so its launch is refused, and the
     *     next one tries again
     */
    public synchronized Placement require() {
        if (made == null) {
            // Before Docker is asked for anything: with no resolver for its instances, a refused launch leaves nothing.
            requireDnsListening();
        }
        // A known network is looked at first, even without DNS: once it is gone, Floci's listeners leave its gateway.
        Made current = materialize();
        openListeners(current);
        return current.placement();
    }

    /**
     * Where an instance already on the control network reaches Floci. It adopts the network when this Floci has not,
     * but opens and checks no listener, unlike {@link #require}: the instance is there whether or not all of them are
     * open, as when a restarted Floci restores it, and they open there once they can.
     */
    public Placement locate() {
        Made known = made;
        return known != null ? known.placement() : adopt();
    }

    private synchronized Placement adopt() {
        return materialize().placement();
    }

    void onStart(@Observes @Priority(BEFORE_THE_INSTANCES) StartupEvent event) {
        if (!applies() || !config.services().ec2().enabled() || lifecycleManager.isDockerDesktop()) {
            return;
        }
        try {
            serve();
        } catch (DnsNotListening e) {
            // It opens only as Floci starts, so each launch that needs the network will be refused: said here once.
            LOG.warnv("EC2 instances on internal VPC networks will not start: {0}", e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnv("EC2 instances on internal VPC networks will not start, and those running may not reach Floci,"
                    + " until the control network they reach it on is ready. Each launch tries it again, and so does"
                    + " Floci while an instance is running on it: {0}", e.getMessage());
            retryAfter(NetworkListeners.FIRST_NETWORK_RETRY);
        }
    }

    /**
     * The control network as {@link #require} makes it ready, for the instances a restarted Floci finds running on it:
     * without the DNS server they still get what can listen there, but no network is made for new ones.
     */
    private synchronized void serve() {
        if (dns.getServerIp().isEmpty() && !inUse(inspect(lifecycleManager.getDockerClient(), networkName()))) {
            requireDnsListening();
        }
        openListeners(materialize());
    }

    /** Whether {@code network} is this Floci's control network, with containers running on it. */
    private boolean inUse(Network network) {
        return network != null && owned(network) && network.getContainers() != null
                && !network.getContainers().isEmpty();
    }

    private synchronized void retryAfter(Duration delay) {
        if (!stopped) {
            pendingRetry = retryTimer.schedule(delay, () -> retry(delay));
        }
    }

    /**
     * Tries again what startup could not open, {@code waited} after the last try, while instances run on the network:
     * no launch may come to do it for them. Without any, the next launch does, and when the network is gone or
     * another's, Floci's listeners leave its gateway now, as at such a launch.
     */
    private synchronized void retry(Duration waited) {
        if (stopped) {
            return;
        }
        pendingRetry = null;
        try {
            Network network = inspect(lifecycleManager.getDockerClient(), networkName());
            Made known = made;
            if (inUse(network)) {
                serve();
                LOG.infov("The EC2 control network {0} is ready: the instances running on it reach Floci again",
                        networkName());
            } else if (known != null && (network == null || !Objects.equals(known.id(), network.getId()))) {
                leave(known);
            }
        } catch (DnsNotListening e) {
            // The rest is open, and the DNS server opens only as Floci starts.
            LOG.debugv("The EC2 control network stays without DNS: {0}", e.getMessage());
        } catch (RuntimeException e) {
            Duration doubled = waited.multipliedBy(2);
            Duration delay = doubled.compareTo(NetworkListeners.LONGEST_NETWORK_RETRY) > 0
                    ? NetworkListeners.LONGEST_NETWORK_RETRY : doubled;
            LOG.debugv("The EC2 control network is still not ready, and is tried again in {0} s: {1}",
                    String.valueOf(delay.toSeconds()), e.getMessage());
            retryAfter(delay);
        }
    }

    /** Runs {@code task} on a thread of its own after {@code delay}, for it reads Docker and waits for listeners. */
    private static Runnable onVirtualThread(Duration delay, Runnable task) {
        CompletableFuture<Void> retry = CompletableFuture.runAsync(task,
                CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS, RETRY_THREADS));
        return () -> retry.cancel(false);
    }

    synchronized void onStop(@Observes @Priority(AFTER_THE_INSTANCES) ShutdownEvent event) {
        stopped = true;
        if (pendingRetry != null) {
            pendingRetry.run();
            pendingRetry = null;
        }
        Made known = made;
        if (known == null) {
            return;
        }
        String name = known.placement().network();
        try {
            // By its ID: another network may have its name by now.
            DockerClient docker = lifecycleManager.getDockerClient();
            Network network = inspect(docker, known.id());
            if (network != null && (network.getContainers() == null || network.getContainers().isEmpty())) {
                docker.removeNetworkCmd(known.id()).exec();
                LOG.infov("Removed the EC2 control network {0}", name);
            }
        } catch (RuntimeException e) {
            LOG.debugv("Could not remove the EC2 control network {0}: {1}", name, e.getMessage());
        }
    }

    /**
     * The network as Docker has it now, made when it is not there. When it is no longer the one Floci listens for, and
     * its gateway is another or it is refused, Floci's listeners leave the old gateway. A failed read of Docker leaves
     * them alone, as it says nothing about the network. The caller holds this object's monitor.
     */
    private Made materialize() {
        if (!applies()) {
            throw new IllegalStateException("The EC2 control network serves only Floci running natively on Linux,"
                    + " with internal VPC networks and security-group enforcement off");
        }
        if (lifecycleManager.isDockerDesktop()) {
            throw new IllegalStateException("Docker Desktop holds a network's gateway in its VM, where Floci running"
                    + " natively cannot listen");
        }
        DockerClient docker = lifecycleManager.getDockerClient();
        String name = networkName();
        Network network = inspect(docker, name);
        Made known = made;
        boolean kept = known != null && network != null && Objects.equals(known.id(), network.getId());
        Made current;
        try {
            current = check(docker, name, network);
        } catch (RuntimeException e) {
            if (known != null && !kept) {
                leave(known);
            }
            throw e;
        }
        if (known != null && !known.gateway().equals(current.gateway())) {
            leave(known);
        }
        made = current;
        if (!kept) {
            LOG.infov("EC2 instances on internal VPC networks reach Floci on its control network {0} at {1}", name,
                    current.gateway());
        }
        return current;
    }

    /** {@code found}, or the network made when it is null, once seen to be this Floci's, with its gateway here. */
    private Made check(DockerClient docker, String name, Network found) {
        Network network = found;
        if (network == null) {
            requireDnsListening();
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
        if (!hostAddress.test(gateway)) {
            throw new IllegalStateException("This host does not hold " + gateway + ", the EC2 control network "
                    + name + "'s gateway, so Floci cannot listen there");
        }
        HostListenerAddresses addresses = listenerAddresses.isResolvable() ? listenerAddresses.get() : null;
        if (addresses != null) {
            addresses.guardBridgeSide(gateway);
        }
        List<String> subnets = BridgeGatewayRelay.subnetsOfCreated(network);
        // Its instances' first queries and connections to Floci's listeners need no read of Docker's networks.
        DockerNetworkSubnets.PROCESS.register(subnets);
        return new Made(network.getId(), new Placement(name, gateway), subnets);
    }

    /** Closes Floci's listeners on the gateway of {@code gone}, a network Docker no longer has. */
    private void leave(Made gone) {
        LOG.infov("The EC2 control network {0} is gone or was replaced: Floci leaves its gateway {1}",
                gone.placement().network(), gone.gateway());
        made = null;
        relay.leave(gone.gateway());
        dns.leaveLocalAddress(gone.gateway());
        if (metadataServer.isResolvable()) {
            // Which no longer finds the gateway among its addresses.
            metadataServer.get().syncListeners();
        }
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

    /**
     * The relay, DNS and IMDS on exactly the gateway, each opened there once. Every one of them is tried, as those that
     * open serve the instances already there, and refused together while any is not open.
     */
    private void openListeners(Made made) {
        String gateway = made.gateway();
        List<RuntimeException> refusals = new ArrayList<>();
        attempt(refusals, () -> await(relay.relayOn(gateway, made.subnets()), "The AWS endpoint relay", gateway));
        attempt(refusals, () -> resolveOn(gateway));
        boolean oneAddress = config.services().ec2().imdsHost().filter(host -> !host.isBlank()).isPresent();
        attempt(refusals, () -> await(metadataServer.get().listeningOn(gateway),
                oneAddress ? "IMDS, which floci.services.ec2.imds-host (FLOCI_SERVICES_EC2_IMDS_HOST) puts on one"
                        + " address," : "IMDS", gateway));
        if (refusals.size() == 1) {
            throw refusals.getFirst();
        }
        if (!refusals.isEmpty()) {
            IllegalStateException all = new IllegalStateException(refusals.stream()
                    .map(Throwable::getMessage).collect(Collectors.joining("; ")));
            refusals.forEach(all::addSuppressed);
            throw all;
        }
    }

    private void resolveOn(String gateway) {
        requireDnsListening();
        try {
            dns.resolverOnLocalAddress(gateway);
        } catch (RuntimeException e) {
            Throwable why = e;
            while (why.getCause() != null) {
                why = why.getCause();
            }
            throw new IllegalStateException("DNS could not listen on the EC2 control network's gateway " + gateway
                    + ": " + why.getMessage(), e);
        }
    }

    private static void attempt(List<RuntimeException> refusals, Runnable opening) {
        if (!refusals.isEmpty() && Thread.currentThread().isInterrupted()) {
            // The launch, or Floci, is being stopped.
            return;
        }
        try {
            opening.run();
        } catch (RuntimeException e) {
            refusals.add(e);
        }
    }

    private static void await(CompletableFuture<Void> opening, String listener, String gateway) {
        try {
            opening.get(LISTENER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while " + listener + " opened on the EC2 control network", e);
        } catch (ExecutionException | TimeoutException e) {
            String cause = e instanceof TimeoutException ? "it did not open within " + LISTENER_WAIT_SECONDS
                    + " seconds" : e.getCause().getMessage();
            throw new IllegalStateException(listener + " could not listen on the EC2 control network's gateway "
                    + gateway + ": " + cause, e);
        }
    }

    private void create(DockerClient docker, String name) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        docker.createNetworkCmd().withName(name).withDriver("bridge").withInternal(true).withEnableIpv6(false)
                .withOptions(Map.of(ICC_OPTION, "false", MASQUERADE_OPTION, "false"))
                .withLabels(ContainerStorageHelper.CONTAINER_LABEL_ALIASES.withLegacyAliases(labels)).exec();
        LOG.infov("Created the EC2 control network {0}", name);
    }

    /**
     * Refuses a network of the control network's name that is not this Floci's, or that lets its containers reach one
     * another or the world: an instance on it would reach what the control network keeps it from.
     */
    void requireOwned(Network network) {
        Map<String, String> options = network.getOptions() == null ? Map.of() : network.getOptions();
        boolean isolated = Boolean.TRUE.equals(network.getInternal()) && "false".equals(options.get(ICC_OPTION))
                && !Boolean.TRUE.equals(network.getEnableIPv6());
        if (!owned(network) || !isolated) {
            throw new IllegalStateException("Docker network " + network.getName() + " exists, but this Floci did not"
                    + " make it as its EC2 control network (internal, with inter-container traffic off), so no"
                    + " instance is placed on it. Remove it, or set floci.docker.resource-namespace so this Floci uses"
                    + " names of its own.");
        }
    }

    private boolean owned(Network network) {
        Map<String, String> labels = network.getLabels() == null ? Map.of() : network.getLabels();
        return ContainerStorageHelper.ownerIdentity(config).equals(labels.get(ContainerStorageHelper.OWNER_LABEL))
                && COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL));
    }

    private static Network inspect(DockerClient docker, String name) {
        try {
            return docker.inspectNetworkCmd().withNetworkId(name).exec();
        } catch (NotFoundException e) {
            return null;
        }
    }
}
