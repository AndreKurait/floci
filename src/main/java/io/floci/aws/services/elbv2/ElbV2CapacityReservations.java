package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.ReservedCapacity;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The Load Balancer Capacity Units (LCUs) that ModifyCapacityReservation reserves, with the limits of the Elastic Load
 * Balancing user guides. A reservation is provisioned at once. The quota of reserved units per Region, whose default is
 * 0, so that AWS reserves none before the account asks for a higher one, is not applied.
 */
final class ElbV2CapacityReservations {

    /** "you can only decrease the reserved capacity two times per day". */
    static final int DECREASES_PER_DAY = 2;
    /** "The total reservation request must be at least 100 LCU", for an Application Load Balancer. */
    private static final int APPLICATION_MINIMUM = 100;
    /** "Reserved Application Load Balancer Capacity Units (LCUs) per Application Load Balancer". */
    private static final int APPLICATION_MAXIMUM = 15_000;
    /** "at least 2,750 LCU per Availability Zone", for a Network and a Gateway Load Balancer. */
    private static final int ZONE_MINIMUM = 2_750;
    /** "Reserved Network Load Balancer Capacity Units (LCUs) per Network Load Balancer, per availability zone". */
    private static final int ZONE_MAXIMUM = 45_000;

    private ElbV2CapacityReservations() {
    }

    /**
     * The reservation of {@code balancer} once a request of {@code now} set it to {@code units}.
     *
     * @param tls whether the load balancer has a TLS listener
     * @throws AwsException when a load balancer of its type cannot have this reservation, or was given a lower one too
     *         often today
     */
    static ReservedCapacity reserve(LoadBalancer balancer, int units, boolean tls, Instant now) {
        boolean application = "application".equals(balancer.getType());
        int zones = Math.max(1, zones(balancer).size());
        int minimum = application ? APPLICATION_MINIMUM : ZONE_MINIMUM * zones;
        // The guide of the Gateway Load Balancer has no quota per load balancer.
        int maximum = switch (balancer.getType()) {
            case "application" -> APPLICATION_MAXIMUM;
            case "network" -> ZONE_MAXIMUM * zones;
            default -> Integer.MAX_VALUE;
        };
        if (tls && "network".equals(balancer.getType())) {
            throw new AwsException("OperationNotPermitted", "A capacity reservation is not supported on a Network Load"
                    + " Balancer with a TLS listener.", 400);
        }
        if (units < minimum) {
            throw new AwsException("InvalidConfigurationRequest", "The capacity reservation of load balancer '"
                    + balancer.getLoadBalancerName() + "' must be at least " + minimum + " capacity units.", 400);
        }
        if (units > maximum) {
            throw new AwsException("CapacityUnitsLimitExceeded", "The capacity reservation of load balancer '"
                    + balancer.getLoadBalancerName() + "' cannot be more than " + maximum + " capacity units.", 400);
        }
        ReservedCapacity current = balancer.getReservedCapacity();
        if (current == null) {
            return new ReservedCapacity(units, now, 0, null);
        }
        if (units < current.capacityUnits() && current.decreasesOn(now) >= DECREASES_PER_DAY) {
            throw new AwsException("CapacityDecreaseRequestLimitExceeded",
                    "You've exceeded the daily capacity decrease limit for this reservation.", 400);
        }
        return current.changedTo(units, now);
    }

    /** The zones of the load balancer, over which its capacity "is evenly distributed". */
    static Set<String> zones(LoadBalancer balancer) {
        Set<String> zones = new LinkedHashSet<>();
        List<AvailabilityZone> held = balancer.getAvailabilityZones();
        if (held != null) {
            held.forEach(zone -> zones.add(zone.getZoneName()));
        }
        return zones;
    }
}
