package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The {@code AvailabilityZoneImpairmentPolicy} member of CreateAutoScalingGroup, UpdateAutoScalingGroup
 * and the {@code AutoScalingGroup} shape: whether the group takes part in zonal shift, and what its health
 * checks do for an instance in an impaired zone. Floci stores and returns it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AvailabilityZoneImpairmentPolicy {

    private Boolean zonalShiftEnabled;
    private String impairedZoneHealthCheckBehavior;

    public AvailabilityZoneImpairmentPolicy() {}

    public AvailabilityZoneImpairmentPolicy(Boolean zonalShiftEnabled, String impairedZoneHealthCheckBehavior) {
        this.zonalShiftEnabled = zonalShiftEnabled;
        this.impairedZoneHealthCheckBehavior = impairedZoneHealthCheckBehavior;
    }

    public Boolean getZonalShiftEnabled() { return zonalShiftEnabled; }
    public void setZonalShiftEnabled(Boolean v) { this.zonalShiftEnabled = v; }

    public String getImpairedZoneHealthCheckBehavior() { return impairedZoneHealthCheckBehavior; }
    public void setImpairedZoneHealthCheckBehavior(String v) { this.impairedZoneHealthCheckBehavior = v; }
}
