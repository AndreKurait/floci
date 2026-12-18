package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Where {@link EcsTaskRoleCredentialsServer} listens: only where the {@link EcsCredentialsProxy} containers forward to,
 * since the server has no authentication of its own. A configured {@code floci.services.ecs.task-role-credentials.host}
 * is the one address, with the consent an address outside loopback needs. Unset, the addresses are
 * <ul>
 *   <li>in a container whose API listens on a wildcard, as the Docker images do, every address: a proxy reaches Floci
 *   at its address on the proxy's Docker network, which changes as Floci joins networks, and Floci publishes this
 *   port nowhere, so the container's own networks are the boundary;</li>
 *   <li>otherwise, never every address, not even with the API on a wildcard, but the addresses
 *   {@link HostListenerAddresses#relayTargets} gives: loopback, where Docker Desktop delivers
 *   {@code host.docker.internal}, the {@code docker0} bridge address, where {@code host-gateway} points on Linux,
 *   Floci's own Docker network addresses when it runs in a container, and the Docker host override when it is an
 *   address of this host. Seeming to run in a container is not enough to listen everywhere.</li>
 * </ul>
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsBindAddresses {

    static final String EVERY_ADDRESS = "0.0.0.0";
    private static final HostListenerAddresses.Listener LISTENER = new HostListenerAddresses.Listener(
            "ECS task-role credentials server", "floci.services.ecs.task-role-credentials.host",
            "FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST");

    private final EmulatorConfig config;
    private final Supplier<String> apiHost;
    private final ContainerDetector containerDetector;
    private final HostListenerAddresses hostListeners;

    @Inject
    public EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, Config mpConfig,
                                               ContainerDetector containerDetector,
                                               HostListenerAddresses hostListeners) {
        this(config, () -> NetworkExposureGuard.publicHost(mpConfig), containerDetector, hostListeners);
    }

    /** For a server built outside CDI on this host, whose API host it takes to be loopback. */
    public EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, ContainerDetector containerDetector,
                                               DockerBridgeAddress dockerBridge) {
        this(config, () -> HostListenerAddresses.LOOPBACK, containerDetector,
                new HostListenerAddresses(config, () -> HostListenerAddresses.LOOPBACK, containerDetector, dockerBridge,
                        HostListenerAddresses::isAddressOfThisHost));
    }

    /** {@code apiHost} gives the API's host; {@code hostListeners} the addresses its relays connect to. */
    EcsTaskRoleCredentialsBindAddresses(EmulatorConfig config, Supplier<String> apiHost,
                                        ContainerDetector containerDetector, HostListenerAddresses hostListeners) {
        this.config = config;
        this.apiHost = apiHost;
        this.containerDetector = containerDetector;
        this.hostListeners = hostListeners;
    }

    /**
     * The addresses to listen on, without repeats.
     *
     * @throws HostListenerAddresses.NetworksUnreadable when Docker cannot tell which networks Floci is on, carrying
     *     the other addresses
     * @throws IllegalStateException when the configured host is malformed, or outside loopback without consent
     */
    public List<String> resolve() {
        Optional<String> explicit = config.services().ecs().taskRoleCredentials().host()
                .map(String::strip).filter(host -> !host.isEmpty());
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireTaskCredentialsConsent(explicit.get(), config.security());
            return List.of(NetworkExposureGuard.unbracket(explicit.get()));
        }
        if (containerDetector.isRunningInContainer() && NetworkExposureGuard.isWildcard(apiHost.get().strip())) {
            return List.of(EVERY_ADDRESS);
        }
        return hostListeners.relayTargets(LISTENER);
    }

    /** Which connections the server serves: on the bridge side, those from a Docker network or this host. */
    public ConnectionAdmission admission() {
        return hostListeners;
    }
}
