package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;

/**
 * Listener notified when an EC2 instance is launched, when it has booted, and when it ends.
 */
public interface Ec2InstanceLaunchListener {

    void onInstanceLaunched(String accountId, String region, Instance instance);

    /**
     * The new instance runs and its user data has run, so what that sets up is there. Not told for a mocked instance,
     * which has no guest to boot.
     */
    default void onInstanceBooted(String accountId, String region, Instance instance) {
    }

    /** The instance is about to be terminated: what a service keeps for it, or runs on it, goes with it. */
    default void onInstanceTerminating(String accountId, String region, Instance instance) {
    }
}
