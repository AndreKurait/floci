package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.NetworksUnreadable;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where {@link EksPodIdentityServer} listens: only where the nodes' Pod Identity forwards reach Floci, whatever the
 * API's host is. A configured {@code floci.services.eks.pod-identity-host} is the one address, with the consent an
 * address outside loopback needs. Unset, the addresses are loopback, where Docker Desktop delivers
 * {@code host.docker.internal}; the {@code docker0} bridge address, where {@code host-gateway} points on Linux;
 * Floci's own address on each Docker network it is on, when it runs in a container, followed as it joins and leaves
 * them; and the Docker host override when it is an address of this host. Never a wildcard, and not the API's host as
 * such, which is bound only when it is one of those: only containers call this server, and the port is published
 * nowhere.
 */
@ApplicationScoped
public class EksPodIdentityBindAddresses {

    private static final Logger LOG = Logger.getLogger(EksPodIdentityBindAddresses.class);
    static final String LOOPBACK = "127.0.0.1";

    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final DockerBridgeAddress dockerBridge;
    private final CurrentContainerNetworkResolver currentContainer;
    private final Predicate<String> hostAddress;

    @Inject
    public EksPodIdentityBindAddresses(EmulatorConfig config, ContainerDetector containerDetector,
                                       DockerBridgeAddress dockerBridge,
                                       CurrentContainerNetworkResolver currentContainer) {
        this(config, containerDetector, dockerBridge, currentContainer, NetworkExposureGuard::isAddressOfThisHost);
    }

    /**
     * {@code currentContainer}, when not null, gives Floci's address on each Docker network it is on, and
     * {@code hostAddress} tells whether an IP literal is assigned to one of this host's interfaces.
     */
    EksPodIdentityBindAddresses(EmulatorConfig config, ContainerDetector containerDetector,
                                DockerBridgeAddress dockerBridge, CurrentContainerNetworkResolver currentContainer,
                                Predicate<String> hostAddress) {
        this.config = config;
        this.containerDetector = containerDetector;
        this.dockerBridge = dockerBridge;
        this.currentContainer = currentContainer;
        this.hostAddress = hostAddress;
    }

    /**
     * The resolver to watch for Floci joining Docker networks, whose addresses {@link #resolve} then gains: always in
     * a container, also with the API on a wildcard; null for a configured host or outside a container.
     */
    CurrentContainerNetworkResolver membershipSource() {
        return explicitHost().isEmpty() && containerDetector.isRunningInContainer() ? currentContainer : null;
    }

    /** Whether the operator configured the one address, which is then theirs to guard. */
    boolean configured() {
        return explicitHost().isPresent();
    }

    /**
     * The addresses to listen on, without repeats.
     *
     * @throws NetworksUnreadable when Docker cannot tell which networks Floci is on, carrying the other addresses
     * @throws IllegalStateException when the configured host is malformed, or outside loopback without consent
     */
    public List<String> resolve() {
        Optional<String> explicit = explicitHost();
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireListenerConsent(explicit.get(), "EKS Pod Identity server",
                    "floci.services.eks.pod-identity-host", "FLOCI_SERVICES_EKS_POD_IDENTITY_HOST", config.security());
            return List.of(NetworkExposureGuard.unbracket(explicit.get()));
        }
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(LOOPBACK);
        dockerBridge.resolve().ifPresent(addresses::add);
        IllegalStateException unreadable = null;
        if (containerDetector.isRunningInContainer()) {
            try {
                addresses.addAll(ownContainerAddresses());
            } catch (IllegalStateException e) {
                unreadable = e;
            }
        }
        hostOverride().filter(override -> !addresses.contains(override)).ifPresent(addresses::add);
        if (unreadable != null) {
            throw new NetworksUnreadable(List.copyOf(addresses), unreadable);
        }
        return List.copyOf(addresses);
    }

    private Optional<String> explicitHost() {
        return config.services().eks().podIdentityHost().map(String::strip).filter(host -> !host.isEmpty());
    }

    /**
     * Floci's addresses on its Docker networks that this host holds.
     *
     * @throws IllegalStateException when Docker cannot inspect Floci's container
     */
    private List<String> ownContainerAddresses() {
        if (currentContainer == null) {
            return List.of();
        }
        Collection<String> byNetwork = currentContainer.resolveListenerAddresses().values();
        return byNetwork.stream()
                .map(address -> address == null ? "" : address.strip())
                .filter(NetworkExposureGuard::isIpLiteral)
                .filter(address -> !NetworkExposureGuard.isWildcard(address))
                .filter(hostAddress)
                .toList();
    }

    /**
     * The Docker host override when nodes reach Floci at an address of this host. One that is not an IP address, a
     * wildcard or not this host's is reached through another address, and one outside loopback needs consent.
     */
    private Optional<String> hostOverride() {
        Optional<String> override = config.docker().hostOverride().map(String::strip)
                .filter(NetworkExposureGuard::isIpLiteral)
                .filter(address -> !NetworkExposureGuard.isWildcard(address));
        if (override.isEmpty() || NetworkExposureGuard.isLoopback(override.get())) {
            return override;
        }
        String address = override.get();
        if (!hostAddress.test(address)) {
            return Optional.empty();
        }
        if (!config.security().allowUnsafeNetworkExposure()) {
            LOG.warnv("EKS Pod Identity server does not listen on the Docker host override {0}: it is not a loopback"
                    + " address. Set floci.security.allow-unsafe-network-exposure"
                    + " (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE) to true to allow it.", address);
            return Optional.empty();
        }
        return override;
    }
}
