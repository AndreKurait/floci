package io.floci.aws.services.ec2.net;

import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Makes the {@link Ec2ControlNetwork} ready after the EC2 metadata server starts, which listens on it, and right before
 * the EC2 instances are restored, which are told where they reach Floci there. A bean of its own, so the lifecycle
 * reading its order does not create the network's service early.
 */
@ApplicationScoped
public class Ec2ControlNetworkStartupHook implements StartupHook {

    private final Ec2ControlNetwork network;

    @Inject
    public Ec2ControlNetworkStartupHook(Ec2ControlNetwork network) {
        this.network = network;
    }

    @Override
    public String startupHookName() {
        return "EC2 control network";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 144;
    }

    @Override
    public void onStartup() {
        network.onStartup();
    }
}
