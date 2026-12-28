package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * The minimum capacity reserved for a load balancer, when a request last set it, and how many of the requests of the
 * day of {@code lastDecrease} lowered it.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReservedCapacity(int capacityUnits, Instant lastModified, int decreases, Instant lastDecrease) {

    /** The requests of the day of {@code now}, in UTC, that lowered the reservation. */
    public int decreasesOn(Instant now) {
        return lastDecrease != null
                && lastDecrease.truncatedTo(ChronoUnit.DAYS).equals(now.truncatedTo(ChronoUnit.DAYS)) ? decreases : 0;
    }

    /** This reservation once a request of {@code now} set it to {@code units}. */
    public ReservedCapacity changedTo(int units, Instant now) {
        boolean lowers = units < capacityUnits;
        return new ReservedCapacity(units, now, decreasesOn(now) + (lowers ? 1 : 0), lowers ? now : lastDecrease);
    }
}
