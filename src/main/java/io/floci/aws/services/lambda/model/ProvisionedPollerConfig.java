package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The provisioned mode of an event source mapping: how many event pollers it keeps and may grow to, and for a Kafka
 * source the group it shares them with, or {@code null}. Floci stores and returns it; its pollers do not scale.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ProvisionedPollerConfig {

    private int minimumPollers;
    private int maximumPollers;
    private String pollerGroupName;

    public ProvisionedPollerConfig() {
    }

    public ProvisionedPollerConfig(int minimumPollers, int maximumPollers, String pollerGroupName) {
        this.minimumPollers = minimumPollers;
        this.maximumPollers = maximumPollers;
        this.pollerGroupName = pollerGroupName;
    }

    public int getMinimumPollers() {
        return minimumPollers;
    }

    public void setMinimumPollers(int minimumPollers) {
        this.minimumPollers = minimumPollers;
    }

    public int getMaximumPollers() {
        return maximumPollers;
    }

    public void setMaximumPollers(int maximumPollers) {
        this.maximumPollers = maximumPollers;
    }

    public String getPollerGroupName() {
        return pollerGroupName;
    }

    public void setPollerGroupName(String pollerGroupName) {
        this.pollerGroupName = pollerGroupName;
    }
}
