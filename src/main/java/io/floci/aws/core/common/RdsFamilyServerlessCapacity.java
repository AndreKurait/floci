package io.floci.aws.core.common;

/**
 * The checks of a {@code ServerlessV2ScalingConfiguration} that DocumentDB and Neptune clusters share, with the
 * faults a live account answers with.
 */
public final class RdsFamilyServerlessCapacity {

    private RdsFamilyServerlessCapacity() {
    }

    /**
     * Refuses the capacities a cluster would have after a request; null is one it has not.
     *
     * @param lowest  the smallest capacity of the engine's serverless platform
     * @param highest the largest
     */
    public static void require(Double minimum, Double maximum, double lowest, double highest) {
        if (minimum != null && maximum != null && minimum > maximum) {
            throw invalid("Serverless v2 minimum capacity must be less than or equal to maximum capacity");
        }
        requireCapacity(minimum, lowest, highest);
        requireCapacity(maximum, lowest, highest);
    }

    private static void requireCapacity(Double capacity, double lowest, double highest) {
        if (capacity == null) {
            return;
        }
        // written so that NaN is out of range
        if (!(capacity >= lowest && capacity <= highest)) {
            throw invalid("Serverless v2 capacity value " + capacity + " is not valid. The valid scaling range for"
                    + " this cluster is " + lowest + " to " + highest + ". To change the cluster's scaling range,"
                    + " use the ModifyDBCluster call.");
        }
        if (Math.rint(capacity * 2) != capacity * 2) {
            throw invalid("Serverless v2 capacity value " + capacity + " is not valid. It must be a multiple of 0.5.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
