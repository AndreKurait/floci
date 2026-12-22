package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2DnsOwnerFixture;
import io.floci.aws.services.elbv2.ElbV2DnsRecordSource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AWS endpoint spoofing answers every name under an AWS suffix with Floci. An alias or CNAME that a public hosted zone
 * holds there leads to its load balancer all the same, as in any other zone, unless an AWS endpoint has the name.
 */
class AliasUnderAwsSuffixDnsTest {
    private static final String ACCOUNT = "111111111111";
    private static final String FLOCI = "172.18.0.2";
    private static final String CLIENT = "10.87.1.10";
    private static final String OUTSIDE = "172.18.0.20";
    private static final ClientVpc VPC = new ClientVpc(ACCOUNT, "us-east-1", "vpc-caller");
    private static final String BALANCER = "alb-1.us-east-1.elb.amazonaws.com";
    private static final String SECOND = "alb-2.us-east-1.elb.amazonaws.com";
    private static final String ZONE = "us-east-1.example.amazonaws.com";
    private static final String API = EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS;
    private static final String ALB = EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS;

    private final List<DnsRecordSource> records = new ArrayList<>();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ElbV2Service balancers = mock(ElbV2Service.class);
    private EmbeddedDnsServer dns;
    private Route53Service route53;
    private String zone;

    @BeforeEach
    void loadBalancerWithAZoneUnderAnAwsSuffix() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.dns().extraSuffixes()).thenReturn(Optional.empty());
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(443);
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApiUpstreamHost()).thenReturn(Optional.of("172.18.0.9"));
        EmulatorConfig.Route53ServiceConfig nameservers = mock(EmulatorConfig.Route53ServiceConfig.class);
        when(config.services().route53()).thenReturn(nameservers);
        route53 = new Route53Service(storage, config, new RegionResolver("us-east-1", ACCOUNT), mock(Ec2Service.class));
        dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()), records, List.of(),
                List.of(address -> CLIENT.equals(address) ? Optional.of(VPC) : Optional.empty()), true, List.of());
        records.add(new Route53DnsRecordSource(route53, config, new DnsLookupHelper(), dns));
        records.add(new ElbV2DnsRecordSource(balancers, dns, config));
        ElbV2DnsOwnerFixture.awsDnsNames(balancers);
        loadBalancer(BALANCER);
        loadBalancer(SECOND);
        zone = zone(ZONE);
    }

    private void loadBalancer(String dnsName) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":loadbalancer/app/"
                + dnsName.substring(0, dnsName.indexOf('.')) + "/1");
        balancer.setRegion("us-east-1");
        balancer.setType("application");
        balancer.setScheme("internet-facing");
        balancer.setDnsName(dnsName);
        balancer.setCanonicalHostedZoneId("ZALB");
        ElbV2DnsOwnerFixture.targets(balancers, dnsName, balancer);
        Listener listener = new Listener();
        listener.setProtocol("HTTPS");
        listener.setPort(443);
        ElbV2DnsOwnerFixture.listeners(balancers, balancer, listener);
    }

    @Test
    void anAliasUnderAnAwsSuffixAnswersAsTheSameAliasInAnyOtherZone() {
        String elsewhere = zone("example.test");
        for (String label : List.of("alias", "cname")) {
            String type = "alias".equals(label) ? "A" : "CNAME";
            put(zone, record(label + "." + ZONE, type, BALANCER));
            put(elsewhere, record(label + ".example.test", type, BALANCER));
            for (String client : List.of(CLIENT, OUTSIDE)) {
                assertEquals(addresses(label + ".example.test", client), addresses(label + "." + ZONE, client),
                        label + " from " + client);
            }
        }
        assertEquals(List.of(ALB), addresses("ALIAS." + ZONE, CLIENT), "the load balancer's own transport in a VPC");
        assertEquals(List.of(FLOCI), addresses("cname." + ZONE, CLIENT), "as the load balancer's DNS name answers");
        assertEquals(List.of(FLOCI), addresses("alias." + ZONE, OUTSIDE));
        assertEquals(List.of(ALB), dns.resolveOwnedName("alias." + ZONE, 1, FLOCI, VPC).orElseThrow().addresses(),
                "the target of another record resolves as a query for it");
        assertEquals(List.of(), addresses("alias." + ZONE, CLIENT, 28));
    }

    /** As while a name moves from one load balancer to another: whichever is drawn, the answer is a load balancer's. */
    @Test
    void weightedAliasesOfTwoLoadBalancersAnswerWithOneOfThem() {
        for (String balancer : List.of(BALANCER, SECOND)) {
            ResourceRecordSet weighted = record("moving." + ZONE, "A", balancer);
            weighted.setSetIdentifier(balancer);
            weighted.setWeight(1L);
            put(zone, weighted);
        }
        for (int draw = 0; draw < 20; draw++) {
            assertEquals(List.of(ALB), addresses("moving." + ZONE, CLIENT));
        }
    }

    @Test
    void everyOtherNameUnderAnAwsSuffixKeepsFlocisAnswer() {
        put(zone, record("alias." + ZONE, "A", BALANCER));
        put(zone, record("gone." + ZONE, "A", "alb-3.us-east-1.elb.amazonaws.com"));
        ResourceRecordSet plain = new ResourceRecordSet();
        plain.setName("plain." + ZONE);
        plain.setType("A");
        plain.setTtl(60L);
        plain.setRecords(List.of(new ResourceRecord("192.0.2.50")));
        put(zone, plain);
        String endpoint = "sts.us-east-1.amazonaws.com";
        put(zone("us-east-1.amazonaws.com"), record(endpoint, "A", BALANCER));

        for (String name : List.of("missing." + ZONE, "gone." + ZONE, "plain." + ZONE, ZONE, endpoint)) {
            assertEquals(List.of(API), addresses(name, CLIENT), name);
            assertEquals(List.of(FLOCI), addresses(name, OUTSIDE), name);
            assertEquals(List.of(API), dns.resolveOwnedName(name, 1, FLOCI, VPC).orElseThrow().addresses(), name);
        }
    }

    private List<String> addresses(String name, String client) {
        return addresses(name, client, 1);
    }

    private List<String> addresses(String name, String client, int type) {
        return dns.planQuery(name, client, FLOCI, type).answer().orElseThrow().addresses();
    }

    private String zone(String name) {
        return route53.createHostedZone(name, name, null, null).zone().getId();
    }

    private void put(String zoneId, ResourceRecordSet record) {
        route53.changeResourceRecordSets(zoneId, List.of(Map.of("action", "UPSERT", "rrs", record)), null);
    }

    private static ResourceRecordSet record(String name, String type, String balancer) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        if ("CNAME".equals(type)) {
            record.setTtl(60L);
            record.setRecords(List.of(new ResourceRecord(balancer)));
            return record;
        }
        AliasTarget target = new AliasTarget();
        target.setDnsName(balancer);
        target.setHostedZoneId("ZALB");
        record.setAliasTarget(target);
        return record;
    }
}
