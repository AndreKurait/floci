package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigateway.ApiGatewayDnsRecordSource;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.core.dns.DnsPackets;
import io.floci.core.dns.DnsRecord;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.CreateDomainNameResponse;
import software.amazon.awssdk.services.apigateway.model.EndpointType;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.DeleteHostedZoneRequest;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.net.InetAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.core.common.dns.DnsTestQuery.alias;
import static io.floci.aws.core.common.dns.DnsTestQuery.change;
import static io.floci.aws.core.common.dns.DnsTestQuery.query;
import static io.floci.aws.core.common.dns.DnsTestQuery.rcode;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A Route 53 alias to a regional API Gateway custom domain, queried over UDP. */
@QuarkusTest
class ApiGatewayAliasDnsIntegrationTest {
    private static final String CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";

    @Inject
    EmbeddedDnsServer dns;
    @Inject
    Vertx vertx;
    @Inject
    ApiGatewayService gateways;
    @Inject
    Route53Service zones;
    @Inject
    EmulatorConfig config;
    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void anAliasToARegionalCustomDomainResolvesToTheListener() throws Exception {
        try (ApiGatewayClient apigateway = AwsTestClients.create(
                     ApiGatewayClient.builder(), "730000000001", Region.US_EAST_1);
             Route53Client route53 = AwsTestClients.create(
                     Route53Client.builder(), "730000000001", Region.US_EAST_1)) {
            String zoneName = UUID.randomUUID() + ".example.test";
            String name = "gateway." + zoneName;
            String zone = null;
            ResourceRecordSet installed = null;
            DatagramSocket listener = null;
            try {
                listener = dns.bind(vertx, "127.0.0.1", 0, false)
                        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                CreateDomainNameResponse domain = apigateway.createDomainName(r -> r.domainName(name)
                        .regionalCertificateArn(CERTIFICATE_ARN)
                        .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));
                zone = route53.createHostedZone(r -> r.name(zoneName)
                        .callerReference(UUID.randomUUID().toString())).hostedZone().id();

                installed = alias(name, "A", domain.regionalDomainName(), domain.regionalHostedZoneId(), false);
                change(route53, zone, ChangeAction.CREATE, installed);
                assertAddress(query(listener, name, 1), "127.0.0.1");

                installed = alias(name, "A", domain.regionalDomainName(), "WRONG", false);
                change(route53, zone, ChangeAction.UPSERT, installed);
                assertEquals(5, rcode(query(listener, name, 1)));

                change(route53, zone, ChangeAction.DELETE, installed);
                installed = null;
                apigateway.deleteDomainName(r -> r.domainName(name));
            } finally {
                if (listener != null) {
                    listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                }
                if (installed != null) {
                    change(route53, zone, ChangeAction.DELETE, installed);
                }
                if (zone != null) {
                    String created = zone;
                    route53.deleteHostedZone(r -> r.id(created));
                }
            }
        }
    }

    @Test
    void anAliasResolvesAnotherAccountsDomainAndIsRefusedOnceTheNameIsDuplicated() throws Exception {
        try (ApiGatewayClient owner = AwsTestClients.create(
                     ApiGatewayClient.builder(), "730000000003", Region.US_EAST_1);
             ApiGatewayClient other = AwsTestClients.create(
                     ApiGatewayClient.builder(), "730000000004", Region.EU_WEST_1);
             Route53Client route53 = AwsTestClients.create(
                     Route53Client.builder(), "730000000004", Region.US_EAST_1)) {
            String zoneName = UUID.randomUUID() + ".example.test";
            String name = "gateway." + zoneName;
            String zone = null;
            ResourceRecordSet installed = null;
            DatagramSocket listener = null;
            boolean ownerDomain = false;
            boolean otherDomain = false;
            try {
                listener = dns.bind(vertx, "127.0.0.1", 0, false)
                        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                CreateDomainNameResponse domain = owner.createDomainName(r -> r.domainName(name)
                        .regionalCertificateArn(CERTIFICATE_ARN)
                        .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));
                ownerDomain = true;
                zone = route53.createHostedZone(r -> r.name(zoneName)
                        .callerReference(UUID.randomUUID().toString())).hostedZone().id();
                installed = alias(name, "A", domain.regionalDomainName().toUpperCase(Locale.ROOT),
                        domain.regionalHostedZoneId(), false);
                change(route53, zone, ChangeAction.CREATE, installed);
                assertAddress(query(listener, name, 1), "127.0.0.1");

                other.createDomainName(r -> r.domainName(name)
                        .regionalCertificateArn(CERTIFICATE_ARN.replace("us-east-1", "eu-west-1"))
                        .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));
                otherDomain = true;
                assertEquals(5, rcode(query(listener, name, 1)));
            } finally {
                if (listener != null) {
                    listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                }
                if (installed != null) {
                    change(route53, zone, ChangeAction.DELETE, installed);
                }
                if (zone != null) {
                    String created = zone;
                    route53.deleteHostedZone(r -> r.id(created));
                }
                if (ownerDomain) {
                    owner.deleteDomainName(r -> r.domainName(name));
                }
                if (otherDomain) {
                    other.deleteDomainName(r -> r.domainName(name));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,REGIONAL", "true,REGIONAL", "false,EDGE", "true,EDGE"})
    void nativeAliasSurvivesDnsAndRoutesToItsApi(boolean managedVpc, EndpointType endpointType) throws Exception {
        StaticCredentialsProvider credentials =
                StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
        try (ApiGatewayClient api = ApiGatewayClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                     .credentialsProvider(credentials).httpClientBuilder(Apache5HttpClient.builder()).build();
             Route53Client route53 = Route53Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                     .credentialsProvider(credentials).httpClientBuilder(Apache5HttpClient.builder()).build()) {
            String domain = "api." + UUID.randomUUID() + ".example.test";
            String zone = route53.createHostedZone(r -> r.name(domain.substring(4))
                    .callerReference(UUID.randomUUID().toString())).hostedZone().id();
            String apiId = api.createRestApi(r -> r.name(domain)).id();
            boolean domainCreated = false;
            ResourceRecordSet installed = null;
            List<DnsRecordSource> sources = new ArrayList<>();
            DnsClientVpcSource.ClientVpc origin = managedVpc ? new DnsClientVpcSource.ClientVpc(
                    config.defaultAccountId(), "us-east-1", "vpc-dns-api") : null;
            EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), sources, List.of(),
                    List.of(address -> Optional.ofNullable(origin)), true);
            sources.add(new Route53DnsRecordSource(zones, config, new DnsLookupHelper(), dns));
            sources.add(new ApiGatewayDnsRecordSource(gateways, dns));
            DatagramSocket listener = dns.listen(vertx, "127.0.0.1", 0)
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            try {
                CreateDomainNameResponse target = createDomain(api, domain, endpointType);
                domainCreated = true;
                String targetName = endpointType == EndpointType.REGIONAL
                        ? target.regionalDomainName() : target.distributionDomainName();
                String targetZone = endpointType == EndpointType.REGIONAL
                        ? target.regionalHostedZoneId() : target.distributionHostedZoneId();
                ResourceRecordSet alias = alias(domain, "A", targetName, targetZone, false);
                change(route53, zone, ChangeAction.CREATE, alias);
                installed = alias;

                byte[] answer = query(listener, domain, 1);
                assertEquals(0, rcode(answer));
                assertEquals(1, ByteBuffer.wrap(answer).getShort(6));
                // Authoritative to a client in no VPC. The resolver of a VPC only offers recursion.
                assertEquals(managedVpc ? 0x0080 : 0x0400, ByteBuffer.wrap(answer).getShort(2) & 0x0480);
                String expected = managedVpc ? EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS : "127.0.0.1";
                assertArrayEquals(InetAddress.getByName(expected).getAddress(), address(answer));
                assertEquals(0, rcode(query(listener, domain, 28)));
                assertEquals(0, ByteBuffer.wrap(query(listener, domain, 28)).getShort(6));
                routeNativeApi(api, apiId, domain);

                ResourceRecordSet wrongZone = alias(domain, "A", targetName, "WRONG", false);
                change(route53, zone, ChangeAction.UPSERT, wrongZone);
                installed = wrongZone;
                assertEquals(5, rcode(query(listener, domain, 1)));
                change(route53, zone, ChangeAction.UPSERT, alias);
                installed = alias;
                assertEquals(0, rcode(query(listener, domain, 1)));

                api.deleteBasePathMapping(r -> r.domainName(domain).basePath("(none)"));
                api.deleteDomainName(r -> r.domainName(domain));
                domainCreated = false;
                assertEquals(5, rcode(query(listener, domain, 1)),
                        "An orphaned alias cannot become an arbitrary public endpoint");
                CreateDomainNameResponse replacement = createDomain(api, domain, endpointType);
                domainCreated = true;
                alias = alias(domain, "A", endpointType == EndpointType.REGIONAL
                        ? replacement.regionalDomainName() : replacement.distributionDomainName(),
                        endpointType == EndpointType.REGIONAL
                                ? replacement.regionalHostedZoneId() : replacement.distributionHostedZoneId(), false);
                change(route53, zone, ChangeAction.UPSERT, alias);
                installed = alias;
                assertEquals(0, rcode(query(listener, domain.toUpperCase() + ".", 1)));

                change(route53, zone, ChangeAction.DELETE, alias);
                installed = null;
                assertEquals(3, rcode(query(listener, domain, 1)),
                        "Retaining the zone while pruning its API alias reproduces the native fleet failure");
            } finally {
                listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                if (installed != null) {
                    change(route53, zone, ChangeAction.DELETE, installed);
                }
                if (domainCreated) {
                    api.deleteDomainName(r -> r.domainName(domain));
                }
                api.deleteRestApi(r -> r.restApiId(apiId));
                route53.deleteHostedZone(r -> r.id(zone));
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = EndpointType.class, names = {"REGIONAL", "EDGE"})
    void declaredNonVpcAliasUsesUpstreamOnlyWhileItsNativeTargetIsValid(EndpointType type) throws Exception {
        StaticCredentialsProvider credentials =
                StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
        try (ApiGatewayClient api = ApiGatewayClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                     .credentialsProvider(credentials).httpClientBuilder(Apache5HttpClient.builder()).build();
             Route53Client route53 = Route53Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                     .credentialsProvider(credentials).httpClientBuilder(Apache5HttpClient.builder()).build()) {
            String domain = "api." + UUID.randomUUID() + ".example.test";
            String zone = null;
            boolean domainCreated = false;
            ResourceRecordSet installed = null;
            List<DnsRecordSource> sources = new ArrayList<>();
            EmbeddedDnsServer dns = new EmbeddedDnsServer(
                    List.of(), sources, List.of(), List.of(), true, List.of(domain));
            sources.add(new Route53DnsRecordSource(zones, config, new DnsLookupHelper(), dns));
            sources.add(new ApiGatewayDnsRecordSource(gateways, dns));
            DatagramSocket listener = dns.listen(vertx, "127.0.0.1", 0)
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            try {
                zone = route53.createHostedZone(r -> r.name(domain).callerReference(UUID.randomUUID().toString()))
                        .hostedZone().id();
                CreateDomainNameResponse target = createDomain(api, domain, type);
                domainCreated = true;
                String targetName = type == EndpointType.REGIONAL
                        ? target.regionalDomainName() : target.distributionDomainName();
                String targetZone = type == EndpointType.REGIONAL
                        ? target.regionalHostedZoneId() : target.distributionHostedZoneId();
                installed = alias(domain, "A", targetName, targetZone, false);
                change(route53, zone, ChangeAction.CREATE, installed);
                assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                        dns.planQuery(domain, "127.0.0.2", "127.0.0.1", 1));
                assertEquals(0, ByteBuffer.wrap(query(listener, domain, 28)).getShort(6));

                installed = ResourceRecordSet.builder().name(domain).type("A").ttl(45L)
                        .resourceRecords(record -> record.value("127.0.0.1")).build();
                change(route53, zone, ChangeAction.UPSERT, installed);
                assertArrayEquals(InetAddress.getByName("127.0.0.1").getAddress(),
                        address(query(listener, domain, 1), 45));
                installed = alias(domain, "A", targetName, "WRONG", false);
                change(route53, zone, ChangeAction.UPSERT, installed);
                assertEquals(5, rcode(query(listener, domain, 1)));
                installed = alias(domain, "A", targetName, targetZone, false);
                change(route53, zone, ChangeAction.UPSERT, installed);
                api.deleteDomainName(r -> r.domainName(domain));
                domainCreated = false;
                assertEquals(5, rcode(query(listener, domain, 1)));
            } finally {
                listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                if (installed != null) {
                    change(route53, zone, ChangeAction.DELETE, installed);
                }
                if (domainCreated) {
                    api.deleteDomainName(r -> r.domainName(domain));
                }
                if (zone != null) {
                    route53.deleteHostedZone(DeleteHostedZoneRequest.builder().id(zone).build());
                }
            }
        }
    }

    private static CreateDomainNameResponse createDomain(ApiGatewayClient api, String domain, EndpointType type) {
        return api.createDomainName(r -> {
            r.domainName(domain).endpointConfiguration(c -> c.types(type));
            String certificate = "arn:aws:acm:us-east-1:000000000000:certificate/dns-fixture";
            if (type == EndpointType.REGIONAL) {
                r.regionalCertificateArn(certificate);
            } else {
                r.certificateArn(certificate);
            }
        });
    }

    private static void routeNativeApi(ApiGatewayClient api, String id, String domain) {
        String root = api.getResources(r -> r.restApiId(id)).items().getFirst().id();
        String resource = api.createResource(r -> r.restApiId(id).parentId(root).pathPart("native-dns-probe")).id();
        api.putMethod(r -> r.restApiId(id).resourceId(resource).httpMethod("GET").authorizationType("NONE"));
        api.putMethodResponse(r -> r.restApiId(id).resourceId(resource).httpMethod("GET").statusCode("200"));
        api.putIntegration(r -> r.restApiId(id).resourceId(resource).httpMethod("GET").type(IntegrationType.MOCK)
                .requestTemplates(Map.of("application/json", "{\"statusCode\":200}")));
        api.putIntegrationResponse(r -> r.restApiId(id).resourceId(resource).httpMethod("GET").statusCode("200")
                .responseTemplates(Map.of("application/json", "{\"nativeGateway\":\"reached\"}")));
        api.createDeployment(r -> r.restApiId(id).stageName("prod"));
        api.createBasePathMapping(r -> r.domainName(domain).restApiId(id).stage("prod"));
        given().header("Host", domain).when().get("/native-dns-probe").then()
                .statusCode(200).body("nativeGateway", equalTo("reached"));
    }

    private static byte[] address(byte[] answer) {
        return address(answer, 60);
    }

    private static byte[] address(byte[] answer, int ttlSeconds) {
        ByteBuffer packet = ByteBuffer.wrap(answer);
        packet.position(12);
        DnsPackets.readName(packet, answer);
        packet.getInt();
        DnsPackets.readName(packet, answer);
        assertEquals(1, packet.getShort());
        packet.getShort();
        assertEquals(ttlSeconds, packet.getInt());
        assertEquals(4, packet.getShort());
        byte[] value = new byte[4];
        packet.get(value);
        return value;
    }
    private static void assertAddress(byte[] answer, String address) {
        ByteBuffer packet = ByteBuffer.wrap(answer);
        assertEquals(0, rcode(answer));
        assertEquals(1, packet.getShort(6));
        packet.position(12);
        DnsPackets.readName(packet, answer);
        packet.getInt();
        DnsPackets.readName(packet, answer);
        assertEquals(1, packet.getShort());
        assertEquals(1, packet.getShort());
        packet.getInt();
        assertEquals(4, packet.getShort());
        byte[] value = new byte[4];
        packet.get(value);
        assertArrayEquals(new DnsRecord.Address(1, address).data(), value);
    }
}
