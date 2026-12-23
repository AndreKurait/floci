package io.floci.aws.services.kinesis.model;

import io.floci.aws.core.common.AwsException;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Arrays;

/** How an on-demand stream chooses the shard of a record. */
@RegisterForReflection
public enum RecordDistributionStrategy {
    /** Kinesis spreads the records over the open shards and ignores the partition and explicit hash key they carry. */
    AUTO,
    /** The producer's partition key, or the explicit hash key over it, chooses the shard. */
    USER_PARTITION_KEY;

    /** @return the strategy named {@code value}, or null when there is none to read */
    public static RecordDistributionStrategy of(String value) {
        if (value == null) {
            return null;
        }
        return Arrays.stream(values()).filter(strategy -> strategy.name().equals(value)).findFirst()
                .orElseThrow(() -> new AwsException("InvalidArgumentException",
                        "RecordDistributionStrategy must be AUTO or USER_PARTITION_KEY, got: " + value, 400));
    }
}
