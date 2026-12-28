package io.floci.aws.services.ec2.model;

import java.util.List;

/**
 * A zone that a request has a regional NAT gateway support, named by its name or its ID, and the Elastic IPs that the
 * gateway uses there ({@code AvailabilityZoneAddress}).
 */
public record NatGatewayZone(String availabilityZone, String availabilityZoneId, List<String> allocationIds) {
}
