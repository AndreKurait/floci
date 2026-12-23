package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * floci-core's Docker host resolver, with Floci's address on the workload network on its own. Core's resolver answers
 * with the host override when one is configured; a caller that hands a container an address on the network it shares
 * with Floci needs that address whatever the override says. The qualified superclass name distinguishes this
 * emulator-owned extension; the selected alternative also serves injection points typed as the shared resolver.
 */
@Alternative
@Priority(1)
@ApplicationScoped
public class DockerHostResolver extends io.floci.core.docker.DockerHostResolver {

    private final ContainerDetector containerDetector;
    private final CurrentContainerNetworkResolver currentContainerNetworkResolver;

    /** Used only to construct the CDI client proxy; calls delegate to the injected instance. */
    protected DockerHostResolver() {
        this(null, null, null);
    }

    @Inject
    public DockerHostResolver(EmulatorConfig config, ContainerDetector containerDetector,
                              CurrentContainerNetworkResolver currentContainerNetworkResolver) {
        super(config, containerDetector, currentContainerNetworkResolver);
        this.containerDetector = containerDetector;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
    }

    public DockerHostResolver(EmulatorConfig config, ContainerDetector containerDetector) {
        this(config, containerDetector, null);
    }

    /** Address on the selected workload network, independent of a Lambda hostname override. */
    public Optional<String> resolveContainerIp() {
        return containerDetector.isRunningInContainer() && currentContainerNetworkResolver != null
                ? currentContainerNetworkResolver.resolveContainerIp() : Optional.empty();
    }
}
