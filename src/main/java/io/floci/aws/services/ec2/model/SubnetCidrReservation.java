package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A range of a subnet's addresses that AWS doesn't assign by itself. {@code cidr} is in canonical form. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SubnetCidrReservation(String subnetCidrReservationId, String subnetId, String cidr,
                                    String reservationType, String description, String ownerId) {
}
