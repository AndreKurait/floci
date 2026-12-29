package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** How a stack operation runs: its mode, STANDARD or EXPRESS, and whether one that fails is left as it is. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record DeploymentConfig(String mode, boolean disableRollback) {

    public static final String STANDARD = "STANDARD";
    public static final String EXPRESS = "EXPRESS";
}
