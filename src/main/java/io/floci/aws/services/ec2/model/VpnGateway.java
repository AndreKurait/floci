package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A virtual private gateway, the VPC's end of a Site-to-Site VPN connection. {@code vpcId} is the VPC it is attached
 * to, null when it is attached to none.
 */
@RegisterForReflection
public record VpnGateway(String vpnGatewayId, String state, long amazonSideAsn, String availabilityZone, String vpcId) {

    public static final String AVAILABLE = "available";
    public static final String DELETED = "deleted";

    @JsonIgnore
    public boolean isDeleted() {
        return DELETED.equals(state);
    }

    public VpnGateway withVpc(String attached) {
        return new VpnGateway(vpnGatewayId, state, amazonSideAsn, availabilityZone, attached);
    }

    public VpnGateway asDeleted() {
        return new VpnGateway(vpnGatewayId, DELETED, amazonSideAsn, availabilityZone, null);
    }
}
