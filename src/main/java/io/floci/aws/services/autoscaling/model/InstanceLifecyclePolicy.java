package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The {@code InstanceLifecyclePolicy} member of CreateAutoScalingGroup, UpdateAutoScalingGroup and the
 * {@code AutoScalingGroup} shape. Its one retention trigger says whether an instance whose termination
 * lifecycle hook is abandoned is kept ({@code retain}) or terminated ({@code terminate}). Floci stores
 * and returns it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class InstanceLifecyclePolicy {

    private String terminateHookAbandon;

    public InstanceLifecyclePolicy() {}

    public InstanceLifecyclePolicy(String terminateHookAbandon) {
        this.terminateHookAbandon = terminateHookAbandon;
    }

    public String getTerminateHookAbandon() { return terminateHookAbandon; }
    public void setTerminateHookAbandon(String v) { this.terminateHookAbandon = v; }
}
