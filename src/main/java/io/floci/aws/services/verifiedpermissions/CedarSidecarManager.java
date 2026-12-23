package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * The Cedar 4 sidecar used by Amazon Verified Permissions: the {@code floci/floci-sidecar-cedar} image.
 *
 * <p>It answers whoever reaches it, so a managed sidecar joins Verified Permissions' own backend network
 * ({@link BackendNetworks}), which only it and Floci are on, never the network Lambda functions, ECS tasks or EC2
 * instances share, and its port never leaves the host: Floci running natively reaches it on the host's loopback, and
 * Floci in a container on that network, where the port is exposed and published nowhere.
 */
@ApplicationScoped
public class CedarSidecarManager extends FlociSidecarManager {
    static final String IMAGE_ENV = "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_URL";
    static final Sidecar SIDECAR = new Sidecar("cedar", "Cedar", 8180, IMAGE_ENV, URL_ENV);
    static final String SERVICE = "verifiedpermissions";

    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final BackendNetworks backendNetworks;

    @Inject
    public CedarSidecarManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               EmulatorConfig config,
                               ObjectMapper objectMapper,
                               BackendNetworks backendNetworks) {
        super(SIDECAR, containerBuilder, lifecycleManager, config, objectMapper);
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.backendNetworks = backendNetworks;
    }

    @Override
    protected String image() {
        return config.services().verifiedpermissions().cedarImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().verifiedpermissions().cedarUrl();
    }

    /** Floci running natively with its Docker daemon reached over SSH cannot reach a remote host's loopback. */
    @Override
    protected void beforeStart() {
        if (lifecycleManager.loopbackPortsOutOfReach()) {
            throw new IllegalStateException("The Cedar sidecar's port is published on the Docker host's loopback"
                    + " only, which Floci, running natively with its Docker daemon reached over SSH, cannot reach;"
                    + " set " + URL_ENV + " to a sidecar Floci can reach");
        }
    }

    /**
     * Verified Permissions' backend network, with the backend network's member label. Floci running natively reaches
     * the sidecar on the host's loopback; in a container, on that network, where the port is exposed and published
     * nowhere.
     */
    @Override
    protected ContainerBuilder.Builder place(ContainerBuilder.Builder container, int port) {
        container.withLabels(BackendNetworks.memberLabels(SERVICE))
                .withNetworkMode(backendNetworks.network(SERVICE));
        if (backendNetworks.exposesOnlyToItsNetwork()) {
            return container.withExposedPort(port);
        }
        return container.withLoopbackPortBinding(port, 0);
    }
}
