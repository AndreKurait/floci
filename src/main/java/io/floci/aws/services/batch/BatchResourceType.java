package io.floci.aws.services.batch;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes defined by BATCH for ARN creation and recognition. */
public enum BatchResourceType implements ArnResourcePrefix {
    COMPUTE_ENVIRONMENT("compute-environment/"),
    JOB_QUEUE("job-queue/"),
    JOB_DEFINITION("job-definition/"),
    JOB("job/"),
    SCHEDULING_POLICY("scheduling-policy/"),
    CONSUMABLE_RESOURCE("consumable-resource/");

    private final String prefix;

    BatchResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
