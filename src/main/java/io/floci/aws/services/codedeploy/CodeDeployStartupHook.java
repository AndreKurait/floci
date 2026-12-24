package io.floci.aws.services.codedeploy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Ends the deployments loaded from disk that a restart interrupted. A bean of its own rather than {@link
 * CodeDeployService}, so the lifecycle reading its order does not create the service ahead of the storage load.
 *
 * <p>It runs after the load balancer and ECS hooks: it asks ECS for the deployment's service and moves its listeners.
 */
@ApplicationScoped
public class CodeDeployStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final CodeDeployService codeDeployService;

    @Inject
    public CodeDeployStartupHook(EmulatorConfig config, CodeDeployService codeDeployService) {
        this.config = config;
        this.codeDeployService = codeDeployService;
    }

    @Override
    public String startupHookName() {
        return "CodeDeploy interrupted deployments";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 210;
    }

    @Override
    public void onStartup() {
        if (config.services().codedeploy().enabled()) {
            codeDeployService.endInterruptedDeployments();
        }
    }
}
