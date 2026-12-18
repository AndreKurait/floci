package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where {@link EcsTaskRoleCredentialsServer} listens: only where the {@link EcsCredentialsProxy} containers forward to,
 * since the server has no authentication of its own. A configured {@code floci.services.ecs.task-role-credentials.host}
 * is the one address, with the consent an address outside loopback needs. Unset, the addresses are
 * <ul>
 *   <li>in a container, every address: a proxy reaches Floci at its address on the proxy's Docker network, which
 *   changes as Floci joins networks, and Floci publishes this port nowhere, so the container's own networks are the
 *   boundary;</li>
 *   <li>natively, never every address, but loopback, where Docker Desktop delivers {@code host.docker.internal}, the
 *   {@code docker0} bridge address, where {@code host-gateway} points on Linux, and the Docker host override when it
 *   is an address of this host, which proxies connect to instead.</li>
 * </ul>
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsBindAddresses {

    private static final Logger LOG = Logger.getLogger(EcsTaskRoleCredentialsBindAddresses.class);
    static final String LOOPBACK = "127.0.0.1";
    static final String EVERY_ADDRESS = "0.0.0.0";

    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final DockerBridgeAddress dockerBridge;
    private final Predicate<String> hostAddress;

    @Inject
    public EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, ContainerDetector containerDetector,
                                               DockerBridgeAddress dockerBridge) {
        this(config, containerDetector, dockerBridge, EcsTaskRoleCredentialsBindAddresses::isAddressOfThisHost);
    }

    /** {@code hostAddress} tells whether an IP literal is assigned to one of this host's interfaces. */
    EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, ContainerDetector containerDetector,
                                        DockerBridgeAddress dockerBridge, Predicate<String> hostAddress) {
        this.config = config;
        this.containerDetector = containerDetector;
        this.dockerBridge = dockerBridge;
        this.hostAddress = hostAddress;
    }

    /**
     * The addresses to listen on, without repeats.
     *
     * @throws IllegalStateException when the configured host is malformed, or outside loopback without consent
     */
    public List<String> resolve() {
        Optional<String> explicit = config.services().ecs().taskRoleCredentials().host()
                .map(String::strip).filter(host -> !host.isEmpty());
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireTaskCredentialsConsent(explicit.get(), config.security());
            return List.of(NetworkExposureGuard.unbracket(explicit.get()));
        }
        if (containerDetector.isRunningInContainer()) {
            return List.of(EVERY_ADDRESS);
        }
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(LOOPBACK);
        dockerBridge.resolve().ifPresent(addresses::add);
        hostOverride().filter(override -> !addresses.contains(override)).ifPresent(addresses::add);
        return List.copyOf(addresses);
    }

    /**
     * The Docker host override when proxies connect to it at an address of this host. One that is not an IP address,
     * a wildcard or not this host's is reached through another address, and one outside loopback needs consent.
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
            LOG.warnv("ECS task-role credentials server does not listen on the Docker host override {0}: it is not"
                    + " a loopback address, so anyone who can reach it could read task-role credentials. Set"
                    + " floci.security.allow-unsafe-network-exposure (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE)"
                    + " to true to allow it.", address);
            return Optional.empty();
        }
        return override;
    }

    private static boolean isAddressOfThisHost(String address) {
        try {
            return NetworkInterface.getByInetAddress(InetAddress.getByName(address)) != null;
        } catch (IOException e) {
            return false;
        }
    }
}
