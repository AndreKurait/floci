package io.floci.aws.services.neptune;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnUtils;

/** Resource and identifier prefixes owned by this service. */
public enum NeptuneResourceType implements ArnResourcePrefix {
    DB_INSTANCE("db:"),
    CLUSTER("cluster:"),
    CLUSTER_SNAPSHOT("cluster-snapshot:");

    private final String prefix;

    NeptuneResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }

    /** The ARN a saved resource has: Neptune's are in RDS's format, and Floci once gave them {@code neptune} there. */
    public static String savedArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "neptune") ? arn.replaceFirst(":neptune:", ":rds:") : arn;
    }
}
