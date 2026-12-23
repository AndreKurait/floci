package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Lets go of the layer versions that functions keep and that no function has any more, once the storage is loaded: a
 * purge of an account that a restart interrupted may have left a deleted version of another account, or the account
 * as one it is kept for, that only its functions held. A bean of its own rather than {@link LambdaLayerService}, so
 * the lifecycle reading its order does not create the service ahead of the storage load.
 */
@ApplicationScoped
public class LambdaKeptLayerVersionsStartupHook implements StartupHook {

    private static final Logger LOG = Logger.getLogger(LambdaKeptLayerVersionsStartupHook.class);

    private final EmulatorConfig config;
    private final LambdaLayerService layerService;

    @Inject
    public LambdaKeptLayerVersionsStartupHook(EmulatorConfig config, LambdaLayerService layerService) {
        this.config = config;
        this.layerService = layerService;
    }

    @Override
    public String startupHookName() {
        return "Lambda kept layer versions";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 45;
    }

    @Override
    public void onStartup() {
        if (!config.services().lambda().enabled()) {
            return;
        }
        try {
            layerService.releaseUnheldVersions(null);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not let go of the layer versions that no function has; the next start tries again");
        }
    }
}
