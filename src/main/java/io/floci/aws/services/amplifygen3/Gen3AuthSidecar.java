package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AppUiHost;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;

/**
 * The sidecar that runs the sign-in of all backends: a Node.js image with the script {@code auth-server.mjs}, which
 * installs Better Auth, the library Amplify's own runs on (Amplify User Guide, "Auth"), from the npm registry.
 *
 * <p>A managed sidecar is on the backend network of the databases ({@link BackendNetworks}), which trust their
 * connections, and never on the one that builds, servers or other workloads share. It answers whoever reaches it, so
 * Floci alone has its port.
 */
@ApplicationScoped
public class Gen3AuthSidecar extends FlociSidecarManager {

    private static final String SCRIPT = "amplifygen3/auth-server.mjs";
    static final Sidecar SIDECAR = new Sidecar("better-auth", "Better Auth", 3000,
            "FLOCI_SERVICES_AMPLIFYGEN3_AUTH_IMAGE", "FLOCI_SERVICES_AMPLIFYGEN3_AUTH_URL");

    private final EmulatorConfig config;
    private final BackendNetworks backendNetworks;
    private final EmbeddedDnsServer dns;
    private final ContainerReachableEndpoint floci;
    private final String key = AppUiHost.newSecret(new SecureRandom());

    @Inject
    public Gen3AuthSidecar(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                           EmulatorConfig config, ObjectMapper objectMapper, BackendNetworks backendNetworks,
                           EmbeddedDnsServer dns, ContainerReachableEndpoint floci) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.config = config;
        this.backendNetworks = backendNetworks;
        this.dns = dns;
        this.floci = floci;
    }

    @Override
    protected String image() {
        return config.services().amplifygen3().authImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().amplifygen3().authUrl();
    }

    /**
     * Floci as the sidecar reaches it: at Floci's address on the network of the databases once its own container is
     * there, and otherwise, as with a sidecar that the settings name, where every container does.
     */
    String flociUrl() {
        if (configuredUrl().filter(url -> !url.isBlank()).isPresent()
                || !backendNetworks.joinsBackendNetwork(Optional.empty())) {
            return floci.baseUrl();
        }
        return "http://" + flociAddress(backendNetworks.network(AmplifyGen3Service.SERVICE)) + ":" + floci.port();
    }

    private String flociAddress(String network) {
        return backendNetworks.flociAddressOn(network).orElseThrow(() -> new IllegalStateException("Floci has no address"
                + " on Amplify Gen 3's backend network " + network + " for the sign-in of the backends to reach it at"));
    }

    /**
     * On the network of the databases. That is internal when Floci's own container joins it, so the sidecar is then on
     * the service's publishing network as well, which leads to the npm registry and lets no other container in.
     */
    @Override
    protected ContainerBuilder.Builder place(ContainerBuilder.Builder container, int port) {
        String service = AmplifyGen3Service.SERVICE;
        String network = backendNetworks.network(service);
        container.withNetworkMode(network);
        if (backendNetworks.joinsBackendNetwork(Optional.empty())) {
            container.withLabels(BackendNetworks.publisherLabels(service))
                    .withJoinedNetwork(backendNetworks.publishingNetwork(service));
            if (dns.getServerIp().isPresent()) {
                // The address other containers ask Floci's DNS server at is on neither network.
                container.withResolverOnLocalAddress(flociAddress(network));
            }
        } else {
            container.withLabels(BackendNetworks.memberLabels(service));
        }
        return backendNetworks.exposesOnlyToItsNetwork() ? container.withExposedPort(port)
                : container.withLoopbackPortBinding(port, 0);
    }

    /**
     * What a request to the container has to carry, so that it takes those of Floci alone, whoever else is on its
     * networks.
     */
    String key() {
        return key;
    }

    @Override
    protected ContainerBuilder.Builder customize(ContainerBuilder.Builder container) {
        // It asks Floci's user pools for the tokens of the users who sign in with one.
        return container.withHostDockerInternalOnLinux()
                .withWorkingDir("/auth")
                .withEnv("FLOCI_KEY", key)
                .withEntrypoint(List.of("node"))
                .withCmd(List.of("--input-type=module", "-e", script()))
                .withInit();
    }

    private static String script() {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(SCRIPT)) {
            if (in == null) {
                throw new IllegalStateException(SCRIPT + " is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
