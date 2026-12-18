package io.floci.aws.services.emrcontainers;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by EMR on EKS. */
public enum EmrContainersResourceType implements ArnResourcePrefix {
    VIRTUAL_CLUSTER("/virtualclusters/"),
    JOB_RUN("/jobruns/"),
    ENDPOINT("/endpoints/"),
    JOB_TEMPLATE("/jobtemplates/"),
    SECURITY_CONFIGURATION("/securityconfigurations/");

    private final String prefix;

    EmrContainersResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
