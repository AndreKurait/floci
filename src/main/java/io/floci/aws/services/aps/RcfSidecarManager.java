package io.floci.aws.services.aps;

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
 * The Random Cut Forest sidecar that scores AMP's anomaly detectors: the {@code floci/floci-sidecar-rcf} image, which
 * runs AWS's random-cut-forest-by-aws library, the algorithm the AMP user guide names.
 *
 * <p>It answers whoever reaches it, so a managed sidecar joins AMP's own backend network ({@link BackendNetworks}),
 * which only AMP's backends and Floci are on, never the network Lambda functions, ECS tasks, EC2 instances or AMP's
 * scraper collectors share, and its port never leaves the host: Floci running natively reaches it on the host's
 * loopback, and Floci in a container on that network, where the port is exposed and published nowhere.
 */
@ApplicationScoped
public class RcfSidecarManager extends FlociSidecarManager {
    static final String IMAGE_ENV = "FLOCI_SERVICES_APS_RCF_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_APS_RCF_URL";
    static final Sidecar SIDECAR = new Sidecar("rcf", "Random Cut Forest", 8182, IMAGE_ENV, URL_ENV);

    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final BackendNetworks backendNetworks;

    @Inject
    public RcfSidecarManager(ContainerBuilder containerBuilder,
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
        return config.services().aps().rcfImage();
    }

    @Override
    protected Optional<String> configuredUrl() {
        return config.services().aps().rcfUrl();
    }

    /** Floci running natively with its Docker daemon reached over SSH cannot reach a remote host's loopback. */
    @Override
    protected void beforeStart() {
        if (lifecycleManager.loopbackPortsOutOfReach()) {
            throw new IllegalStateException("The Random Cut Forest sidecar's port is published on the Docker host's"
                    + " loopback only, which Floci, running natively with its Docker daemon reached over SSH, cannot"
                    + " reach; set " + URL_ENV + " to a sidecar Floci can reach");
        }
    }

    /**
     * AMP's backend network, which Cortex is on too, with the backend network's member label. Floci running natively
     * reaches the sidecar on the host's loopback; in a container, on that network, where the port is exposed and
     * published nowhere.
     */
    @Override
    protected ContainerBuilder.Builder place(ContainerBuilder.Builder container, int port) {
        container.withLabels(BackendNetworks.memberLabels(CortexSidecarManager.SERVICE))
                .withNetworkMode(backendNetworks.network(CortexSidecarManager.SERVICE));
        if (backendNetworks.exposesOnlyToItsNetwork()) {
            return container.withExposedPort(port);
        }
        return container.withLoopbackPortBinding(port, 0);
    }
}
