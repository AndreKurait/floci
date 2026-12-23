package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.HttpStartedHook;
import io.floci.core.storage.StorageSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Takes up the stack operations a stopped process left unfinished once Floci is up. Creating
 * {@link CloudFormationService} does that; without this hook it waited for the first CloudFormation request, and the
 * resources of a stack that was being deleted or rolled back stayed until then.
 *
 * <p>It runs once Floci's HTTP port listens, because deleting a custom resource calls its function, which answers
 * there. The operations run on the service's own threads, so neither the start nor a later hook waits for them.
 */
@ApplicationScoped
public class CloudFormationRecoveryHook implements HttpStartedHook {

    private final EmulatorConfig config;
    private final CloudFormationService cloudFormationService;

    @Inject
    public CloudFormationRecoveryHook(EmulatorConfig config, CloudFormationService cloudFormationService) {
        this.config = config;
        this.cloudFormationService = cloudFormationService;
    }

    @Override
    public String httpStartedHookName() {
        return "CloudFormation stacks";
    }

    @Override
    public int httpStartedOrder() {
        return 20;
    }

    @Override
    public void onHttpStarted() {
        // Memory storage holds no stack from before the start.
        if (config.services().cloudformation().enabled()
                && !StorageSettings.MEMORY.equals(config.storage().mode())) {
            cloudFormationService.start();
        }
    }
}
