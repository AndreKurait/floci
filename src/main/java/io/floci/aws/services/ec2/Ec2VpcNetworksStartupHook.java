package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Restores persisted VPC address plans before load balancers, tasks, or instances need them. */
@ApplicationScoped
public class Ec2VpcNetworksStartupHook implements StartupHook {
    private final EmulatorConfig config;
    private final Ec2Service ec2Service;

    @Inject
    public Ec2VpcNetworksStartupHook(EmulatorConfig config, Ec2Service ec2Service) {
        this.config = config;
        this.ec2Service = ec2Service;
    }

    @Override
    public String startupHookName() {
        return "EC2 VPC networks";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 15;
    }

    @Override
    public void onStartup() {
        if (config.services().ec2().enabled() && !config.services().ec2().mock()) {
            ec2Service.restoreVpcNetworks();
        }
    }
}
