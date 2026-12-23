package io.floci.aws.services.efs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Removes the volume that records which access points' roots are initialized when the file systems it is about end with
 * this process, which they do in memory storage.
 */
@ApplicationScoped
public class EfsAccessPointRecord implements ContainerTeardown {

    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycleManager;

    @Inject
    public EfsAccessPointRecord(EmulatorConfig config, ContainerLifecycleManager lifecycleManager) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
    }

    /** After the containers that were never started are removed, as one of them may mount the volume. */
    @Override
    public int teardownOrder() {
        return lifecycleManager.teardownOrder() + 1;
    }

    @Override
    public void stopManagedContainers() {
        if ("memory".equals(config.storage().services().efs().mode().orElseGet(() -> config.storage().mode()))) {
            lifecycleManager.removeCreatedAccessPointState();
        }
    }
}
