package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.FlociLabels;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The Docker network each service's backing containers join, such as DSQL's Postgres or ElastiCache's Valkey: one per
 * service, which only that service's backends and Floci itself are on. These containers trust any connection that
 * reaches them (Floci authenticates in front of each), so they never share a network with the containers Floci runs
 * user workloads in: EC2 instances, Lambda functions, ECS tasks, EKS nodes.
 *
 * <ul>
 *   <li>Floci in a container: an {@code --internal} network, which Floci's own container joins, as it joins a VPC's.
 *   Floci reaches a backend at its address there.</li>
 *   <li>Floci native, or in a container on host networking, which cannot join networks: an ordinary bridge network
 *   of its own, which a published port needs. The backend keeps its {@code 127.0.0.1} publish, and Docker's isolation
 *   between bridge networks keeps {@code docker0}'s containers and every other network's off it.</li>
 * </ul>
 *
 * <p>A network carries {@link ContainerStorageHelper#COMPONENT_LABEL} {@value #COMPONENT}, the service under
 * {@link ContainerStorageHelper#SERVICE_LABEL} and Floci's owner label, and none of the labels an EC2 VPC network is
 * found by. Only a container labelled {@link #MEMBER_LABEL} with the same service joins one
 * ({@link #requireMayJoin}); an existing network of the name is used only when this Floci made it for that service.
 * A service's own {@code docker-network} key, when set, takes the backend there instead, as it did before, and no
 * network is made and Floci joins none. {@code floci.docker.network} does the same only with {@value #SHARED_KEY} on,
 * which puts the backends where any container on that network can reach them, and is warned about once per service.
 *
 * <p>An internal network carries no published port, so a service whose clients outside Docker connect to a backend
 * itself, as Kafka's do, publishes the port on a relay instead. The relay is on the service's backend network and on
 * its publishing network ({@link #publishingNetwork}), a routed network that only a container labelled
 * {@link #PUBLISHER_LABEL} joins, and whose containers cannot reach each other.
 */
@ApplicationScoped
public class BackendNetworks implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(BackendNetworks.class);

    /** The value of {@link ContainerStorageHelper#COMPONENT_LABEL} on a backend network. */
    public static final String COMPONENT = "backend-network";
    /** On a backing container: the service whose backend network it may join. */
    public static final String MEMBER_LABEL = FlociLabels.key("backend-network");
    /** On a relay that publishes a backend's port: the publishing network it may join beside the backend network. */
    public static final String PUBLISHER_LABEL = FlociLabels.key("backend-publisher");
    /** The opt-in that lets {@code floci.docker.network} take the backends of services without a key of their own. */
    static final String SHARED_KEY = "floci.docker.backends-on-docker-network";
    /** What {@link #publishingNetwork} adds to the service, and so to the name of its backend network. */
    private static final String PUBLISHING_SUFFIX = "-publish";
    /** Docker drops what the containers of such a bridge network send each other. */
    private static final Map<String, String> NO_TRAFFIC_BETWEEN_CONTAINERS =
            Map.of("com.docker.network.bridge.enable_icc", "false");

    /** A network name as {@link #networkName} makes it, whatever Floci's resource namespace. */
    private static final Pattern BACKEND_NAME = Pattern.compile("(^|-)backend-[a-z0-9-]+$");
    /** Each network name or id looked up, with the service it backs, or empty for any other network. */
    private static final Map<String, Optional<String>> SERVICE_OF_NETWORK = new ConcurrentHashMap<>();

    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final CurrentContainerNetworkResolver currentContainer;
    /** The networks this process placed a backend on, with the service each backs. */
    private final Map<String, String> ensured = new ConcurrentHashMap<>();
    /** The services already warned that their backends are on {@code floci.docker.network}. */
    private final Set<String> warnedShared = ConcurrentHashMap.newKeySet();

    @Inject
    public BackendNetworks(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                           ContainerDetector containerDetector, CurrentContainerNetworkResolver currentContainer) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.currentContainer = currentContainer;
    }

    /** The labels a backing container of {@code service} carries, so that it may join the service's network. */
    public static Map<String, String> memberLabels(String service) {
        return Map.of(MEMBER_LABEL, service);
    }

    /**
     * The labels a relay that publishes a backend port of {@code service} carries, so that it may join the service's
     * backend network and its publishing network ({@link #publishingNetwork}).
     */
    public static Map<String, String> publisherLabels(String service) {
        return Map.of(MEMBER_LABEL, service, PUBLISHER_LABEL, service + PUBLISHING_SUFFIX);
    }

    /** Whether {@code labels}, a Docker network's, are a backend network's. */
    public static boolean isBackendNetwork(Map<String, String> labels) {
        return labels != null && COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL));
    }

    /** The name of {@code service}'s backend network, made or not. */
    public String networkName(String service) {
        return ContainerStorageHelper.dockerName(config, "backend-" + service);
    }

    /**
     * The network a backing container of {@code service} joins when its {@code configured} key names none: the
     * service's backend network, made if missing and joined by Floci's own container when Floci runs in one.
     *
     * @throws IllegalStateException when a network of the name exists that this Floci did not make for
     *     {@code service}, Docker cannot make it, or Floci runs in a container Docker cannot find, so could not join
     *     it, with what to do about it
     */
    public String network(String service, Optional<String> configured) {
        Optional<String> own = ownKey(configured);
        if (own.isPresent()) {
            return own.get();
        }
        Optional<String> shared = sharedNetwork();
        if (shared.isEmpty()) {
            return ownNetwork(service);
        }
        if (warnedShared.add(service)) {
            LOG.warnv("The backing containers of {0} are on Docker network {1} ({2}): any container on it can reach"
                    + " them directly, without Floci''s authentication or authorization.", service, shared.get(),
                    SHARED_KEY);
        }
        return shared.get();
    }

    /**
     * The network an operator pinned a service's backing containers to: the service's own {@code docker-network}
     * {@code configured}, else {@code floci.docker.network} when {@value #SHARED_KEY} opts in. A pinned network is
     * one the operator chose and Floci is already on, so no backend network is made and Floci's own container joins
     * nothing for it. Empty otherwise, and the service gets its own backend network.
     */
    public Optional<String> pinnedNetwork(Optional<String> configured) {
        return ownKey(configured).or(this::sharedNetwork);
    }

    private static Optional<String> ownKey(Optional<String> configured) {
        return configured == null ? Optional.empty() : configured.filter(name -> !name.isBlank());
    }

    /** {@code floci.docker.network}, only when {@value #SHARED_KEY} is on: it alone never moves a backend. */
    private Optional<String> sharedNetwork() {
        EmulatorConfig.DockerConfig docker = config.docker();
        if (docker == null || !docker.backendsOnDockerNetwork() || docker.network() == null) {
            return Optional.empty();
        }
        return docker.network().filter(name -> !name.isBlank());
    }

    /**
     * Whether Floci's own container joins the backend network of a service whose own {@code docker-network} is
     * {@code configured}: only when nothing is pinned ({@link #pinnedNetwork}) and Floci runs where it can join.
     */
    public boolean joinsBackendNetwork(Optional<String> configured) {
        return pinnedNetwork(configured).isEmpty() && flociJoinsItsNetworks();
    }

    /** As {@link #network(String, Optional)}, for a service without a key of its own. */
    public String network(String service) {
        return network(service, Optional.empty());
    }

    /**
     * The routed network a relay publishes one of {@code service}'s backend ports from, made if missing, for a backend
     * network that is internal and so carries no published port ({@link #joinsBackendNetwork}). Only a relay that
     * carries {@link #publisherLabels} joins it, not the service's backends or Floci, and the relays on it cannot reach
     * each other: each is there for the port it publishes alone.
     *
     * @throws IllegalStateException as {@link #network(String, Optional)} does
     */
    public String publishingNetwork(String service) {
        String publisher = service + PUBLISHING_SUFFIX;
        return ownNetwork(publisher, networkName(publisher), false, Optional.empty(), NO_TRAFFIC_BETWEEN_CONTAINERS);
    }

    private String ownNetwork(String service) {
        String name = networkName(service);
        Optional<String> flociContainer = attachingContainer(service, name);
        return ownNetwork(service, name, flociContainer.isPresent(), flociContainer, Map.of());
    }

    private synchronized String ownNetwork(String service, String name, boolean internal,
                                           Optional<String> flociContainer, Map<String, String> options) {
        DockerClient docker = lifecycleManager.getDockerClient();
        Network existing = inspect(docker, name);
        if (existing != null) {
            requireOwned(existing, service);
            existing = recreateIfModeChanged(docker, existing, service, internal, flociContainer);
        }
        if (existing == null) {
            create(docker, name, service, internal, options);
        }
        register(name, service);
        Network current = inspect(docker, name);
        if (current != null && current.getId() != null) {
            register(current.getId(), service);
        }
        flociContainer.ifPresent(id -> joinItself(docker, id, name));
        ensured.put(name, service);
        return name;
    }

    /**
     * Whether a backing container's port is only exposed on its network, which Floci reaches it on, rather than
     * published on the host's loopback: so when Floci runs in a container. A publish could not carry the port off an
     * internal network anyway.
     */
    public boolean exposesOnlyToItsNetwork() {
        return containerDetector.isRunningInContainer();
    }

    /**
     * Whether Floci's own container joins the backend networks it makes: so when Floci runs in a container that can
     * join networks, and not natively or on host networking, where Floci reaches a backend through the host's routes.
     */
    public boolean flociJoinsItsNetworks() {
        return attachingContainer(null, null).isPresent();
    }

    /** Floci's own address on {@code network}, where a backend that calls Floci back reaches it; empty natively. */
    public Optional<String> flociAddressOn(String network) {
        return attachingContainer(null, null).isEmpty() ? Optional.empty()
                : currentContainer.resolveContainerIpOn(network);
    }

    /**
     * Refuses to put a container on a backend network unless it is that service's backend: a service's
     * {@code docker-network} key, or Lambda's or ECS's additional networks, could otherwise name one, and the
     * trust-everything database behind it would share a network with a workload again.
     *
     * @param containerLabels the labels the container is created with, or carries; read only for a backend network
     * @throws IllegalArgumentException naming the network, when {@code network} is a backend network and the
     *     container is not labelled {@link #MEMBER_LABEL} with its service, or is a publishing network and the
     *     container is not labelled {@link #PUBLISHER_LABEL} with it
     */
    public static void requireMayJoin(DockerClient docker, String network,
                                      Supplier<Map<String, String>> containerLabels, String container) {
        if (network == null || network.isBlank() || Set.of("bridge", "host", "none", "default").contains(network)
                || network.startsWith("container:")) {
            return;
        }
        Optional<String> service = serviceOf(docker, network);
        if (service.isEmpty()) {
            return;
        }
        Map<String, String> labels = containerLabels == null ? null : containerLabels.get();
        if (labels == null || !(service.get().equals(labels.get(MEMBER_LABEL))
                || service.get().equals(labels.get(PUBLISHER_LABEL)))) {
            throw new IllegalArgumentException("Docker network " + network + " is Floci's network for "
                    + service.get() + "'s backing containers, which trust every connection that reaches them; "
                    + container + " may not join it. Name another network for it.");
        }
    }

    /**
     * The service {@code network} backs, or empty for any other network, read from its labels once per name or id.
     * A network Docker does not know is not kept, since one of the name may be made later. When its labels cannot be
     * read, a name shaped like a backend network's is taken for one, so the join is refused rather than let through.
     */
    private static Optional<String> serviceOf(DockerClient docker, String network) {
        Optional<String> known = SERVICE_OF_NETWORK.get(network);
        if (known != null) {
            return known;
        }
        Network inspected;
        try {
            inspected = docker.inspectNetworkCmd().withNetworkId(network).exec();
        } catch (NotFoundException missing) {
            return Optional.empty();
        } catch (RuntimeException unreadable) {
            return BACKEND_NAME.matcher(network).find() ? Optional.of("an unknown service") : Optional.empty();
        }
        Map<String, String> labels = inspected == null ? null : inspected.getLabels();
        Optional<String> service = isBackendNetwork(labels)
                ? Optional.ofNullable(labels.get(ContainerStorageHelper.SERVICE_LABEL)).filter(s -> !s.isBlank())
                        .or(() -> Optional.of("an unknown service"))
                : Optional.empty();
        if (inspected != null) {
            SERVICE_OF_NETWORK.put(network, service);
            if (inspected.getId() != null) {
                SERVICE_OF_NETWORK.put(inspected.getId(), service);
            }
        }
        return service;
    }

    private static void register(String network, String service) {
        SERVICE_OF_NETWORK.put(network, Optional.of(service));
    }

    /**
     * Floci's own container when Floci runs in one that can join networks, so not on host networking; empty natively.
     *
     * @param service when set, the service whose network {@code network} Floci is about to join, which fails when
     *     Floci runs in a container Docker does not know: the backend would land on a network Floci is not on, and
     *     every connection to it would time out
     */
    private Optional<String> attachingContainer(String service, String network) {
        if (!containerDetector.isRunningInContainer()) {
            return Optional.empty();
        }
        Optional<String> id = currentContainer.resolveContainerId().filter(value -> !value.isBlank());
        if (id.isEmpty()) {
            return unknownContainer(service, network, "Floci could not read its container's id");
        }
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(id.get()).exec();
            HostConfig hostConfig = inspect.getHostConfig();
            return hostConfig != null && "host".equals(hostConfig.getNetworkMode()) ? Optional.empty() : id;
        } catch (NotFoundException e) {
            return unknownContainer(service, network, "Docker has no container " + id.get());
        }
    }

    private static Optional<String> unknownContainer(String service, String network, String reason) {
        if (service == null) {
            return Optional.empty();
        }
        throw new IllegalStateException("Floci runs in a container, but " + reason + ", so it cannot join " + service
                + "'s backend network " + network + " to reach the service's backing containers. Leave the container's"
                + " hostname as Docker sets it, which is how Floci finds its own container, or name a network Floci is"
                + " on in " + service + "'s docker-network setting.");
    }

    private static Network inspect(DockerClient docker, String name) {
        try {
            return docker.inspectNetworkCmd().withNetworkId(name).exec();
        } catch (NotFoundException e) {
            return null;
        }
    }

    private void requireOwned(Network existing, String service) {
        Map<String, String> labels = existing.getLabels() == null ? Map.of() : existing.getLabels();
        boolean owned = ContainerStorageHelper.ownerIdentity(config)
                .equals(labels.get(ContainerStorageHelper.OWNER_LABEL));
        if (!owned || !isBackendNetwork(labels) || !service.equals(labels.get(ContainerStorageHelper.SERVICE_LABEL))) {
            throw new IllegalStateException("Docker network " + existing.getName() + " exists, but this Floci did not "
                    + "make it for " + service + "'s backing containers, so they are not placed on it. Remove it if it "
                    + "is not needed, set floci.docker.resource-namespace so this Floci uses names of its own, or name "
                    + "a network in " + settingOwner(service) + "'s docker-network setting.");
        }
    }

    /**
     * The service whose {@code docker-network} setting does without {@code service}'s network, a publishing one's too.
     */
    private static String settingOwner(String service) {
        return service.endsWith(PUBLISHING_SUFFIX)
                ? service.substring(0, service.length() - PUBLISHING_SUFFIX.length()) : service;
    }

    /**
     * {@code existing}, still usable, or {@code null} once removed for recreation. A network whose {@code Internal}
     * flag is not what this mode wants is recreated when nothing but Floci is on it. Floci leaves it first, and its
     * listeners are told before the network goes and again once Floci is on the new one. Still in use, an internal
     * network found by Floci running natively fails the start (a published port needs a routed network), and a routed
     * one found by Floci in a container is used as it is: it keeps workloads off just as well.
     */
    private Network recreateIfModeChanged(DockerClient docker, Network existing, String service, boolean internal,
                                          Optional<String> flociContainer) {
        boolean isInternal = Boolean.TRUE.equals(existing.getInternal());
        if (isInternal == internal) {
            return existing;
        }
        Map<String, Network.ContainerNetworkConfig> endpoints =
                existing.getContainers() == null ? Map.of() : existing.getContainers();
        boolean onlyFloci = endpoints.keySet().stream().allMatch(id -> flociContainer.map(id::equals).orElse(false));
        if (!onlyFloci) {
            if (isInternal) {
                throw new IllegalStateException("Docker network " + existing.getName() + " is internal, as Floci makes"
                        + " it in a container, but Floci now runs natively and publishes " + service + "'s backends on"
                        + " the host's loopback, which an internal network cannot carry. Containers are still on it: "
                        + endpoints.keySet() + ". Remove them and the network.");
            }
            LOG.warnv("Docker network {0} is routed, as Floci makes it natively; containers are still on it, so it is"
                    + " kept as it is. It still keeps workloads off {1}''s backends.", existing.getName(), service);
            return existing;
        }
        if (!endpoints.isEmpty()) {
            docker.disconnectFromNetworkCmd().withNetworkId(existing.getName())
                    .withContainerId(flociContainer.get()).withForce(true).exec();
            currentContainer.membershipChanged();
        }
        docker.removeNetworkCmd(existing.getName()).exec();
        LOG.infov("Removed Docker network {0} to make it {1}", existing.getName(), internal ? "internal" : "routed");
        return null;
    }

    private void create(DockerClient docker, String name, String service, boolean internal,
                        Map<String, String> options) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.put(ContainerStorageHelper.SERVICE_LABEL, service);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        try {
            docker.createNetworkCmd().withName(name).withDriver("bridge").withInternal(internal).withOptions(options)
                    .withLabels(ContainerStorageHelper.CONTAINER_LABEL_ALIASES.withLegacyAliases(labels)).exec();
        } catch (DockerException e) {
            String message = String.valueOf(e.getMessage());
            if (message.contains("non-overlapping") || message.contains("address pool")) {
                throw new IllegalStateException("Docker has no address range left for " + service + "'s backend "
                        + "network " + name + ": " + message + ". Remove unused Docker networks, widen the daemon's "
                        + "default-address-pools, or name an existing network in " + settingOwner(service)
                        + "'s docker-network setting.", e);
            }
            throw e;
        }
        // Its containers' first connections to Floci's bridge-side listeners need no read of Docker's networks.
        DockerNetworkSubnets.PROCESS.registerCreated(docker, name);
        LOG.infov("Created Docker network {0} for {1}''s backing containers ({2})", name, service,
                internal ? "internal" : "routed");
    }

    private void joinItself(DockerClient docker, String flociContainer, String name) {
        if (lifecycleManager.networksOf(flociContainer).containsKey(name)) {
            return;
        }
        docker.connectToNetworkCmd().withNetworkId(name).withContainerId(flociContainer).exec();
        LOG.infov("Attached Floci container {0} to backend network {1}", flociContainer, name);
        currentContainer.membershipChanged();
    }

    /** Runs after every service's own teardown, which removes the backends first. */
    @Override
    public int teardownOrder() {
        return 200;
    }

    /**
     * Removes each backend network this Floci made once no backend is on it, leaving it first itself: on
     * {@code /state/reset} and at shutdown, and after a downgrade left one unused. A network still in use is kept.
     */
    @Override
    public void stopManagedContainers() {
        DockerClient docker = lifecycleManager.getDockerClient();
        List<Network> networks;
        try {
            networks = docker.listNetworksCmd()
                    .withFilter("label", List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + COMPONENT)).exec();
        } catch (RuntimeException e) {
            LOG.warnv("Could not list Floci''s backend networks to remove them: {0}", e.getMessage());
            return;
        }
        Optional<String> flociContainer = attachingContainer(null, null);
        String owner = ContainerStorageHelper.ownerIdentity(config);
        for (Network listed : networks) {
            if (listed.getLabels() == null || !owner.equals(listed.getLabels().get(ContainerStorageHelper.OWNER_LABEL))) {
                continue;
            }
            try {
                Network network = inspect(docker, listed.getName());
                if (network == null) {
                    continue;
                }
                Map<String, Network.ContainerNetworkConfig> endpoints =
                        network.getContainers() == null ? Map.of() : network.getContainers();
                boolean onlyFloci = endpoints.keySet().stream()
                        .allMatch(id -> flociContainer.map(id::equals).orElse(false));
                if (!onlyFloci) {
                    continue;
                }
                if (!endpoints.isEmpty()) {
                    docker.disconnectFromNetworkCmd().withNetworkId(network.getName())
                            .withContainerId(flociContainer.get()).withForce(true).exec();
                    currentContainer.membershipChanged();
                }
                docker.removeNetworkCmd(network.getName()).exec();
                ensured.remove(network.getName());
                LOG.infov("Removed backend network {0}", network.getName());
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove backend network {0}: {1}", listed.getName(), e.getMessage());
            }
        }
    }

    /** For tests: forgets the networks looked up, as a new process would. */
    static void forgetLookups() {
        SERVICE_OF_NETWORK.clear();
    }
}
