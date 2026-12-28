package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Set;

/** The encryption control an account asks for in all its VPCs of a Region; {@code unmanaged} leaves each its own. */
@RegisterForReflection
public record AccountVpcEncryptionControl(String mode, String state, Set<VpcEncryptionExclusion> exclusions,
                                          Instant lastUpdateTimestamp) {

    public static final String UNMANAGED = "unmanaged";
    public static final String ATTEMPT_MONITOR = "attempt-monitor";
    public static final String ATTEMPT_ENFORCE = "attempt-enforce";
    public static final String DEFAULT_STATE = "default-state";

    public AccountVpcEncryptionControl {
        exclusions = exclusions == null ? Set.of() : Set.copyOf(exclusions);
    }

    /** What an account that never set one has. */
    public static AccountVpcEncryptionControl unset() {
        return new AccountVpcEncryptionControl(UNMANAGED, DEFAULT_STATE, Set.of(), null);
    }
}
