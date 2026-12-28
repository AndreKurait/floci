package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * The offer of an Elastic IP to another account, kept by the account that made it.
 *
 * @param acceptedAt when the other account took the address over, or null
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AddressTransfer(String region, String allocationId, String publicIp, String transferAccountId,
                              Instant expiresAt, Instant acceptedAt) {

    public AddressTransfer acceptedAt(Instant time) {
        return new AddressTransfer(region, allocationId, publicIp, transferAccountId, expiresAt, time);
    }
}
