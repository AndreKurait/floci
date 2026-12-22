package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EmbeddedDnsGatewayEndpointTest {
    private static final String CLIENT = "10.87.1.10";
    private static final String OTHER_CLIENT = "10.87.2.10";
    private static final String CONTROL = "172.17.0.1";
    private static final String API = EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS;
    private static final String S3 = EmulatorConfig.VpcRoutingConfig.GATEWAY_S3_ADDRESS;
    private static final String DYNAMODB = EmulatorConfig.VpcRoutingConfig.GATEWAY_DYNAMODB_ADDRESS;
    private static final DnsClientVpcSource.ClientVpc VPC =
            new DnsClientVpcSource.ClientVpc("111111111111", "eu-west-1", "vpc-isolated");

    @Test
    void sameRegionGatewayNamesAreRecognisedAndOtherServicesAreNot() {
        for (String name : List.of("s3.eu-west-1.amazonaws.com", "bucket.s3.eu-west-1.amazonaws.com",
                "Bucket.S3.EU-WEST-1.amazonaws.com.", "bucket.s3.dualstack.eu-west-1.amazonaws.com",
                "s3.dualstack.eu-west-1.amazonaws.com", "ap-111111111111.s3-accesspoint.eu-west-1.amazonaws.com",
                "bucket.s3-eu-west-1.amazonaws.com")) {
            assertEquals("s3", EmbeddedDnsServer.gatewayEndpointService(name, "eu-west-1"), name);
        }
        assertEquals("dynamodb", EmbeddedDnsServer.gatewayEndpointService("dynamodb.eu-west-1.amazonaws.com",
                "eu-west-1"));
        assertEquals("s3", EmbeddedDnsServer.gatewayEndpointService("bucket.s3.amazonaws.com", "us-east-1"));
        for (String name : List.of("bucket.s3.us-west-2.amazonaws.com", "bucket.s3.amazonaws.com",
                "111111111111.s3-control.eu-west-1.amazonaws.com", "bucket.s3-website-eu-west-1.amazonaws.com",
                "bucket.s3-website.eu-west-1.amazonaws.com", "streams.dynamodb.eu-west-1.amazonaws.com",
                "dynamodb.us-west-2.amazonaws.com", "sqs.eu-west-1.amazonaws.com", "s3.eu-west-1.example.com")) {
            assertNull(EmbeddedDnsServer.gatewayEndpointService(name, "eu-west-1"), name);
        }
    }

    @Test
    void onlyASubnetServedByTheEndpointResolvesItsServiceToTheGatewayDestination() {
        EmbeddedDnsServer dns = server(Map.of(CLIENT, Set.of("s3"), OTHER_CLIENT, Set.of()));

        assertEquals(List.of(S3), addresses(dns, "bucket.s3.eu-west-1.amazonaws.com", CLIENT));
        assertEquals(List.of(API), addresses(dns, "bucket.s3.eu-west-1.amazonaws.com", OTHER_CLIENT));
        assertEquals(List.of(API), addresses(dns, "dynamodb.eu-west-1.amazonaws.com", CLIENT),
                "An S3 endpoint must not route DynamoDB");
        assertEquals(List.of(API), addresses(dns, "sqs.eu-west-1.amazonaws.com", CLIENT),
                "An S3 endpoint must not open the rest of the public API");
        assertEquals(List.of(API), addresses(dns, "bucket.s3.us-west-2.amazonaws.com", CLIENT),
                "Another region's S3 is not behind this region's endpoint");
        assertEquals(List.of(CONTROL), addresses(dns, "bucket.s3.eu-west-1.amazonaws.com", "172.17.0.20"));
    }

    @Test
    void dynamoDbEndpointAndRoutingOffFollowTheirOwnRules() {
        assertEquals(List.of(DYNAMODB), addresses(server(Map.of(CLIENT, Set.of("dynamodb"))),
                "dynamodb.eu-west-1.amazonaws.com", CLIENT));
        assertEquals(List.of(CONTROL), addresses(server(false, Map.of(CLIENT, Set.of("s3"))),
                "bucket.s3.eu-west-1.amazonaws.com", CLIENT), "Routing off keeps the emulator address");
    }

    @Test
    void aFailingLookupKeepsTheOrdinaryRoutedAddress() {
        DnsClientVpcSource failing = new DnsClientVpcSource() {
            @Override
            public Optional<ClientVpc> vpcForClient(String clientAddress) {
                return CLIENT.equals(clientAddress) ? Optional.of(VPC) : Optional.empty();
            }

            @Override
            public Set<String> gatewayEndpointServices(String clientAddress) {
                throw new IllegalStateException("topology unavailable");
            }
        };
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                List.of(), List.of(), List.of(failing), true, List.of(), null);
        assertEquals(List.of(API), addresses(dns, "bucket.s3.eu-west-1.amazonaws.com", CLIENT));
    }

    private static EmbeddedDnsServer server(Map<String, Set<String>> services) {
        return server(true, services);
    }

    private static EmbeddedDnsServer server(boolean enabled, Map<String, Set<String>> services) {
        DnsClientVpcSource clients = new DnsClientVpcSource() {
            @Override
            public Optional<ClientVpc> vpcForClient(String clientAddress) {
                return services.containsKey(clientAddress) ? Optional.of(VPC) : Optional.empty();
            }

            @Override
            public Set<String> gatewayEndpointServices(String clientAddress) {
                return services.getOrDefault(clientAddress, Set.of());
            }
        };
        return new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                List.of(), List.of(), List.of(clients), enabled, List.of(), null);
    }

    private static List<String> addresses(EmbeddedDnsServer server, String name, String client) {
        return server.planQuery(name, client, CONTROL, 1).answer().orElseThrow().addresses();
    }
}
