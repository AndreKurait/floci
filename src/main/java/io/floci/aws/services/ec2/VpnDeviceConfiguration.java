package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnTunnel;

import java.util.List;

/**
 * The {@code CustomerGatewayConfiguration} of a VPN connection: the XML document a customer's device is configured
 * from, with both tunnels' addresses, BGP ASNs and pre-shared keys. A deleted connection has none.
 */
class VpnDeviceConfiguration {

    private static final String INSIDE_NETMASK = "255.255.255.252";

    private final Ec2VpnGatewayService vpnGateways;
    private final Ec2CustomerGatewayService customerGateways;

    VpnDeviceConfiguration(Ec2VpnGatewayService vpnGateways, Ec2CustomerGatewayService customerGateways) {
        this.vpnGateways = vpnGateways;
        this.customerGateways = customerGateways;
    }

    String of(String region, VpnConnection connection) {
        if (connection.isDeleted()) {
            return null;
        }
        CustomerGateway customer = customerGateways.describe(region, List.of(connection.customerGatewayId()))
                .getFirst();
        String customerAsn = String.valueOf(customer.bgpAsn() == null ? customer.bgpAsnExtended() : customer.bgpAsn());
        String amazonAsn = connection.vpnGatewayId() == null ? null : String.valueOf(
                vpnGateways.describe(region, List.of(connection.vpnGatewayId())).getFirst().amazonSideAsn());
        XmlBuilder xml = new XmlBuilder().raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .raw("<vpn_connection id=\"" + connection.vpnConnectionId() + "\">")
                .elem("customer_gateway_id", connection.customerGatewayId())
                .elem("vpn_gateway_id", connection.vpnGatewayId())
                .elem("vpn_connection_type", Ec2VpnGatewayService.TYPE_IPSEC_1);
        if (connection.staticRoutesOnly()) {
            xml.elem("vpn_connection_attributes", "NoBGPVPNConnection");
        }
        for (VpnTunnel tunnel : connection.tunnels()) {
            long inside = Ipv4Cidrs.addressValue(tunnel.insideCidr().substring(0, tunnel.insideCidr().indexOf('/')));
            boolean bgp = !connection.staticRoutesOnly();
            xml.start("ipsec_tunnel");
            end(xml, "customer_gateway", customer.ipAddress(), Ipv4Cidrs.toIp(inside + 2), bgp ? customerAsn : null);
            end(xml, "vpn_gateway", tunnel.outsideIpAddress(), Ipv4Cidrs.toIp(inside + 1), bgp ? amazonAsn : null);
            xml.start("ike").elem("lifetime", tunnel.settings().getOrDefault("Phase1LifetimeSeconds", "28800"))
                    .elem("pre_shared_key", tunnel.preSharedKey()).end("ike")
                    .start("ipsec").elem("protocol", "esp")
                    .elem("lifetime", tunnel.settings().getOrDefault("Phase2LifetimeSeconds", "3600"))
                    .elem("mode", "tunnel").end("ipsec").end("ipsec_tunnel");
        }
        return xml.end("vpn_connection").build();
    }

    private static void end(XmlBuilder xml, String name, String outside, String inside, String asn) {
        xml.start(name).start("tunnel_outside_address").elem("ip_address", outside).end("tunnel_outside_address")
                .start("tunnel_inside_address").elem("ip_address", inside).elem("network_mask", INSIDE_NETMASK)
                .elem("network_cidr", "30").end("tunnel_inside_address");
        if (asn != null) {
            xml.start("bgp").elem("asn", asn).elem("hold_time", "30").end("bgp");
        }
        xml.end(name);
    }
}
