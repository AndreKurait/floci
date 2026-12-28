package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudmap.CloudMapDnsRecordSource;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.route53.model.VpcAssociation;
import io.floci.core.dns.DnsRecord;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
class PrivateHostedZoneVpcScopeIntegrationTest {

    @Inject
    Route53Service route53;

    @Inject
    Route53DnsRecordSource records;

    @Inject
    EmulatorConfig config;

    @Inject
    CloudMapService cloudMap;

    @Inject
    CloudMapDnsRecordSource cloudMapRecords;

    @TestHTTPResource
    URI endpoint;

    private final List<String> zones = new ArrayList<>();
    private final List<String> namespaces = new ArrayList<>();
    private final List<String> services = new ArrayList<>();
    private Ec2Client sdk;
    private String firstVpc;
    private String secondVpc;

    @BeforeEach
    void createVpcIdentities() {
        sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        firstVpc = sdk.createVpc(request -> request.cidrBlock("10.73.0.0/16")).vpc().vpcId();
        secondVpc = sdk.createVpc(request -> request.cidrBlock("10.74.0.0/16")).vpc().vpcId();
    }

    @AfterEach
    void deleteOwnedResources() {
        try {
            for (String service : services.reversed()) {
                cloudMap.deregisterInstance(service, "task-1", "us-east-1");
                cloudMap.deleteService(service);
            }
            for (String namespace : namespaces.reversed()) {
                cloudMap.deleteNamespace(namespace, "us-east-1");
            }
            for (String id : zones.reversed()) {
                List<Map<String, Object>> deletes = route53.listResourceRecordSets(id, null, null, 100).stream()
                        .filter(record -> !"NS".equals(record.getType()) && !"SOA".equals(record.getType()))
                        .map(record -> Map.<String, Object>of("action", "DELETE", "rrs", record)).toList();
                if (!deletes.isEmpty()) {
                    route53.changeResourceRecordSets(id, deletes, null);
                }
                route53.deleteHostedZone(id);
            }
            if (firstVpc != null) {
                sdk.deleteVpc(request -> request.vpcId(firstVpc));
            }
            if (secondVpc != null) {
                sdk.deleteVpc(request -> request.vpcId(secondVpc));
            }
        } finally {
            if (sdk != null) {
                sdk.close();
            }
        }
    }

    @Test
    void associatedVpcGetsPrivateAnswerAndOtherVpcGetsPublicAnswer() {
        String name = uniqueName();
        addAddress(zone(name, firstVpc), "api." + name, "10.73.1.7");
        addAddress(zone(name, null), "api." + name, "203.0.113.7");

        assertEquals(List.of("10.73.1.7"), answer("api." + name, "192.0.2.10").orElseThrow().addresses());
        assertEquals(List.of("203.0.113.7"), answer("api." + name, "192.0.2.20").orElseThrow().addresses());
    }

    @Test
    void unknownCallerCannotSuppressThePublicAnswerWithAnUnrelatedPrivateZone() {
        String name = uniqueName();
        addAddress(zone(name, firstVpc), "api." + name, "10.73.1.7");
        addAddress(zone(name, null), "api." + name, "203.0.113.7");

        assertEquals(List.of("203.0.113.7"), answer("api." + name, null).orElseThrow().addresses());
    }

    @Test
    void unassociatedPrivateZoneDoesNotClaimTheName() {
        String name = uniqueName();
        addAddress(zone(name, firstVpc), "api." + name, "10.73.1.7");

        assertTrue(answer("api." + name, "192.0.2.20").isEmpty(),
                "An unassociated private zone must leave the name to public resolution");
    }

    @Test
    void moreSpecificZoneInAnotherVpcDoesNotHideTheAssociatedParent() {
        String parent = uniqueName();
        String child = "child." + parent;
        addAddress(zone(parent, firstVpc), "api." + child, "10.73.1.7");
        addAddress(zone(child, secondVpc), "api." + child, "10.74.1.7");

        assertEquals(List.of("10.73.1.7"), answer("api." + child, "192.0.2.10").orElseThrow().addresses());
        assertEquals(List.of("10.74.1.7"), answer("api." + child, "192.0.2.20").orElseThrow().addresses());
    }

    @Test
    void associatedPrivateNegativeAnswerDoesNotFallBackToPublicRecords() {
        String name = uniqueName();
        zone(name, firstVpc);
        addAddress(zone(name, null), "api." + name, "203.0.113.7");

        assertEquals(3, answer("api." + name, "192.0.2.10").orElseThrow().responseCode());
    }

    @Test
    void associationAndDisassociationChangeSubsequentAnswers() {
        String name = uniqueName();
        String privateZone = zone(name, firstVpc);
        addAddress(privateZone, "api." + name, "10.73.1.7");
        addAddress(zone(name, null), "api." + name, "203.0.113.7");
        assertEquals(List.of("203.0.113.7"), answer("api." + name, "192.0.2.20").orElseThrow().addresses());

        route53.associateVpcWithHostedZone(privateZone, new VpcAssociation(secondVpc, "us-east-1"), null);
        assertEquals(List.of("10.73.1.7"), answer("api." + name, "192.0.2.20").orElseThrow().addresses());

        route53.disassociateVpcFromHostedZone(privateZone, new VpcAssociation(secondVpc, "us-east-1"), null);
        assertEquals(List.of("203.0.113.7"), answer("api." + name, "192.0.2.20").orElseThrow().addresses());
    }

    @Test
    void vpcIdWithoutMatchingAccountAndRegionDoesNotGrantVisibility() {
        String name = uniqueName();
        addAddress(zone(name, firstVpc), "api." + name, "10.73.1.7");
        for (DnsClientVpcSource.ClientVpc origin : List.of(
                new DnsClientVpcSource.ClientVpc("222222222222", "us-east-1", firstVpc),
                new DnsClientVpcSource.ClientVpc(config.defaultAccountId(), "us-west-2", firstVpc))) {
            EmbeddedDnsServer server = new EmbeddedDnsServer(List.of(), List.of(records),
                    List.of(), List.of(address -> Optional.of(origin)));
            assertTrue(server.planQuery("api." + name, "192.0.2.10", "127.0.0.1", 1).answer().isEmpty());
        }
    }

    @Test
    void cloudMapPrivateAnswersFollowBackingZoneAssociationsInEitherSourceOrder() {
        String name = uniqueName();
        String namespace = cloudMapNamespace(name, firstVpc);
        register(namespace, "api", "10.73.1.7");
        for (List<DnsRecordSource> sources : sourceOrders()) {
            assertEquals(List.of("10.73.1.7"),
                    answer("api." + name, "192.0.2.10", sources).orElseThrow().addresses());
            assertTrue(answer("api." + name, "192.0.2.20", sources).isEmpty());
            assertTrue(answer("api." + name, null, sources).isEmpty());
        }

        String backingZone = cloudMap.getNamespace(namespace).getHostedZoneId();
        route53.associateVpcWithHostedZone(backingZone, new VpcAssociation(secondVpc, "us-east-1"), null);
        for (List<DnsRecordSource> sources : sourceOrders()) {
            assertEquals(List.of("10.73.1.7"),
                    answer("api." + name, "192.0.2.20", sources).orElseThrow().addresses());
        }
        route53.disassociateVpcFromHostedZone(backingZone, new VpcAssociation(secondVpc, "us-east-1"), null);
        assertTrue(answer("api." + name, "192.0.2.20", List.of(cloudMapRecords)).isEmpty());
    }

    @Test
    void associatedChildZoneNegativeAnswerCannotFallThroughToParentCloudMapNamespace() {
        String parent = uniqueName();
        register(cloudMapNamespace(parent, firstVpc), "api.child", "10.73.1.7");
        zone("child." + parent, firstVpc);

        for (List<DnsRecordSource> sources : sourceOrders()) {
            assertEquals(3, answer("api.child." + parent, "192.0.2.10", sources).orElseThrow().responseCode());
        }
    }

    @Test
    void associatedPrivateZoneNegativeAnswerCannotFallThroughToPublicCloudMapNamespace() {
        String name = uniqueName();
        register(cloudMapNamespace(name, null), "api", "203.0.113.7");
        zone(name, firstVpc);

        for (List<DnsRecordSource> sources : sourceOrders()) {
            assertEquals(3, answer("api." + name, "192.0.2.10", sources).orElseThrow().responseCode());
            assertEquals(List.of("203.0.113.7"),
                    answer("api." + name, "192.0.2.20", sources).orElseThrow().addresses());
            assertEquals(List.of("203.0.113.7"),
                    answer("api." + name, null, sources).orElseThrow().addresses());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 28})
    void publicAddressAnswersRespectTheQueryingVpcPrivateAuthority(int type) {
        String name = uniqueName();
        zone(name, firstVpc);
        String value = type == 1 ? "192.0.2.71" : "2001:db8::71";
        addRecord(zone(name, null), "api." + name, type == 1 ? "A" : "AAAA", value);

        assertEquals(List.of(new DnsRecord.Address(type, value)),
                answer("api." + name, "192.0.2.20", type).orElseThrow().records());
        assertEquals(List.of(new DnsRecord.Address(type, value)),
                answer("api." + name, null, type).orElseThrow().records());
        DnsAnswer privateAnswer = answer("api." + name, "192.0.2.10", type).orElseThrow();
        assertEquals(3, privateAnswer.responseCode());
        assertTrue(privateAnswer.records().isEmpty(),
                "An associated private zone must not fall through to a public address record");
    }

    @Test
    void publicChildZoneNegativeAnswerCannotFallThroughToParentCloudMapNamespace() {
        String parent = uniqueName();
        register(cloudMapNamespace(parent, null), "api.child", "203.0.113.7");
        zone("child." + parent, null);

        for (List<DnsRecordSource> sources : sourceOrders()) {
            assertEquals(3, answer("api.child." + parent, null, sources).orElseThrow().responseCode());
        }
    }

    @Test
    void ambiguousPublicZoneCannotBeResolvedThroughCloudMapRegistration() {
        String name = uniqueName();
        register(cloudMapNamespace(name, null), "api", "203.0.113.7");
        zone(name, null);

        for (List<DnsRecordSource> sources : sourceOrders()) {
            assertEquals(5, answer("api." + name, null, sources).orElseThrow().responseCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "CNAME", "NS"})
    void publicRegistrationPreservesExplicitRecordsAndDelegation(String type) {
        String name = uniqueName();
        String namespace = cloudMapNamespace(name, null);
        register(namespace, "api.child", "203.0.113.7");
        String backingZone = cloudMap.getNamespace(namespace).getHostedZoneId();
        ResourceRecordSet stored = new ResourceRecordSet();
        stored.setName(("NS".equals(type) ? "child." : "api.child.") + name);
        stored.setType(type);
        stored.setTtl(60L);
        stored.setRecords(List.of(new ResourceRecord(switch (type) {
            case "A" -> "192.0.2.72";
            case "CNAME" -> "ip-192-0-2-73.ec2.internal.";
            default -> "target.example.";
        })));
        route53.changeResourceRecordSets(
                backingZone, List.of(Map.of("action", "CREATE", "rrs", stored)), null);
        try {
            for (List<DnsRecordSource> sources : sourceOrders()) {
                DnsAnswer resolved = answer("api.child." + name, null, sources).orElseThrow();
                if ("A".equals(type)) {
                    assertEquals(List.of("192.0.2.72"), resolved.addresses());
                } else if ("CNAME".equals(type)) {
                    assertEquals(List.of("192.0.2.73"), resolved.addresses());
                } else {
                    assertEquals(5, resolved.responseCode());
                }
            }
        } finally {
            route53.changeResourceRecordSets(
                    backingZone, List.of(Map.of("action", "DELETE", "rrs", stored)), null);
        }
    }

    @Test
    void publicCnameTargetRetainsTheQueryingVpcVisibility() {
        String privateName = uniqueName();
        addAddress(zone(privateName, firstVpc), "target." + privateName, "10.73.1.7");
        String publicName = uniqueName();
        String publicZone = zone(publicName, null);
        ResourceRecordSet cname = new ResourceRecordSet();
        cname.setName("alias." + publicName);
        cname.setType("CNAME");
        cname.setTtl(30L);
        cname.setRecords(List.of(new ResourceRecord("target." + privateName)));
        route53.changeResourceRecordSets(publicZone, List.of(Map.of("action", "CREATE", "rrs", cname)), null);
        DnsLookupHelper fallback = mock(DnsLookupHelper.class);
        when(fallback.resolveIpv4(anyString())).thenReturn(List.of());
        List<DnsRecordSource> sources = new ArrayList<>();
        DnsClientVpcSource clients = address -> Optional.of(new DnsClientVpcSource.ClientVpc(
                config.defaultAccountId(), "us-east-1", "192.0.2.10".equals(address) ? firstVpc : secondVpc));
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of(), sources, List.of(), List.of(clients));
        sources.add(new Route53DnsRecordSource(route53, config, fallback, server));
        DnsAnswer visible = server.planQuery("alias." + publicName, "192.0.2.10", "127.0.0.1", 1)
                .answer().orElseThrow();
        assertEquals(List.of("10.73.1.7"), visible.addresses());
        assertEquals(30, visible.ttlSeconds());
        assertTrue(server.planQuery("alias." + publicName, "192.0.2.20", "127.0.0.1", 1)
                .answer().orElseThrow().isEmpty());
    }

    private List<List<DnsRecordSource>> sourceOrders() {
        return List.of(List.of(records, cloudMapRecords), List.of(cloudMapRecords, records));
    }

    private String cloudMapNamespace(String name, String vpc) {
        String id = (vpc == null
                ? cloudMap.createPublicDnsNamespace(name, null, null, Map.of(), "us-east-1")
                : cloudMap.createPrivateDnsNamespace(name, vpc, null, null, Map.of(), "us-east-1"))
                .getTargets().get("NAMESPACE");
        namespaces.add(id);
        return id;
    }

    private void register(String namespace, String name, String address) {
        Service service = cloudMap.createService(name, namespace, null, null,
                "{\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":60}]}", null, null, null, Map.of(), "us-east-1");
        services.add(service.getId());
        cloudMap.registerInstance(service.getId(), "task-1", null,
                Map.of("AWS_INSTANCE_IPV4", address), "us-east-1");
    }

    private Optional<DnsAnswer> answer(String name, String sourceAddress) {
        return answer(name, sourceAddress, List.of(records));
    }

    private Optional<DnsAnswer> answer(String name, String sourceAddress, List<DnsRecordSource> sources) {
        return answer(name, sourceAddress, sources, 1);
    }

    private Optional<DnsAnswer> answer(String name, String sourceAddress, int type) {
        return answer(name, sourceAddress, List.of(records), type);
    }

    private Optional<DnsAnswer> answer(String name, String sourceAddress, List<DnsRecordSource> sources, int type) {
        DnsClientVpcSource clients = address -> switch (address) {
            case "192.0.2.10" -> Optional.of(new DnsClientVpcSource.ClientVpc(
                    config.defaultAccountId(), "us-east-1", firstVpc));
            case "192.0.2.20" -> Optional.of(new DnsClientVpcSource.ClientVpc(
                    config.defaultAccountId(), "us-east-1", secondVpc));
            default -> Optional.empty();
        };
        EmbeddedDnsServer server = new EmbeddedDnsServer(
                List.of(), sources, List.of(), List.of(clients));
        return server.planQuery(name, sourceAddress, "127.0.0.1", type).answer();
    }

    private String zone(String name, String vpc) {
        VpcAssociation association = vpc == null ? null : new VpcAssociation(vpc, "us-east-1");
        String id = route53.createHostedZone(name, UUID.randomUUID().toString(), null, association).zone().getId();
        zones.add(id);
        return id;
    }

    private void addAddress(String zone, String name, String address) {
        addRecord(zone, name, "A", address);
    }

    private void addRecord(String zone, String name, String type, String value) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(60L);
        record.setRecords(List.of(new ResourceRecord(value)));
        route53.changeResourceRecordSets(zone, List.of(Map.of("action", "CREATE", "rrs", record)), null);
    }

    private static String uniqueName() {
        return "vpc-scope-" + UUID.randomUUID() + ".example";
    }

    @Test
    void privateAwsEndpointZoneOverridesSpoofingOnlyForItsAssociatedVpc() {
        String name = "endpoint-" + UUID.randomUUID() + ".amazonaws.com";
        String privateZone = zone(name, firstVpc);
        addAddress(privateZone, "api." + name, "10.73.1.7");
        DnsClientVpcSource clients = address -> switch (address) {
            case "192.0.2.10" -> Optional.of(new DnsClientVpcSource.ClientVpc(
                    config.defaultAccountId(), "us-east-1", firstVpc));
            case "192.0.2.20" -> Optional.of(new DnsClientVpcSource.ClientVpc(
                    config.defaultAccountId(), "us-east-1", secondVpc));
            default -> Optional.empty();
        };
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of(), List.of(records), List.of(),
                List.of(clients), true, List.of(), "172.17.0.1");
        assertEquals(List.of("10.73.1.7"), server.planQuery("api." + name, "192.0.2.10", "127.0.0.1", 1)
                .answer().orElseThrow().addresses());
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                server.planQuery("api." + name, "192.0.2.20", "127.0.0.1", 1).answer().orElseThrow().addresses());
        assertEquals(List.of("127.0.0.1"), server.planQuery("api." + name, "192.0.2.30", "127.0.0.1", 1)
                .answer().orElseThrow().addresses());
        assertEquals(3, server.planQuery("missing." + name, "192.0.2.10", "127.0.0.1", 1)
                .answer().orElseThrow().responseCode());
        route53.associateVpcWithHostedZone(privateZone, new VpcAssociation(secondVpc, "us-east-1"), null);
        route53.disassociateVpcFromHostedZone(privateZone, new VpcAssociation(firstVpc, "us-east-1"), null);
        assertEquals(List.of("10.73.1.7"), server.planQuery("api." + name, "192.0.2.20", "127.0.0.1", 1)
                .answer().orElseThrow().addresses());
        assertEquals(List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS),
                server.planQuery("api." + name, "192.0.2.10", "127.0.0.1", 1).answer().orElseThrow().addresses());
    }
}
