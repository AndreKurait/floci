package io.floci.aws.services.ce;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CostAnomalyResourceType implements ArnResourcePrefix {
    MONITOR("anomalymonitor/"),
    SUBSCRIPTION("anomalysubscription/");

    private final String prefix;

    CostAnomalyResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
