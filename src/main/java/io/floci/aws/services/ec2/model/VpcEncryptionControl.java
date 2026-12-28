package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Set;

/**
 * What a VPC does about unencrypted traffic: {@code monitor} it, or {@code enforce} encryption for all but what
 * {@code exclusions} names, which is empty in monitor mode. A change that could not be made leaves the mode and the
 * exclusions as they were, with the reason in {@code state} and {@code stateMessage}.
 */
@RegisterForReflection
public record VpcEncryptionControl(String vpcEncryptionControlId, String vpcId, String mode, String state,
                                   String stateMessage, Set<VpcEncryptionExclusion> exclusions) {

    public static final String MONITOR = "monitor";
    public static final String ENFORCE = "enforce";
    private static final String AVAILABLE = "available";
    public static final String SUCCEEDED = "succeeded";

    public VpcEncryptionControl {
        exclusions = exclusions == null ? Set.of() : Set.copyOf(exclusions);
    }

    public static VpcEncryptionControl monitoring(String vpcEncryptionControlId, String vpcId) {
        return new VpcEncryptionControl(vpcEncryptionControlId, vpcId, MONITOR, AVAILABLE, SUCCEEDED, Set.of());
    }

    @JsonIgnore
    public boolean isEnforced() {
        return ENFORCE.equals(mode);
    }

    public VpcEncryptionControl changed(String newMode, Set<VpcEncryptionExclusion> newExclusions) {
        return new VpcEncryptionControl(vpcEncryptionControlId, vpcId, newMode, AVAILABLE, SUCCEEDED, newExclusions);
    }

    /** Unchanged but for the note that the change to {@code wantedMode} failed for {@code reason}. */
    public VpcEncryptionControl failed(String wantedMode, String reason) {
        return new VpcEncryptionControl(vpcEncryptionControlId, vpcId, mode, wantedMode + "-failed", reason,
                exclusions);
    }

    @JsonIgnore
    public boolean isFailed() {
        return !AVAILABLE.equals(state);
    }

    /** As {@code CreateVpcEncryptionControl} answers it; it is available by the next read. */
    public VpcEncryptionControl inState(String shown) {
        return new VpcEncryptionControl(vpcEncryptionControlId, vpcId, mode, shown, shown, exclusions);
    }
}
