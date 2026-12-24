package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.services.ec2.model.VpnTunnel;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.boolParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.booleanResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;

/**
 * The wire shapes of the virtual private gateway and VPN connection operations, reached through
 * {@link Ec2QueryHandler}.
 */
class Ec2VpnHandler {

    private static final Set<String> GATEWAY_FILTERS = Set.of("amazon-side-asn", "attachment.state",
            "attachment.vpc-id", "availability-zone", "state", "tag-key", "tag-value", "type", "vpn-gateway-id");
    private static final Set<String> CONNECTION_FILTERS = Set.of("bgp-asn", "customer-gateway-configuration",
            "customer-gateway-id", "option.static-routes-only", "route.destination-cidr-block", "state", "tag-key",
            "transit-gateway-id", "type", "vpn-connection-id", "vpn-gateway-id");

    private final Ec2VpnGatewayService gateways;
    private final Ec2VpnConnectionService connections;
    private final VpnDeviceConfiguration configuration;
    private final Ec2CustomerGatewayService customerGateways;
    private final Ec2Service ec2;

    Ec2VpnHandler(Ec2VpnGatewayService gateways, Ec2VpnConnectionService connections,
                  Ec2CustomerGatewayService customerGateways, Ec2Service ec2) {
        this.gateways = gateways;
        this.connections = connections;
        this.customerGateways = customerGateways;
        this.configuration = new VpnDeviceConfiguration(gateways, customerGateways);
        this.ec2 = ec2;
    }

    // ── Virtual private gateways ──

    Response createGateway(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p, "Type");
        VpnGateway created = gateways.create(region, p.getFirst("Type"), longParam(p, "AmazonSideAsn"),
                p.getFirst("AvailabilityZone"), tags);
        XmlBuilder xml = startResponse("CreateVpnGateway").start("vpnGateway");
        gateway(xml, region, created);
        return endResponse(xml.end("vpnGateway"), "CreateVpnGateway");
    }

    Response describeGateways(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = filters(p, GATEWAY_FILTERS);
        XmlBuilder xml = startResponse("DescribeVpnGateways").start("vpnGatewaySet");
        for (VpnGateway gateway : gateways.describe(region, getList(p, "VpnGatewayId"))) {
            if (matches(filters, (name, values) -> matches(region, gateway, name, values))) {
                xml.start("item");
                gateway(xml, region, gateway);
                xml.end("item");
            }
        }
        return endResponse(xml.end("vpnGatewaySet"), "DescribeVpnGateways");
    }

    Response attachGateway(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcId", "VpnGatewayId");
        String vpcId = required(p, "VpcId");
        gateways.attach(region, required(p, "VpnGatewayId"), vpcId);
        XmlBuilder xml = startResponse("AttachVpnGateway").start("attachment");
        return endResponse(attachment(xml, vpcId).end("attachment"), "AttachVpnGateway");
    }

    Response detachGateway(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcId", "VpnGatewayId");
        String vpcId = required(p, "VpcId");
        gateways.detach(region, required(p, "VpnGatewayId"), vpcId);
        return booleanResponse("DetachVpnGateway");
    }

    Response deleteGateway(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnGatewayId");
        gateways.delete(region, required(p, "VpnGatewayId"));
        return booleanResponse("DeleteVpnGateway");
    }

    Response enableRoutePropagation(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "GatewayId", "RouteTableId");
        String gatewayId = required(p, "GatewayId");
        gateways.enableRoutePropagation(region, required(p, "RouteTableId"), gatewayId);
        return booleanResponse("EnableVgwRoutePropagation");
    }

    Response disableRoutePropagation(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "GatewayId", "RouteTableId");
        String gatewayId = required(p, "GatewayId");
        gateways.disableRoutePropagation(region, required(p, "RouteTableId"), gatewayId);
        return booleanResponse("DisableVgwRoutePropagation");
    }

    private boolean matches(String region, VpnGateway gateway, String filter, List<String> values) {
        return switch (filter) {
            case "amazon-side-asn" -> matches(values, String.valueOf(gateway.amazonSideAsn()));
            case "attachment.state" -> gateway.vpcId() != null && matches(values, "attached");
            case "attachment.vpc-id" -> matches(values, gateway.vpcId());
            case "availability-zone" -> matches(values, gateway.availabilityZone());
            case "state" -> matches(values, gateway.state());
            case "type" -> matches(values, Ec2VpnGatewayService.TYPE_IPSEC_1);
            case "vpn-gateway-id" -> matches(values, gateway.vpnGatewayId());
            default -> matchesTags(region, gateway.vpnGatewayId(), filter, values);
        };
    }

    private void gateway(XmlBuilder xml, String region, VpnGateway gateway) {
        xml.elem("vpnGatewayId", gateway.vpnGatewayId())
                .elem("state", gateway.state())
                .elem("type", Ec2VpnGatewayService.TYPE_IPSEC_1)
                .elem("amazonSideAsn", gateway.amazonSideAsn())
                .elem("availabilityZone", gateway.availabilityZone())
                .start("attachments");
        if (gateway.vpcId() != null) {
            attachment(xml.start("item"), gateway.vpcId()).end("item");
        }
        xml.end("attachments").raw(tagSetXml(ec2.resourceTags(region, gateway.vpnGatewayId())));
    }

    private static XmlBuilder attachment(XmlBuilder xml, String vpcId) {
        return xml.elem("vpcId", vpcId).elem("state", "attached");
    }

    // ── VPN connections ──

    Response createConnection(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p, "CustomerGatewayId", "Type");
        Ec2VpnConnectionService.requireSupported(name -> p.getFirst(
                List.of("TransitGatewayId", "VpnConcentratorId", "PreSharedKeyStorage").contains(name)
                        ? name : "Options." + name));
        List<VpnTunnelOptions> tunnels = new ArrayList<>();
        while (anyParamStartsWith(p, "Options.TunnelOptions." + (tunnels.size() + 1) + ".")) {
            tunnels.add(tunnelOptions(p, "Options.TunnelOptions." + (tunnels.size() + 1) + "."));
        }
        VpnConnection created = connections.create(region, new Ec2VpnConnectionService.CreateRequest(
                p.getFirst("Type"), required(p, "CustomerGatewayId"), given(p, "VpnGatewayId"),
                Boolean.TRUE.equals(boolParam(p, "Options.StaticRoutesOnly")),
                p.getFirst("Options.LocalIpv4NetworkCidr"), p.getFirst("Options.RemoteIpv4NetworkCidr"), tunnels),
                tags);
        return connectionResponse("CreateVpnConnection", region, created);
    }

    Response describeConnections(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = filters(p, CONNECTION_FILTERS);
        XmlBuilder xml = startResponse("DescribeVpnConnections").start("vpnConnectionSet");
        for (VpnConnection connection : connections.describe(region, getList(p, "VpnConnectionId"))) {
            if (matches(filters, (name, values) -> matches(region, connection, name, values))) {
                xml.start("item");
                connection(xml, region, connection);
                xml.end("item");
            }
        }
        return endResponse(xml.end("vpnConnectionSet"), "DescribeVpnConnections");
    }

    Response modifyConnection(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId");
        String id = required(p, "VpnConnectionId");
        Ec2VpnConnectionService.requireSupported(p::getFirst);
        return connectionResponse("ModifyVpnConnection", region,
                connections.modify(region, id, given(p, "CustomerGatewayId"), given(p, "VpnGatewayId")));
    }

    Response modifyConnectionOptions(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId");
        String id = required(p, "VpnConnectionId");
        Ec2VpnConnectionService.requireSupported(p::getFirst);
        return connectionResponse("ModifyVpnConnectionOptions", region, connections.modifyOptions(region, id,
                p.getFirst("LocalIpv4NetworkCidr"), p.getFirst("RemoteIpv4NetworkCidr")));
    }

    Response modifyTunnelOptions(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId", "VpnTunnelOutsideIpAddress");
        String id = required(p, "VpnConnectionId");
        Ec2VpnConnectionService.requireSupported(p::getFirst);
        return connectionResponse("ModifyVpnTunnelOptions", region, connections.modifyTunnel(region, id,
                required(p, "VpnTunnelOutsideIpAddress"), tunnelOptions(p, "TunnelOptions.")));
    }

    Response deleteConnection(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpnConnectionId");
        connections.delete(region, required(p, "VpnConnectionId"));
        return booleanResponse("DeleteVpnConnection");
    }

    /** CreateVpnConnectionRoute and DeleteVpnConnectionRoute have no DryRun member. */
    Response createConnectionRoute(MultivaluedMap<String, String> p, String region) {
        String destination = required(p, "DestinationCidrBlock");
        connections.createRoute(region, required(p, "VpnConnectionId"), destination);
        return booleanResponse("CreateVpnConnectionRoute");
    }

    Response deleteConnectionRoute(MultivaluedMap<String, String> p, String region) {
        String destination = required(p, "DestinationCidrBlock");
        connections.deleteRoute(region, required(p, "VpnConnectionId"), destination);
        return booleanResponse("DeleteVpnConnectionRoute");
    }

    private static VpnTunnelOptions tunnelOptions(MultivaluedMap<String, String> p, String prefix) {
        for (String unsupported : List.of("TunnelInsideIpv6Cidr", "Phase1AdditionalKeyExchange",
                "Phase2AdditionalKeyExchange")) {
            if (anyParamStartsWith(p, prefix + unsupported)) {
                throw new AwsException("UnsupportedOperation",
                        "A VPN tunnel with " + unsupported + " is not supported.", 400);
            }
        }
        return VpnTunnelOptions.read(name -> p.getFirst(prefix + name), name -> {
            List<String> values = new ArrayList<>();
            for (String value; (value = p.getFirst(prefix + name + "." + (values.size() + 1) + ".Value")) != null; ) {
                values.add(value);
            }
            return values;
        }, name -> p.getFirst(prefix + "LogOptions.CloudWatchLogOptions." + name));
    }

    private boolean matches(String region, VpnConnection connection, String filter, List<String> values) {
        return switch (filter) {
            case "bgp-asn" -> customerGateways.describe(region, List.of(connection.customerGatewayId())).stream()
                    .anyMatch(customer -> matches(values, String.valueOf(customer.bgpAsn() == null
                            ? customer.bgpAsnExtended() : customer.bgpAsn())));
            case "customer-gateway-configuration" -> matches(values, configuration.of(region, connection));
            case "customer-gateway-id" -> matches(values, connection.customerGatewayId());
            case "option.static-routes-only" -> matches(values, String.valueOf(connection.staticRoutesOnly()));
            case "route.destination-cidr-block" ->
                    connection.staticRoutes().stream().anyMatch(route -> matches(values, route));
            case "state" -> matches(values, connection.state());
            case "transit-gateway-id" -> false;
            case "type" -> matches(values, Ec2VpnGatewayService.TYPE_IPSEC_1);
            case "vpn-connection-id" -> matches(values, connection.vpnConnectionId());
            case "vpn-gateway-id" -> matches(values, connection.vpnGatewayId());
            default -> matchesTags(region, connection.vpnConnectionId(), filter, values);
        };
    }

    private Response connectionResponse(String action, String region, VpnConnection connection) {
        XmlBuilder xml = startResponse(action).start("vpnConnection");
        connection(xml, region, connection);
        return endResponse(xml.end("vpnConnection"), action);
    }

    private void connection(XmlBuilder xml, String region, VpnConnection connection) {
        xml.elem("vpnConnectionId", connection.vpnConnectionId())
                .elem("state", connection.state())
                .elem("customerGatewayConfiguration", configuration.of(region, connection))
                .elem("type", Ec2VpnGatewayService.TYPE_IPSEC_1)
                .elem("customerGatewayId", connection.customerGatewayId())
                .elem("vpnGatewayId", connection.vpnGatewayId())
                .elem("category", "VPN")
                .elem("gatewayAssociationState", connection.vpnGatewayId() == null ? "not-associated" : "associated")
                .start("options")
                .elem("enableAcceleration", false)
                .elem("staticRoutesOnly", connection.staticRoutesOnly())
                .elem("localIpv4NetworkCidr", connection.localIpv4NetworkCidr())
                .elem("remoteIpv4NetworkCidr", connection.remoteIpv4NetworkCidr())
                .elem("outsideIpAddressType", "PublicIpv4")
                .elem("tunnelInsideIpVersion", "ipv4")
                .elem("tunnelBandwidth", "standard")
                .start("tunnelOptionSet");
        connection.tunnels().forEach(tunnel -> tunnel(xml.start("item"), tunnel).end("item"));
        xml.end("tunnelOptionSet").end("options").start("routes");
        connection.staticRoutes().forEach(route -> xml.start("item").elem("destinationCidrBlock", route)
                .elem("source", "Static").elem("state", "available").end("item"));
        xml.end("routes").start("vgwTelemetry");
        connection.tunnels().forEach(tunnel -> xml.start("item").elem("acceptedRouteCount", 0)
                .elem("lastStatusChange", connection.createdAt().truncatedTo(ChronoUnit.SECONDS).toString())
                .elem("outsideIpAddress", tunnel.outsideIpAddress()).elem("status", "DOWN").end("item"));
        xml.end("vgwTelemetry").raw(tagSetXml(ec2.resourceTags(region, connection.vpnConnectionId())));
    }

    private static XmlBuilder tunnel(XmlBuilder xml, VpnTunnel tunnel) {
        xml.elem("outsideIpAddress", tunnel.outsideIpAddress())
                .elem("tunnelInsideCidr", tunnel.insideCidr())
                .elem("preSharedKey", tunnel.preSharedKey());
        tunnel.settings().forEach((name, value) -> xml.elem(member(name), value));
        tunnel.permitted().forEach((name, values) -> {
            xml.start(member(name) + "Set");
            values.forEach(value -> xml.start("item").elem("value", value).end("item"));
            xml.end(member(name) + "Set");
        });
        if (!tunnel.logging().isEmpty()) {
            xml.start("logOptions").start("cloudWatchLogOptions");
            tunnel.logging().forEach((name, value) -> xml.elem(member(name), value));
            xml.end("cloudWatchLogOptions").end("logOptions");
        }
        return xml;
    }

    /** The name of an option in an answer: its leading word, an abbreviation as a whole, in lower case. */
    private static String member(String option) {
        int word = option.startsWith("DPD") || option.startsWith("IKE") ? 3 : 1;
        return option.substring(0, word).toLowerCase() + option.substring(word);
    }

    // ── Shared ──

    private static List<Map.Entry<String, List<String>>> filters(MultivaluedMap<String, String> p,
                                                                 Set<String> supported) {
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), supported);
        return filters;
    }

    private static boolean matches(List<Map.Entry<String, List<String>>> filters,
                                   BiPredicate<String, List<String>> filter) {
        return filters.stream().allMatch(entry -> filter.test(entry.getKey(), entry.getValue()));
    }

    private static boolean matches(List<String> values, String value) {
        return Ec2Service.matchesFilterValue(values, value);
    }

    private boolean matchesTags(String region, String id, String filter, List<String> values) {
        List<Tag> tags = ec2.resourceTags(region, id);
        return "tag-value".equals(filter)
                ? tags.stream().map(Tag::getValue).anyMatch(value -> matches(values, value))
                : Ec2Service.matchesTagFilter(tags, filter, values, Ec2Service::matchesFilterValue);
    }

    private static String required(MultivaluedMap<String, String> p, String name) {
        String value = given(p, name);
        if (value == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + name, 400);
        }
        return value;
    }

    private static String given(MultivaluedMap<String, String> p, String name) {
        return Stream.ofNullable(p.getFirst(name)).filter(value -> !value.isBlank()).findFirst().orElse(null);
    }

    static Long longParam(MultivaluedMap<String, String> p, String name) {
        String value = given(p, name);
        try {
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid integer.", 400);
        }
    }
}
