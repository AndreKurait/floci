package io.floci.aws.services.kinesis.model;

import io.floci.aws.core.common.AwsException;

/**
 * The settings of a stream that only its on-demand capacity mode has.
 *
 * @param strategy            how records are spread over the shards; null leaves the default or what is stored
 * @param warmThroughputMiBps the write throughput the stream is to be ready for; null leaves it unset or as stored
 */
public record OnDemandSettings(RecordDistributionStrategy strategy, Integer warmThroughputMiBps) {

    public static final OnDemandSettings NONE = new OnDemandSettings(null, null);

    private static final String ON_DEMAND = "ON_DEMAND";
    // UpdateStreamWarmThroughput: "Scale to more than 10 GiBps for an on-demand stream" is past the default limit.
    private static final int MAX_WARM_THROUGHPUT_MIBPS = 10 * 1024;

    /** Refuses what a stream of {@code streamMode} cannot have. */
    public void requireValidFor(String streamMode) {
        boolean onDemand = ON_DEMAND.equals(streamMode);
        // USER_PARTITION_KEY is how a provisioned stream works anyway; AWS names AUTO alone as refused there.
        if (strategy == RecordDistributionStrategy.AUTO && !onDemand) {
            throw new AwsException("InvalidArgumentException", "The record distribution strategy AUTO is only"
                    + " supported for data streams with the on-demand capacity mode.", 400);
        }
        if (warmThroughputMiBps == null) {
            return;
        }
        if (!onDemand) {
            throw new AwsException("ValidationException", "Warm throughput is only supported for data streams with"
                    + " the on-demand capacity mode.", 400);
        }
        if (warmThroughputMiBps < 0) {
            throw new AwsException("InvalidArgumentException", "WarmThroughputMiBps must be at least 0, got "
                    + warmThroughputMiBps + ".", 400);
        }
        if (warmThroughputMiBps > MAX_WARM_THROUGHPUT_MIBPS) {
            throw new AwsException("LimitExceededException", "WarmThroughputMiBps of " + warmThroughputMiBps
                    + " exceeds the limit of " + MAX_WARM_THROUGHPUT_MIBPS + " MiBps per stream.", 400);
        }
    }
}
