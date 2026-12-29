package io.floci.aws.services.cloudformation;

import java.util.Map;

/** What the instances an operation deploys override of their stack set's parameters. */
@FunctionalInterface
public interface InstanceOverrides {

    /**
     * What the instance in {@code account} and {@code region} is to override, of which it overrides {@code present} so
     * far, nothing where it isn't there yet.
     */
    Map<String, String> of(String account, String region, Map<String, String> present);
}
