package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The private DNS name of an Interface endpoint answers its routed destination to every client in its VPC. */
class EmbeddedDnsInterfaceEndpointTest {
    private static final String CLIENT = "10.87.1.10";
    private static final String OTHER_VPC_CLIENT = "10.88.1.10";
    private static final String CONTROL = "172.17.0.1";
    private static final String API = EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS;
    private static final String S3 = EmulatorConfig.VpcRoutingConfig.GATEWAY_S3_ADDRESS;
    private static final String INTERFACE = "192.0.2.5";
    private static final Set<String> NAMES = Set.of("inspector-scan.eu-west-1.amazonaws.com",
            "logs.eu-west-1.amazonaws.com", "*.dkr.ecr.eu-west-1.amazonaws.com", "s3.eu-west-1.amazonaws.com");
    private static final DnsClientVpcSource.ClientVpc VPC =
            new DnsClientVpcSource.ClientVpc("111111111111", "eu-west-1", "vpc-isolated");
    private static final DnsClientVpcSource.ClientVpc OTHER_VPC =
            new DnsClientVpcSource.ClientVpc("111111111111", "eu-west-1", "vpc-other");

    @Test
    void theDedicatedAddressIsTheOneNextToTheGatewayDestinations() {
        assertEquals(INTERFACE, EmulatorConfig.VpcRoutingConfig.INTERFACE_ENDPOINT_ADDRESS);
    }

    @Test
    void anEndpointsPrivateNameAnswersTheInterfaceDestinationAndOtherServicesKeepThePublicApi() {
        EmbeddedDnsServer dns = server(true, NAMES, Set.of());

        assertEquals(List.of(INTERFACE), addresses(dns, "inspector-scan.eu-west-1.amazonaws.com", CLIENT));
        assertEquals(List.of(INTERFACE), addresses(dns, "Inspector-Scan.EU-WEST-1.amazonaws.com", CLIENT));
        assertEquals(List.of(INTERFACE), addresses(dns, "logs.eu-west-1.amazonaws.com", CLIENT));
        assertEquals(List.of(INTERFACE), addresses(dns, "111111111111.dkr.ecr.eu-west-1.amazonaws.com", CLIENT));
        assertEquals(List.of(API), addresses(dns, "dkr.ecr.eu-west-1.amazonaws.com", CLIENT),
                "A wildcard name covers names below it, not its apex");
        assertEquals(List.of(API), addresses(dns, "sqs.eu-west-1.amazonaws.com", CLIENT),
                "A service without an endpoint keeps the ordinary routed address");
        assertEquals(List.of(API), addresses(dns, "inspector-scan.us-west-2.amazonaws.com", CLIENT));
        assertEquals(List.of(API), addresses(dns, "vpce-0123-abcd.inspector-scan.eu-west-1.vpce.amazonaws.com",
                CLIENT), "Only the private name is answered");
        assertEquals(List.of(API), addresses(dns, "inspector-scan.eu-west-1.amazonaws.com", OTHER_VPC_CLIENT),
                "Another VPC's client does not see this VPC's private DNS");
        assertEquals(List.of(CONTROL), addresses(dns, "inspector-scan.eu-west-1.amazonaws.com", "172.17.0.20"));
    }

    @Test
    void aGatewayEndpointStillWinsForItsOwnNames() {
        EmbeddedDnsServer dns = server(true, NAMES, Set.of("s3"));

        assertEquals(List.of(S3), addresses(dns, "s3.eu-west-1.amazonaws.com", CLIENT));
        assertEquals(List.of(INTERFACE), addresses(dns, "logs.eu-west-1.amazonaws.com", CLIENT));
    }

    @Test
    void routingOffAndNoEndpointKeepTheirAnswers() {
        assertEquals(List.of(CONTROL), addresses(server(false, NAMES, Set.of()),
                "inspector-scan.eu-west-1.amazonaws.com", CLIENT), "Routing off keeps the emulator address");
        assertEquals(List.of(API), addresses(server(true, Set.of(), Set.of()),
                "inspector-scan.eu-west-1.amazonaws.com", CLIENT));
    }

    @Test
    void aFailingLookupKeepsTheOrdinaryRoutedAddress() {
        DnsClientVpcSource failing = new DnsClientVpcSource() {
            @Override
            public Optional<ClientVpc> vpcForClient(String clientAddress) {
                return CLIENT.equals(clientAddress) ? Optional.of(VPC) : Optional.empty();
            }

            @Override
            public Set<String> interfaceEndpointNames(String clientAddress) {
                throw new IllegalStateException("topology unavailable");
            }
        };
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                List.of(), List.of(), List.of(failing), true, List.of(), null);
        assertEquals(List.of(API), addresses(dns, "inspector-scan.eu-west-1.amazonaws.com", CLIENT));
    }

    @Test
    void privateNamesMatchExactlyOrBelowAWildcard() {
        assertTrue(EmbeddedDnsServer.isInterfaceEndpointName("logs.eu-west-1.amazonaws.com.", NAMES));
        assertTrue(EmbeddedDnsServer.isInterfaceEndpointName("a.b.dkr.ecr.eu-west-1.amazonaws.com", NAMES));
        assertFalse(EmbeddedDnsServer.isInterfaceEndpointName("xlogs.eu-west-1.amazonaws.com", NAMES));
        assertFalse(EmbeddedDnsServer.isInterfaceEndpointName("a.logs.eu-west-1.amazonaws.com", NAMES));
        assertFalse(EmbeddedDnsServer.isInterfaceEndpointName("logs.eu-west-1.amazonaws.com", Set.of()));
    }

    private static EmbeddedDnsServer server(boolean enabled, Set<String> names, Set<String> gateway) {
        Map<String, DnsClientVpcSource.ClientVpc> clients = Map.of(CLIENT, VPC, OTHER_VPC_CLIENT, OTHER_VPC);
        DnsClientVpcSource source = new DnsClientVpcSource() {
            @Override
            public Optional<ClientVpc> vpcForClient(String clientAddress) {
                return Optional.ofNullable(clients.get(clientAddress));
            }

            @Override
            public Set<String> gatewayEndpointServices(String clientAddress) {
                return CLIENT.equals(clientAddress) ? gateway : Set.of();
            }

            @Override
            public Set<String> interfaceEndpointNames(String clientAddress) {
                return CLIENT.equals(clientAddress) ? names : Set.of();
            }
        };
        return new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                List.of(), List.of(), List.of(source), enabled, List.of(), null);
    }

    private static List<String> addresses(EmbeddedDnsServer server, String name, String client) {
        return server.planQuery(name, client, CONTROL, 1).answer().orElseThrow().addresses();
    }
}
