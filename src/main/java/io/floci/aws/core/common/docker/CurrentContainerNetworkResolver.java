package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerClients;
import io.floci.core.docker.NetworkOwnership;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * AWS network-membership notifications and address discovery over the shared resolver. The qualified superclass
 * name distinguishes this emulator-owned extension; identity and port resolution stay in core.
 * The selected alternative also serves injection points typed as the shared resolver.
 *
 * <p>The network the containers Floci launches join is named before core selects one: the network
 * {@code floci.docker.network} names, by name or id, and nothing else when Floci is not on it; otherwise the
 * network Floci's container was created on, which stays the choice however many networks Floci joins as it runs
 * (an EC2 VPC's, a cluster's). Core's selection, a network Floci did not make before one it made, decides only
 * when neither names a network Floci is on.
 */
@Alternative
@Priority(1)
@ApplicationScoped
public class CurrentContainerNetworkResolver extends io.floci.core.docker.CurrentContainerNetworkResolver {

    private static final Logger LOG = Logger.getLogger(CurrentContainerNetworkResolver.class);

    private final DockerClients dockerClients;
    private final ContainerDetector containerDetector;
    /** The network {@code floci.docker.network} names, null when it names none. */
    private final String configuredNetwork;
    private final List<Runnable> membershipListeners = new CopyOnWriteArrayList<>();
    /** Which network launched containers join, once Docker has answered; a failed lookup is asked again. */
    private volatile Selection selection;

    /** Used only to construct the CDI client proxy; calls delegate to the injected instance. */
    protected CurrentContainerNetworkResolver() {
        this((DockerClients) null, null, null, null);
    }

    @Inject
    public CurrentContainerNetworkResolver(DockerClients dockerClients, ContainerDetector containerDetector,
                                           NetworkOwnership networkOwnership, EmulatorConfig config) {
        super(dockerClients, containerDetector, networkOwnership);
        this.dockerClients = dockerClients;
        this.containerDetector = containerDetector;
        this.configuredNetwork = config == null ? null
                : config.docker().network().filter(name -> !name.isBlank()).orElse(null);
    }

    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector,
                                           NetworkOwnership networkOwnership) {
        this(() -> dockerClient, containerDetector, networkOwnership, null);
    }

    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector) {
        this(dockerClient, containerDetector, new AwsNetworkOwnership());
    }

    /** A resolver that takes the network {@code config} names for the one launched containers join. */
    public CurrentContainerNetworkResolver(DockerClient dockerClient, ContainerDetector containerDetector,
                                           EmulatorConfig config) {
        this(() -> dockerClient, containerDetector, new AwsNetworkOwnership(), config);
    }

    @Override
    public Optional<String> resolveNetworkName() {
        Selection selected = selection();
        return selected.core() ? super.resolveNetworkName() : selected.network().map(Attachment::name);
    }

    @Override
    public Optional<String> resolveContainerIp() {
        Selection selected = selection();
        return selected.core() ? super.resolveContainerIp() : selected.network().map(Attachment::ipAddress);
    }

    /**
     * The configured network, else the one Floci's container was created on, else core's choice. Kept once Docker
     * has answered with a network or with none to name: the creation network never changes. Not kept while Floci
     * is not on the configured network or its container cannot be inspected, so the next call asks again.
     */
    private Selection selection() {
        Selection decided = selection;
        if (decided != null) {
            return decided;
        }
        if (!containerDetector.isRunningInContainer()) {
            return Selection.CORE;
        }
        String containerId = currentContainerId();
        if (containerId.isBlank()) {
            return Selection.CORE;
        }
        InspectContainerResponse inspect;
        try {
            inspect = dockerClients.client().inspectContainerCmd(containerId).exec();
        } catch (Exception e) {
            LOG.debugv("Could not inspect current Docker container {0}: {1}", containerId, e.getMessage());
            return Selection.NONE;
        }
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings() == null
                ? null : inspect.getNetworkSettings().getNetworks();
        if (networks == null || networks.isEmpty()) {
            return Selection.NONE;
        }
        if (configuredNetwork != null) {
            Optional<Attachment> configured = namedNetwork(networks, configuredNetwork);
            return configured.isPresent() ? keep(new Selection(false, configured)) : Selection.NONE;
        }
        String creationNetwork = inspect.getHostConfig() == null ? null : inspect.getHostConfig().getNetworkMode();
        Optional<Attachment> created = namedNetwork(networks,
                "default".equals(creationNetwork) ? "bridge" : creationNetwork);
        return keep(created.isPresent() ? new Selection(false, created) : Selection.CORE);
    }

    private Selection keep(Selection decided) {
        decided.network().ifPresent(network -> LOG.infov(
                "Detected current Docker network for spawned containers: {0} ({1})",
                network.name(), network.ipAddress()));
        selection = decided;
        return decided;
    }

    private static Optional<Attachment> namedNetwork(Map<String, ContainerNetwork> networks, String selection) {
        if (selection == null) {
            return Optional.empty();
        }
        return networks.entrySet().stream()
                .filter(entry -> isUsable(entry.getValue()))
                .filter(entry -> selection.equals(entry.getKey()) || selection.equals(entry.getValue().getNetworkID()))
                .map(entry -> new Attachment(entry.getKey(), entry.getValue().getIpAddress()))
                .findFirst();
    }

    private static boolean isUsable(ContainerNetwork network) {
        return network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank();
    }

    /**
     * Floci's address on every Docker network it is on, read fresh after network membership changes.
     *
     * @throws IllegalStateException when Docker cannot inspect the container, so callers do not treat a failed
     *     lookup as an empty set of addresses
     */
    public Map<String, String> resolveContainerAddresses() {
        if (!containerDetector.isRunningInContainer()) {
            return Map.of();
        }
        String containerId = currentContainerId();
        if (containerId.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, ContainerNetwork> networks = dockerClients.client().inspectContainerCmd(containerId).exec()
                    .getNetworkSettings().getNetworks();
            Map<String, String> addresses = new LinkedHashMap<>();
            if (networks != null) {
                networks.forEach((name, network) -> {
                    if (network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                        addresses.put(name, network.getIpAddress());
                    }
                });
            }
            return addresses;
        } catch (Exception e) {
            throw new IllegalStateException("Could not inspect Floci's Docker container " + containerId
                    + " for its network addresses: " + e.getMessage(), e);
        }
    }

    /** Runs the listener when Floci joins or leaves a Docker network. */
    public void onMembershipChange(Runnable listener) {
        membershipListeners.add(listener);
    }

    public void removeMembershipListener(Runnable listener) {
        membershipListeners.remove(listener);
    }

    /** Called by the components which connect or disconnect Floci's own container. */
    public void membershipChanged() {
        for (Runnable listener : membershipListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                LOG.warnv(e, "A listener for Floci''s network membership failed: {0}", e.getMessage());
            }
        }
    }

    // The core resolver's package-private lookup is not a hook for this strict AWS address inspection.
    protected String currentContainerId() {
        try {
            return Files.readString(Path.of("/etc/hostname")).trim();
        } catch (Exception e) {
            LOG.debugv("Could not read the current Docker container hostname: {0}", e.getMessage());
            return "";
        }
    }

    /** A network Floci's container is on, with Floci's address there. */
    private record Attachment(String name, String ipAddress) {
    }

    /** The network launched containers join: a named one, none, or ({@code core}) the one core selects. */
    private record Selection(boolean core, Optional<Attachment> network) {
        private static final Selection CORE = new Selection(true, Optional.empty());
        private static final Selection NONE = new Selection(false, Optional.empty());
    }
}
