package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.s3.model.Bucket;

/** A bucket with the account that owns it and its Region, which code outside a request for it runs in. */
record S3OwnedBucket(String account, String region, Bucket bucket) {

    String name() {
        return bucket.getName();
    }

    String partition() {
        return AwsRegions.partitionFor(region);
    }

    String arn() {
        return S3ResourceArns.bucket(partition(), name());
    }
}
