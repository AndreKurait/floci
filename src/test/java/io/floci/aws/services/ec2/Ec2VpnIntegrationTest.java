package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GatewayType;
import software.amazon.awssdk.services.ec2.model.PropagatingVgw;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagDescription;
import software.amazon.awssdk.services.ec2.model.TelemetryStatus;
import software.amazon.awssdk.services.ec2.model.TunnelOption;
import software.amazon.awssdk.services.ec2.model.VpnConnection;
import software.amazon.awssdk.services.ec2.model.VpnGateway;
import software.amazon.awssdk.services.ec2.model.VpnStaticRoute;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Site-to-Site VPN, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class Ec2VpnIntegrationTest {

    @Test
    void aGatewayIsAttachedToAVpcAndPropagatesToItsRouteTables() {
        try (Ec2Client ec2 = ec2("111100007511")) {
            VpnGateway created = ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1).amazonSideAsn(65001L)
                    .tagSpecifications(t -> t.resourceType(ResourceType.VPN_GATEWAY).tags(tag("Name", "hub"))))
                    .vpnGateway();
            String gateway = created.vpnGatewayId();
            assertTrue(gateway.matches("vgw-[0-9a-f]{17}"), gateway);
            assertEquals("available", created.stateAsString());
            assertEquals(65001L, created.amazonSideAsn());
            assertEquals(List.of(tag("Name", "hub")), created.tags());
            assertEquals(List.of(), created.vpcAttachments());

            String vpc = ec2.createVpc(r -> r.cidrBlock("10.7.0.0/16")).vpc().vpcId();
            assertEquals("attached", ec2.attachVpnGateway(r -> r.vpcId(vpc).vpnGatewayId(gateway))
                    .vpcAttachment().stateAsString());
            assertEquals(List.of(gateway), gateways(ec2, filter("attachment.vpc-id", vpc)));
            assertEquals(List.of(gateway), gateways(ec2, filter("tag:Name", "hub"), filter("state", "available")));
            assertEquals(List.of(), gateways(ec2, filter("tag:Name", "hub"), filter("tag:Name", "spoke")));

            String table = ec2.createRouteTable(r -> r.vpcId(vpc)).routeTable().routeTableId();
            ec2.enableVgwRoutePropagation(r -> r.gatewayId(gateway).routeTableId(table));
            assertEquals(List.of(PropagatingVgw.builder().gatewayId(gateway).build()), propagating(ec2, table));
            ec2.disableVgwRoutePropagation(r -> r.gatewayId(gateway).routeTableId(table));
            assertEquals(List.of(), propagating(ec2, table));

            ec2.deleteRouteTable(r -> r.routeTableId(table));
            assertError("DependencyViolation", () -> ec2.deleteVpc(r -> r.vpcId(vpc)));
            assertError("IncorrectState", () -> ec2.deleteVpnGateway(r -> r.vpnGatewayId(gateway)));
            ec2.detachVpnGateway(r -> r.vpcId(vpc).vpnGatewayId(gateway));
            ec2.deleteVpc(r -> r.vpcId(vpc));
            ec2.deleteVpnGateway(r -> r.vpnGatewayId(gateway));
            assertEquals("deleted", ec2.describeVpnGateways(r -> r.vpnGatewayIds(gateway)).vpnGateways().getFirst()
                    .stateAsString());
            assertError("InvalidParameterValue", () -> gateways(ec2, filter("colour", "red")));
        }
    }

    @Test
    void aConnectionKeepsItsOptionsRoutesAndTags() {
        try (Ec2Client ec2 = ec2("111100007512")) {
            String gateway = gateway(ec2);
            String customer = customer(ec2, "198.51.100.7");
            VpnConnection created = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(gateway).options(o -> o.staticRoutesOnly(true).remoteIpv4NetworkCidr("10.8.0.0/16")
                            .tunnelOptions(t -> t.preSharedKey("first.key_1").tunnelInsideCidr("169.254.20.0/30")
                                    .phase1LifetimeSeconds(7200).ikeVersions(v -> v.value("ikev2"))
                                    .phase1DHGroupNumbers(n -> n.value(14), n -> n.value(20))
                                    .logOptions(l -> l.cloudWatchLogOptions(c -> c.logEnabled(false)))))
                    .tagSpecifications(t -> t.resourceType(ResourceType.VPN_CONNECTION)
                            .tags(tag("Name", "office")))).vpnConnection();
            String id = created.vpnConnectionId();
            assertTrue(id.matches("vpn-[0-9a-f]{17}"), id);
            assertEquals("available", created.stateAsString());
            assertEquals("VPN", created.category());
            assertTrue(created.options().staticRoutesOnly());
            assertEquals("0.0.0.0/0", created.options().localIpv4NetworkCidr());
            assertEquals("10.8.0.0/16", created.options().remoteIpv4NetworkCidr());
            TunnelOption tunnel = created.options().tunnelOptions().getFirst();
            assertEquals("first.key_1", tunnel.preSharedKey());
            assertEquals("169.254.20.0/30", tunnel.tunnelInsideCidr());
            assertEquals(7200, tunnel.phase1LifetimeSeconds());
            assertEquals("ikev2", tunnel.ikeVersions().getFirst().value());
            assertEquals(List.of(14, 20), tunnel.phase1DHGroupNumbers().stream().map(n -> n.value()).toList());
            assertFalse(tunnel.logOptions().cloudWatchLogOptions().logEnabled());
            assertEquals(List.of(TelemetryStatus.DOWN, TelemetryStatus.DOWN),
                    created.vgwTelemetry().stream().map(t -> t.status()).toList());
            assertTrue(created.customerGatewayConfiguration().contains("<pre_shared_key>first.key_1</pre_shared_key>"),
                    created.customerGatewayConfiguration());

            ec2.createVpnConnectionRoute(r -> r.vpnConnectionId(id).destinationCidrBlock("10.20.0.0/16"));
            ec2.createVpnConnectionRoute(r -> r.vpnConnectionId(id).destinationCidrBlock("10.30.0.0/16"));
            ec2.deleteVpnConnectionRoute(r -> r.vpnConnectionId(id).destinationCidrBlock("10.20.0.0/16"));
            assertEquals(List.of("10.30.0.0/16"), connection(ec2, id).routes().stream()
                    .map(VpnStaticRoute::destinationCidrBlock).toList());
            assertEquals(List.of(id), connections(ec2, filter("route.destination-cidr-block", "10.30.0.0/16"),
                    filter("customer-gateway-id", customer), filter("tag:Name", "office"),
                    filter("option.static-routes-only", "true"), filter("bgp-asn", "65000")));
            assertEquals(List.of(), connections(ec2, filter("vpn-gateway-id", "vgw-0")));
            List<TagDescription> tagged = ec2.describeTags(r -> r.filters(filter("resource-id", id))).tags();
            assertEquals(ResourceType.VPN_CONNECTION, tagged.getFirst().resourceType());

            ec2.deleteVpnConnection(r -> r.vpnConnectionId(id));
            VpnConnection deleted = connection(ec2, id);
            assertEquals("deleted", deleted.stateAsString());
            assertEquals(List.of(), deleted.routes());
            assertEquals(List.of(), deleted.tags());
            assertFalse(deleted.customerGatewayConfiguration() != null
                    && deleted.customerGatewayConfiguration().contains("first.key_1"), "a deleted connection's key");
        }
    }

    @Test
    void aConnectionMovesAndItsTunnelsChange() {
        try (Ec2Client ec2 = ec2("111100007513")) {
            String first = gateway(ec2);
            String second = gateway(ec2);
            String customer = customer(ec2, "198.51.100.7");
            String other = customer(ec2, "198.51.100.8");
            VpnConnection created = ec2.createVpnConnection(r -> r.type("ipsec.1").customerGatewayId(customer)
                    .vpnGatewayId(first)).vpnConnection();
            String id = created.vpnConnectionId();
            List<String> outside = created.options().tunnelOptions().stream().map(TunnelOption::outsideIpAddress)
                    .toList();
            assertFalse(created.options().staticRoutesOnly());

            ec2.modifyVpnConnection(r -> r.vpnConnectionId(id).vpnGatewayId(second));
            ec2.modifyVpnConnection(r -> r.vpnConnectionId(id).customerGatewayId(other));
            ec2.modifyVpnConnectionOptions(r -> r.vpnConnectionId(id).localIpv4NetworkCidr("10.9.0.0/16"));
            VpnConnection changed = ec2.modifyVpnTunnelOptions(r -> r.vpnConnectionId(id)
                    .vpnTunnelOutsideIpAddress(outside.getLast())
                    .tunnelOptions(t -> t.preSharedKey("second.key_2").dpdTimeoutAction("restart")
                            .startupAction("start"))).vpnConnection();

            assertEquals(second, changed.vpnGatewayId());
            assertEquals(other, changed.customerGatewayId());
            assertEquals("10.9.0.0/16", changed.options().localIpv4NetworkCidr());
            TunnelOption tunnel = changed.options().tunnelOptions().getLast();
            assertEquals("second.key_2", tunnel.preSharedKey());
            assertEquals("restart", tunnel.dpdTimeoutAction());
            assertEquals("start", tunnel.startupAction());
            assertEquals(created.options().tunnelOptions().getFirst(), changed.options().tunnelOptions().getFirst());
            ec2.deleteVpnGateway(r -> r.vpnGatewayId(first));
            ec2.deleteCustomerGateway(r -> r.customerGatewayId(customer));
            assertError("IncorrectState", () -> ec2.deleteVpnGateway(r -> r.vpnGatewayId(second)));
            assertError("IncorrectState", () -> ec2.deleteCustomerGateway(r -> r.customerGatewayId(other)));
            assertError("InvalidVpnConnection.InvalidType", () -> ec2.createVpnConnectionRoute(
                    r -> r.vpnConnectionId(id).destinationCidrBlock("10.20.0.0/16")));
        }
    }

    @Test
    void whatFlociDoesNotHaveIsRefusedAndADryRunMakesNothing() {
        try (Ec2Client ec2 = ec2("111100007514")) {
            String customer = customer(ec2, "198.51.100.7");
            String gateway = gateway(ec2);
            assertError("UnsupportedOperation", () -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId(customer).transitGatewayId("tgw-0123456789abcdef0")));
            assertError("UnsupportedOperation", () -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId(customer).vpnGatewayId(gateway).options(o -> o.enableAcceleration(true))));
            assertError("DryRunOperation", () -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId(customer).vpnGatewayId(gateway).dryRun(true)));
            assertError("DryRunOperation", () -> ec2.createVpnGateway(r -> r.type("ipsec.1").dryRun(true)));
            assertError("InvalidCustomerGatewayID.NotFound", () -> ec2.createVpnConnection(r -> r.type("ipsec.1")
                    .customerGatewayId("cgw-0123456789abcdef0").vpnGatewayId(gateway)));

            assertEquals(List.of(), connections(ec2));
            assertEquals(List.of(gateway), gateways(ec2));
        }
    }

    private static Ec2Client ec2(String account) {
        return AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    private static String gateway(Ec2Client ec2) {
        return ec2.createVpnGateway(r -> r.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
    }

    private static String customer(Ec2Client ec2, String address) {
        return ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1).ipAddress(address)).customerGateway()
                .customerGatewayId();
    }

    private static List<String> gateways(Ec2Client ec2, Filter... filters) {
        return ec2.describeVpnGateways(r -> r.filters(filters)).vpnGateways().stream()
                .map(VpnGateway::vpnGatewayId).toList();
    }

    private static List<String> connections(Ec2Client ec2, Filter... filters) {
        return ec2.describeVpnConnections(r -> r.filters(filters)).vpnConnections().stream()
                .map(VpnConnection::vpnConnectionId).toList();
    }

    private static VpnConnection connection(Ec2Client ec2, String id) {
        return ec2.describeVpnConnections(r -> r.vpnConnectionIds(id)).vpnConnections().getFirst();
    }

    private static List<PropagatingVgw> propagating(Ec2Client ec2, String table) {
        return ec2.describeRouteTables(r -> r.routeTableIds(table)).routeTables().getFirst().propagatingVgws();
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static void assertError(String code, Executable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call).awsErrorDetails().errorCode());
    }
}
