package io.floci.aws.services.common.container;

import io.floci.aws.config.EmulatorConfig;

import java.util.List;

/**
 * When Floci answers the real AWS service names itself (DNS spoofing, or VPC routing of the public AWS API), a
 * workload reaches a service by its regional name as it does on AWS, so no variable names Floci's address in it.
 * An {@code AWS_ENDPOINT_URL} there would send the SDK to Floci under a name that no AWS endpoint carries. The
 * variables a function, task or guest declares itself are applied after these and are never removed.
 */
public final class WorkloadEndpointEnvironment {

    private static final List<String> EXACT = List.of("AWS_ENDPOINT_URL", "FLOCI_ENDPOINT", "FLOCI_HOSTNAME");

    private WorkloadEndpointEnvironment() {
    }

    /**
     * Whether a workload that resolves names through Floci's DNS reaches AWS services by their own names.
     *
     * @param inVpc whether the workload is attached to a VPC, where routing of the public AWS API applies
     */
    public static boolean reachesAwsByName(EmulatorConfig config, boolean inVpc) {
        return config.dns().spoofAwsEndpoints()
                || inVpc && config.network().vpcRouting().enabled() && config.network().vpcRouting().publicAwsApi();
    }

    /** Whether {@code assignment}, a {@code NAME=value} environment entry, sets one of Floci's endpoint variables. */
    public static boolean isEndpointVariable(String assignment) {
        int equals = assignment.indexOf('=');
        String name = equals < 0 ? assignment : assignment.substring(0, equals);
        return EXACT.contains(name) || name.startsWith("AWS_ENDPOINT_URL_");
    }

    /** Removes Floci's endpoint variables from {@code environment}, a list of {@code NAME=value} entries. */
    public static void strip(List<String> environment) {
        environment.removeIf(WorkloadEndpointEnvironment::isEndpointVariable);
    }
}
