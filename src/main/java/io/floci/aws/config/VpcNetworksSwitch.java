package io.floci.aws.config;

/**
 * Whether VPCs have Docker networks of their own, for code that serves any service and so reads no service's settings.
 */
public final class VpcNetworksSwitch {

    private VpcNetworksSwitch() {
    }

    /** True where {@code config} says nothing about them, as in a test that builds none: the stricter reading. */
    public static boolean on(EmulatorConfig config) {
        if (config == null || config.services() == null || config.services().ec2() == null
                || config.services().ec2().vpcNetworks() == null) {
            return true;
        }
        return config.services().ec2().vpcNetworks().enabled() && !config.services().ec2().mock();
    }
}
