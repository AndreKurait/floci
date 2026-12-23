package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** Whether ARC zonal shift is enabled for a cluster. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record ZonalShiftConfig(Boolean enabled) {

    /** Whether {@code config} enables zonal shift: absent, or not enabled, is off. */
    public static boolean zonalShiftOn(ZonalShiftConfig config) {
        return config != null && Boolean.TRUE.equals(config.enabled());
    }
}
