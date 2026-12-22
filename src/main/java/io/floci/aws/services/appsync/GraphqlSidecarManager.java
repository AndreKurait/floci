package io.floci.aws.services.appsync;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * The GraphQL sidecar used by AppSync (issue #2917): the {@code floci/floci-sidecar-graphql} image.
 *
 * <p>A managed sidecar joins AppSync's own backend network ({@link BackendNetworks}), which only it and Floci are on,
 * never the network Lambda functions, ECS tasks or EC2 instances share. It calls Floci back for every field with a
 * resolver: when Floci's own container joins that network, at Floci's address there ({@link #callbackHost()}), which
 * Floci's API listens on only when it listens on every address; natively, and with Floci in a container on host
 * networking, at the address every container reaches Floci on.
 * {@code floci.services.appsync.graphql-docker-network} puts it on another network instead.
 */
@ApplicationScoped
public class GraphqlSidecarManager extends FlociSidecarManager {
    static final String IMAGE_ENV = "FLOCI_SERVICES_APPSYNC_GRAPHQL_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_APPSYNC_GRAPHQL_URL";
    static final Sidecar SIDECAR = new Sidecar("graphql", "GraphQL", 8181, IMAGE_ENV, URL_ENV);
    static final String SERVICE = "appsync";

    private final EmulatorConfig config;
    private final BackendNetworks backendNetworks;
    private final Supplier<String> apiHost;

    private volatile String callbackHost;

    @Inject
    public GraphqlSidecarManager(ContainerBuilder containerBuilder,
                                 ContainerLifecycleManager lifecycleManager,
                                 EmulatorConfig config,
                                 ObjectMapper objectMapper,
                                 BackendNetworks backendNetworks,
                                 Config mpConfig) {
        this(containerBuilder, lifecycleManager, config, objectMapper, backendNetworks,
                () -> NetworkExposureGuard.publicHost(mpConfig));
    }

    GraphqlSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                          EmulatorConfig config, ObjectMapper objectMapper, BackendNetworks backendNetworks,
                          Supplier<String> apiHost) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.config = config;
        this.backendNetworks = backendNetworks;
        this.apiHost = apiHost;
    }

    @Override
    protected String image() {
        return config.services().appsync().graphqlImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().appsync().graphqlUrl();
    }

    /**
     * The host the managed sidecar calls Floci back on, when it is not the one every launched container reaches Floci
     * on: Floci's address on AppSync's backend network, when Floci's own container joined it. Empty natively, with
     * Floci in a container on host networking, for a sidecar on a network {@code graphql-docker-network} names, and
     * for a pre-configured {@code graphql-url}.
     */
    public Optional<String> callbackHost() {
        return Optional.ofNullable(callbackHost);
    }

    /**
     * Refuses to start a sidecar on AppSync's backend network that could not call Floci back: Floci in a container
     * whose API listens on one address only, which is not its address on that network.
     */
    @Override
    protected void beforeStart() {
        String host = apiHost.get();
        if (flociJoins() && !NetworkExposureGuard.isWildcard(host)) {
            throw new IllegalStateException("Floci runs in a container with its API on " + host + " only, so the"
                    + " GraphQL sidecar on AppSync's backend network could not call Floci back for resolver fields."
                    + " Set floci.services.appsync.graphql-docker-network to a network Floci's API listens on, or"
                    + " floci.services.appsync.graphql-url to a GraphQL sidecar you run.");
        }
    }

    /**
     * AppSync's backend network, or the one {@code graphql-docker-network} names, with the backend network's member
     * label. Floci running natively reaches the sidecar on the host's loopback; in a container, on that network,
     * where the port is exposed and published nowhere.
     */
    @Override
    protected ContainerBuilder.Builder place(ContainerBuilder.Builder container, int port) {
        String network = backendNetworks.network(SERVICE, configuredNetwork());
        String callback = null;
        if (flociJoins()) {
            callback = backendNetworks.flociAddressOn(network).orElseThrow(() -> new IllegalStateException(
                    "Floci has no address on AppSync's backend network " + network + " for the GraphQL sidecar to"
                            + " call it back on"));
        }
        callbackHost = callback;
        container.withLabels(BackendNetworks.memberLabels(SERVICE))
                .withNetworkMode(network);
        if (backendNetworks.exposesOnlyToItsNetwork()) {
            return container.withExposedPort(port);
        }
        return container.withLoopbackPortBinding(port, 0);
    }

    @Override
    protected void forget() {
        callbackHost = null;
    }

    private Optional<String> configuredNetwork() {
        return config.services().appsync().graphqlDockerNetwork().filter(name -> !name.isBlank());
    }

    /**
     * Whether Floci joins the sidecar's network: only AppSync's own backend network, and only from a container that
     * can join networks; natively and on host networking it reaches the sidecar, and the sidecar reaches Floci,
     * through the host's routes.
     */
    private boolean flociJoins() {
        return backendNetworks.joinsBackendNetwork(configuredNetwork());
    }

    @Override
    protected ContainerBuilder.Builder customize(ContainerBuilder.Builder container) {
        // The sidecar calls Floci back for every field that has a resolver, so it needs a
        // route to the host even when the embedded DNS server is not the one answering.
        return container.withHostDockerInternalOnLinux();
    }
}
