package io.floci.aws.services.autoscaling.model;

import java.util.ArrayList;
import java.util.List;

/**
 * The optional members that {@code CreateAutoScalingGroup} and {@code UpdateAutoScalingGroup}
 * share and that {@code DescribeAutoScalingGroups} echoes back.
 *
 * <p>Carried as one object rather than more positional parameters on
 * {@code AutoScalingService.createAutoScalingGroup}, whose argument list is already long.
 *
 * <p>A {@code null} component means the request did not set the member. On update that means
 * "leave the stored value alone", which is UpdateAutoScalingGroup's partial-update behaviour for
 * every other member.
 *
 * <p>Two members carry a removal sentinel. Botocore documents {@code -1} as the value that removes
 * a previously set {@code DefaultInstanceWarmup}, and {@code -1} on the percentages of
 * {@code InstanceMaintenancePolicy} as the value that clears that policy. Both clear the stored
 * value instead of storing -1.
 *
 * <p>{@code availabilityZoneIds} is resolved to zone names by the service before the group is stored.
 */
public record AsgOptionalFields(String desiredCapacityType,
                                Boolean capacityRebalance,
                                Integer maxInstanceLifetime,
                                Integer defaultInstanceWarmup,
                                String serviceLinkedRoleArn,
                                InstanceMaintenancePolicy instanceMaintenancePolicy,
                                AvailabilityZoneDistribution availabilityZoneDistribution,
                                CapacityReservationSpecification capacityReservationSpecification,
                                String placementGroup,
                                Boolean newInstancesProtectedFromScaleIn,
                                String deletionProtection,
                                String context,
                                List<String> availabilityZoneIds,
                                AvailabilityZoneImpairmentPolicy availabilityZoneImpairmentPolicy,
                                InstanceLifecyclePolicy instanceLifecyclePolicy) {

    public static final int DEFAULT_INSTANCE_WARMUP_REMOVAL_SENTINEL = -1;

    private static final AsgOptionalFields NONE = new AsgOptionalFields(null, null, null, null);

    public AsgOptionalFields(String desiredCapacityType,
                             Boolean capacityRebalance,
                             Integer maxInstanceLifetime,
                             Integer defaultInstanceWarmup,
                             String serviceLinkedRoleArn,
                             InstanceMaintenancePolicy instanceMaintenancePolicy,
                             AvailabilityZoneDistribution availabilityZoneDistribution,
                             CapacityReservationSpecification capacityReservationSpecification) {
        this(desiredCapacityType, capacityRebalance, maxInstanceLifetime, defaultInstanceWarmup,
                serviceLinkedRoleArn, instanceMaintenancePolicy, availabilityZoneDistribution,
                capacityReservationSpecification, null, null, null, null, null, null, null);
    }

    public AsgOptionalFields(String desiredCapacityType,
                             Boolean capacityRebalance,
                             Integer maxInstanceLifetime,
                             Integer defaultInstanceWarmup) {
        this(desiredCapacityType, capacityRebalance, maxInstanceLifetime, defaultInstanceWarmup,
                null, null, null, null);
    }

    public static AsgOptionalFields none() {
        return NONE;
    }

    /** Applies onto a freshly created group, where every absent member simply stays unset. */
    public void applyToNewGroup(AutoScalingGroup asg) {
        asg.setDesiredCapacityType(desiredCapacityType);
        asg.setCapacityRebalance(capacityRebalance);
        asg.setMaxInstanceLifetime(maxInstanceLifetime);
        asg.setDefaultInstanceWarmup(resolvedDefaultInstanceWarmup());
        asg.setServiceLinkedRoleArn(serviceLinkedRoleArn);
        asg.setInstanceMaintenancePolicy(resolvedInstanceMaintenancePolicy());
        asg.setAvailabilityZoneDistribution(availabilityZoneDistribution);
        asg.setCapacityReservationSpecification(capacityReservationSpecification);
        asg.setPlacementGroup(placementGroup);
        asg.setNewInstancesProtectedFromScaleIn(newInstancesProtectedFromScaleIn);
        asg.setDeletionProtection(deletionProtection);
        asg.setContext(context);
        asg.setAvailabilityZoneIds(availabilityZoneIds != null ? new ArrayList<>(availabilityZoneIds) : null);
        asg.setAvailabilityZoneImpairmentPolicy(availabilityZoneImpairmentPolicy);
        asg.setInstanceLifecyclePolicy(instanceLifecyclePolicy);
    }

    /** Applies onto an existing group, overwriting only the members this request set. */
    public void applyToExistingGroup(AutoScalingGroup asg) {
        if (desiredCapacityType != null) {
            asg.setDesiredCapacityType(desiredCapacityType);
        }
        if (capacityRebalance != null) {
            asg.setCapacityRebalance(capacityRebalance);
        }
        if (maxInstanceLifetime != null) {
            asg.setMaxInstanceLifetime(maxInstanceLifetime);
        }
        if (defaultInstanceWarmup != null) {
            asg.setDefaultInstanceWarmup(resolvedDefaultInstanceWarmup());
        }
        if (serviceLinkedRoleArn != null) {
            asg.setServiceLinkedRoleArn(serviceLinkedRoleArn);
        }
        if (instanceMaintenancePolicy != null) {
            asg.setInstanceMaintenancePolicy(resolvedInstanceMaintenancePolicy());
        }
        if (availabilityZoneDistribution != null) {
            asg.setAvailabilityZoneDistribution(availabilityZoneDistribution);
        }
        if (capacityReservationSpecification != null) {
            asg.setCapacityReservationSpecification(capacityReservationSpecification);
        }
        if (placementGroup != null) {
            asg.setPlacementGroup(placementGroup);
        }
        if (newInstancesProtectedFromScaleIn != null) {
            asg.setNewInstancesProtectedFromScaleIn(newInstancesProtectedFromScaleIn);
        }
        if (deletionProtection != null) {
            asg.setDeletionProtection(deletionProtection);
        }
        if (context != null) {
            asg.setContext(context);
        }
        if (availabilityZoneIds != null) {
            asg.setAvailabilityZoneIds(new ArrayList<>(availabilityZoneIds));
        }
        if (availabilityZoneImpairmentPolicy != null) {
            asg.setAvailabilityZoneImpairmentPolicy(availabilityZoneImpairmentPolicy);
        }
        if (instanceLifecyclePolicy != null) {
            asg.setInstanceLifecyclePolicy(instanceLifecyclePolicy);
        }
    }

    private Integer resolvedDefaultInstanceWarmup() {
        if (defaultInstanceWarmup != null
                && defaultInstanceWarmup == DEFAULT_INSTANCE_WARMUP_REMOVAL_SENTINEL) {
            return null;
        }
        return defaultInstanceWarmup;
    }

    private InstanceMaintenancePolicy resolvedInstanceMaintenancePolicy() {
        if (instanceMaintenancePolicy != null && instanceMaintenancePolicy.isRemoval()) {
            return null;
        }
        return instanceMaintenancePolicy;
    }
}
