package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Set;

/** The scaling tier of a cluster's control plane. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record ControlPlaneScalingConfig(String tier) {

    public static final String STANDARD = "standard";
    public static final Set<String> TIERS = Set.of(STANDARD, "tier-xl", "tier-2xl", "tier-4xl", "tier-8xl");

    /** The tier {@code config} names: absent is {@link #STANDARD}. */
    public static String tierOf(ControlPlaneScalingConfig config) {
        return config == null || config.tier() == null ? STANDARD : config.tier();
    }
}
