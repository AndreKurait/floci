package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnGateway;
import io.floci.aws.services.ec2.model.VpnTunnel;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Virtual private gateways and VPN connections: their states, what refers to them and what is refused. */
class Ec2VpnServiceTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "ipsec.1";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(Ec2ServiceFixtures.ACCOUNT);
    private Ec2Service ec2;
    private Ec2VpnGatewayService gateways;
    private Ec2VpnConnectionService connections;
    private Ec2CustomerGatewayService customers;

    @BeforeEach
    void start() {
        ec2 = Ec2ServiceFixtures.mockModeService(storage);
        gateways = new Ec2VpnGatewayService(storage, ec2, () -> connections);
        customers = new Ec2CustomerGatewayService(storage, ec2, () -> connections);
        connections = new Ec2VpnConnectionService(storage, ec2, gateways, customers);
    }

    @Test
    void anUnknownGatewayIsNotFound() {
        AwsException unknown = assertThrows(AwsException.class,
                () -> gateways.describe(REGION, List.of("vgw-0123456789abcdef0")));

        assertEquals("InvalidVpnGatewayID.NotFound", unknown.getErrorCode());
        assertEquals("The vpnGateway ID 'vgw-0123456789abcdef0' does not exist", unknown.getMessage());
        assertEquals(400, unknown.getHttpStatus());
    }

    @Test
    void anAmazonAsnIsPrivateAndDefaultsTo64512() {
        assertEquals(64512, gateway().amazonSideAsn());
        assertEquals(4_200_000_000L, gateways.create(REGION, TYPE, 4_200_000_000L, null, List.of()).amazonSideAsn());
        assertError("InvalidParameterValue", () -> gateways.create(REGION, TYPE, 65535L, null, List.of()));
        assertError("InvalidParameterValue", () -> gateways.create(REGION, "ipsec.2", null, null, List.of()));
        assertError("MissingParameter", () -> gateways.create(REGION, null, null, null, List.of()));
    }

    @Test
    void aGatewayHasOneVpcAndAVpcOneGateway() {
        String vpc = vpc();
        String gateway = gateway().vpnGatewayId();
        gateways.attach(REGION, gateway, vpc);
        gateways.attach(REGION, gateway, vpc);

        assertEquals(vpc, gateways.describe(REGION, List.of(gateway)).getFirst().vpcId());
        assertError("VpnGatewayAttachmentLimitExceeded", () -> gateways.attach(REGION, gateway, vpc()));
        assertError("InvalidParameterValue", () -> gateways.attach(REGION, gateway().vpnGatewayId(), vpc));
        assertError("InvalidVpcID.NotFound", () -> gateways.attach(REGION, gateway().vpnGatewayId(), "vpc-none"));
        assertError("InvalidVpnGatewayAttachment.NotFound", () -> gateways.detach(REGION, gateway, "vpc-none"));
    }

    @Test
    void anAttachedGatewayHoldsItsVpcAndItself() {
        String vpc = vpc();
        String gateway = gateway().vpnGatewayId();
        gateways.attach(REGION, gateway, vpc);

        assertTrue(gateways.hasVpcDependency(REGION, vpc));
        assertError("IncorrectState", () -> gateways.delete(REGION, gateway));

        gateways.detach(REGION, gateway, vpc);
        assertFalse(gateways.hasVpcDependency(REGION, vpc));
        ec2.createTags(REGION, List.of(gateway), List.of(new Tag("Name", "old")));
        gateways.delete(REGION, gateway);
        gateways.delete(REGION, gateway);

        assertEquals("deleted", gateways.describe(REGION, List.of(gateway)).getFirst().state());
        assertEquals(List.of(), ec2.resourceTags(REGION, gateway));
        assertError("InvalidVpnGatewayState", () -> gateways.attach(REGION, gateway, vpc));
        assertError("InvalidVpnGatewayID.NotFound", () -> gateways.requireResource(REGION, gateway));
    }

    @Test
    void routesArePropagatedToTablesOfTheAttachedVpc() {
        String vpc = vpc();
        String gateway = gateway().vpnGatewayId();
        String table = ec2.createRouteTable(REGION, vpc).getRouteTableId();
        assertError("Gateway.NotAttached", () -> gateways.enableRoutePropagation(REGION, table, gateway));
        gateways.attach(REGION, gateway, vpc);

        gateways.enableRoutePropagation(REGION, table, gateway);
        gateways.enableRoutePropagation(REGION, table, gateway);
        assertEquals(List.of(gateway), gateways.propagating(table(table)));

        gateways.detach(REGION, gateway, vpc);
        assertEquals(List.of(), gateways.propagating(table(table)));
        gateways.attach(REGION, gateway, vpc);
        assertEquals(List.of(gateway), gateways.propagating(table(table)));

        gateways.disableRoutePropagation(REGION, table, gateway);
        gateways.disableRoutePropagation(REGION, table, gateway);
        assertEquals(List.of(), gateways.propagating(table(table)));
        assertError("InvalidRouteTableID.NotFound",
                () -> gateways.enableRoutePropagation(REGION, "rtb-none", gateway));
    }

    @Test
    void aDeletedGatewayEndsItsPropagationAndLeavesItsRoutesABlackHole() {
        String vpc = vpc();
        String gateway = gateway().vpnGatewayId();
        String table = ec2.createRouteTable(REGION, vpc).getRouteTableId();
        gateways.attach(REGION, gateway, vpc);
        gateways.enableRoutePropagation(REGION, table, gateway);
        ec2.createRoute(REGION, table, "10.99.0.0/16", null, null, gateway, null, null, null);
        gateways.detach(REGION, gateway, vpc);

        gateways.delete(REGION, gateway);

        assertEquals(List.of(), table(table).getPropagatingVgws());
        assertEquals("blackhole", table(table).getRoutes().stream()
                .filter(route -> gateway.equals(route.getGatewayId())).findFirst().orElseThrow().getState());
    }

    @Test
    void aConnectionHasTwoTunnelsWithAddressesAndKeysOfTheirOwn() {
        VpnConnection connection = connect(gateway().vpnGatewayId(), true);

        assertEquals(2, connection.tunnels().size());
        VpnTunnel first = connection.tunnels().getFirst();
        VpnTunnel second = connection.tunnels().getLast();
        assertNotEquals(first.outsideIpAddress(), second.outsideIpAddress());
        assertNotEquals(first.insideCidr(), second.insideCidr());
        assertNotEquals(first.preSharedKey(), second.preSharedKey());
        for (VpnTunnel tunnel : connection.tunnels()) {
            assertTrue(tunnel.outsideIpAddress().startsWith("192.0.2."), tunnel.outsideIpAddress());
            assertTrue(tunnel.insideCidr().matches("169\\.254\\..*/30"), tunnel.insideCidr());
            assertTrue(tunnel.preSharedKey().matches("[A-Za-z1-9._]{32}"));
            assertFalse(connection.toString().contains(tunnel.preSharedKey()), "a key in the connection's text");
        }
        assertEquals("0.0.0.0/0", connection.localIpv4NetworkCidr());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertEquals(connection, mapper.readValue(mapper.writeValueAsString(connection), VpnConnection.class));
    }

    @Test
    void anIdenticalRequestReturnsTheConnectionThereIs() {
        String gateway = gateway().vpnGatewayId();
        VpnConnection first = connect(gateway, true);

        assertEquals(first, connect(gateway, true));
        assertNotEquals(first.vpnConnectionId(), connect(gateway, false).vpnConnectionId());
        connections.delete(REGION, first.vpnConnectionId());
        assertNotEquals(first.vpnConnectionId(), connect(gateway, true).vpnConnectionId());
    }

    @Test
    void aConnectionHoldsBothItsGateways() {
        String gateway = gateway().vpnGatewayId();
        VpnConnection connection = connect(gateway, true);
        assertError("IncorrectState", () -> gateways.delete(REGION, gateway));
        assertError("IncorrectState", () -> customers.delete(REGION, connection.customerGatewayId()));

        connections.delete(REGION, connection.vpnConnectionId());
        connections.delete(REGION, connection.vpnConnectionId());

        VpnConnection deleted = connections.describe(REGION, List.of(connection.vpnConnectionId())).getFirst();
        assertEquals("deleted", deleted.state());
        assertEquals(List.of(), deleted.tunnels());
        assertError("InvalidVpnConnection.InvalidState",
                () -> connections.modify(REGION, connection.vpnConnectionId(), null, gateway));
        gateways.delete(REGION, gateway);
        customers.delete(REGION, connection.customerGatewayId());
        assertError("InvalidVpnGatewayState", () -> connect(gateway, true));
        assertError("InvalidVpnConnectionID.NotFound", () -> connections.delete(REGION, "vpn-none"));
    }

    @Test
    void onlyAConnectionWithStaticRoutesTakesThem() {
        String gateway = gateway().vpnGatewayId();
        String fixed = connect(gateway, true).vpnConnectionId();
        String dynamic = connect(gateway, false).vpnConnectionId();

        connections.createRoute(REGION, fixed, "10.20.7.7/16");
        connections.createRoute(REGION, fixed, "10.20.0.0/16");
        assertEquals(List.of("10.20.0.0/16"), routes(fixed));
        connections.deleteRoute(REGION, fixed, "10.20.0.0/16");
        connections.deleteRoute(REGION, fixed, "10.20.0.0/16");
        assertEquals(List.of(), routes(fixed));
        assertError("InvalidVpnConnection.InvalidType",
                () -> connections.createRoute(REGION, dynamic, "10.20.0.0/16"));
        assertError("InvalidParameterValue", () -> connections.createRoute(REGION, fixed, "10.20.0.0"));
    }

    @Test
    void aTunnelsOptionsChangeOneByOne() {
        VpnConnection connection = connect(gateway().vpnGatewayId(), true);
        String id = connection.vpnConnectionId();
        VpnTunnel before = connection.tunnels().getFirst();

        VpnTunnel changed = connections.modifyTunnel(REGION, id, before.outsideIpAddress(),
                options(Map.of("PreSharedKey", "a_new.key1", "DPDTimeoutAction", "restart"))).tunnels().getFirst();

        assertEquals("a_new.key1", changed.preSharedKey());
        assertEquals(Map.of("DPDTimeoutAction", "restart"), changed.settings());
        assertEquals(before.insideCidr(), changed.insideCidr());
        String taken = connection.tunnels().getLast().insideCidr();
        assertError("InvalidParameterValue", () -> connections.modifyTunnel(REGION, id, before.outsideIpAddress(),
                options(Map.of("TunnelInsideCidr", taken))));
        assertError("InvalidParameterValue", () -> connections.modifyTunnel(REGION, id, "203.0.113.1",
                options(Map.of("DPDTimeoutAction", "none"))));
        assertError("InvalidParameterValue", () -> connections.modifyTunnel(REGION, id, before.outsideIpAddress(),
                options(Map.of("Phase1LifetimeSeconds", "900", "Phase2LifetimeSeconds", "900"))));
    }

    @Test
    void anOptionOutsideWhatAwsAllowsIsRefused() {
        for (Map<String, String> refused : List.of(Map.of("PreSharedKey", "0starts_with_zero"),
                Map.of("PreSharedKey", "short"), Map.of("TunnelInsideCidr", "169.254.0.0/30"),
                Map.of("TunnelInsideCidr", "10.0.0.0/30"), Map.of("Phase1LifetimeSeconds", "899"),
                Map.of("DPDTimeoutAction", "ignore"), Map.of("StartupAction", "stop"))) {
            assertError("InvalidParameterValue", () -> options(refused));
        }
    }

    @Test
    void whatNeedsAnotherServiceIsRefused() {
        for (String option : List.of("TransitGatewayId", "VpnConcentratorId", "EnableAcceleration",
                "TunnelInsideIpVersion", "PreSharedKeyStorage")) {
            assertError("UnsupportedOperation", () -> Ec2VpnConnectionService.requireSupported(
                    name -> name.equals(option) ? "other" : null));
        }
        Ec2VpnConnectionService.requireSupported(Map.of("EnableAcceleration", "false", "TunnelInsideIpVersion",
                "ipv4", "PreSharedKeyStorage", "Standard")::get);
    }

    @Test
    void gatewaysConnectionsAndPropagationSurviveARestart() {
        String vpc = vpc();
        String gateway = gateway().vpnGatewayId();
        gateways.attach(REGION, gateway, vpc);
        String table = ec2.createRouteTable(REGION, vpc).getRouteTableId();
        gateways.enableRoutePropagation(REGION, table, gateway);
        VpnConnection connection = connect(gateway, true);

        start();

        assertEquals(vpc, gateways.describe(REGION, List.of(gateway)).getFirst().vpcId());
        assertEquals(List.of(gateway), gateways.propagating(table(table)));
        assertEquals(List.of(connection), connections.describe(REGION, List.of()));
        assertEquals(List.of(), gateways.describe("eu-west-1", List.of()));
        assertEquals(List.of(), connections.describe("eu-west-1", List.of()));
    }

    private VpnGateway gateway() {
        return gateways.create(REGION, TYPE, null, null, List.of());
    }

    private String vpc() {
        return ec2.createVpc(REGION, "10.0.0.0/16", false).getVpcId();
    }

    private RouteTable table(String id) {
        return ec2.describeRouteTables(REGION, List.of(id), Map.of()).getFirst();
    }

    private List<String> routes(String connectionId) {
        return connections.describe(REGION, List.of(connectionId)).getFirst().staticRoutes();
    }

    private VpnConnection connect(String gatewayId, boolean staticRoutesOnly) {
        String customer = customers.create(REGION, new Ec2CustomerGatewayService.CreateRequest(TYPE, "198.51.100.7",
                65010, null, null, null), List.of()).customerGatewayId();
        return connections.create(REGION, new Ec2VpnConnectionService.CreateRequest(TYPE, customer, gatewayId,
                staticRoutesOnly, null, null, List.of()), List.of());
    }

    private static VpnTunnelOptions options(Map<String, String> given) {
        return VpnTunnelOptions.read(given::get, name -> List.of(), name -> null);
    }

    private static void assertError(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }
}
