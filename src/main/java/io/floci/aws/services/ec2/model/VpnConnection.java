package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * A Site-to-Site VPN connection between a customer gateway and a virtual private gateway. {@code vpnGatewayId} is null
 * for a connection no gateway is associated with. A deleted connection keeps no tunnels, and so no pre-shared keys.
 */
@RegisterForReflection
public record VpnConnection(String vpnConnectionId, String state, String customerGatewayId, String vpnGatewayId,
                            boolean staticRoutesOnly, String localIpv4NetworkCidr, String remoteIpv4NetworkCidr,
                            List<VpnTunnel> tunnels, List<String> staticRoutes,
                            Instant createdAt) {

    public static final String AVAILABLE = "available";
    public static final String DELETED = "deleted";

    @JsonIgnore
    public boolean isDeleted() {
        return DELETED.equals(state);
    }

    public VpnConnection between(String customerGateway, String vpnGateway) {
        return new VpnConnection(vpnConnectionId, state, customerGateway, vpnGateway, staticRoutesOnly,
                localIpv4NetworkCidr, remoteIpv4NetworkCidr, tunnels, staticRoutes, createdAt);
    }

    public VpnConnection withOptions(String localCidr, String remoteCidr) {
        return new VpnConnection(vpnConnectionId, state, customerGatewayId, vpnGatewayId, staticRoutesOnly,
                localCidr, remoteCidr, tunnels, staticRoutes, createdAt);
    }

    public VpnConnection withTunnels(List<VpnTunnel> changed) {
        return new VpnConnection(vpnConnectionId, state, customerGatewayId, vpnGatewayId, staticRoutesOnly,
                localIpv4NetworkCidr, remoteIpv4NetworkCidr, changed, staticRoutes, createdAt);
    }

    public VpnConnection withStaticRoutes(List<String> changed) {
        return new VpnConnection(vpnConnectionId, state, customerGatewayId, vpnGatewayId, staticRoutesOnly,
                localIpv4NetworkCidr, remoteIpv4NetworkCidr, tunnels, changed, createdAt);
    }

    public VpnConnection asDeleted() {
        return new VpnConnection(vpnConnectionId, DELETED, customerGatewayId, vpnGatewayId, staticRoutesOnly,
                localIpv4NetworkCidr, remoteIpv4NetworkCidr, List.of(), List.of(), createdAt);
    }
}
