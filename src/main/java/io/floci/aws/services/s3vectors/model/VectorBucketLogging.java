package io.floci.aws.services.s3vectors.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** Where the server access logs of a vector bucket go, partitioned by {@code EventTime} or {@code DeliveryTime}. */
@RegisterForReflection
public record VectorBucketLogging(String targetBucket, String targetPrefix, String partitionDateSource) {
}
