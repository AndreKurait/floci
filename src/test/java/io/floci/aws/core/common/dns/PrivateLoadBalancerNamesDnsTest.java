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
import io.floci.aws.services.elbv2.ElbV2VpcNetworkManager;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The names that {@code floci.services.elbv2.private-name-labels} gives a load balancer, as a client's resolver sees them. */
class PrivateLoadBalancerNamesDnsTest {
    private static final String ACCOUNT = "111111111111";
    private static final String FLOCI = "172.18.0.2";
    private static final String CLIENT = "10.87.1.10";
    private static final String OUTSIDE = "172.18.0.20";
    private static final ClientVpc VPC = new ClientVpc(ACCOUNT, "us-east-1", "vpc-caller");
    private static final String BALANCER = "alb-1.us-east-1.elb.amazonaws.com";
    private static final List<String> PRIVATE = List.of("10.87.1.20", "10.87.2.20");

    private final List<DnsRecordSource> records = new ArrayList<>();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ElbV2Service balancers = mock(ElbV2Service.class);
    private final ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
    private final LoadBalancer balancer = new LoadBalancer();
    private EmbeddedDnsServer dns;
    private Route53Service route53;

    @BeforeEach
    void anInternetFacingLoadBalancerWhoseNodesDoNotServeYet() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.dns().extraSuffixes()).thenReturn(Optional.empty());
        EmulatorConfig.Route53ServiceConfig nameservers = mock(EmulatorConfig.Route53ServiceConfig.class);
        when(config.services().route53()).thenReturn(nameservers);
        labels("private", "all.private");
        route53 = new Route53Service(storage, config, new RegionResolver("us-east-1", ACCOUNT), mock(Ec2Service.class));
        dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()), records, List.of(),
                List.of(address -> CLIENT.equals(address) ? Optional.of(VPC) : Optional.empty()), true, List.of());
        records.add(new Route53DnsRecordSource(route53, config, new DnsLookupHelper(), dns));
        records.add(new ElbV2DnsRecordSource(balancers, dns, config, networks));
        when(networks.frontendsEnabled()).thenReturn(true);
        balancer.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":loadbalancer/app/alb-1/1");
        balancer.setRegion("us-east-1");
        balancer.setType("application");
        balancer.setScheme("internet-facing");
        balancer.setDnsName(BALANCER);
        ElbV2DnsOwnerFixture.awsDnsNames(balancers);
        ElbV2DnsOwnerFixture.targets(balancers, BALANCER, balancer);
        ElbV2DnsOwnerFixture.privateAddresses(networks, balancer, PRIVATE);
    }

    @Test
    void eachLabelLeadsEveryClientToTheInterfacesAlsoBeforeTheNodesServe() {
        for (String client : List.of(CLIENT, OUTSIDE)) {
            for (String label : List.of("private.", "all.private.", "PRIVATE.")) {
                assertEquals(PRIVATE, answer(label + BALANCER, client, 1).addresses(), label + " from " + client);
            }
            assertEquals(DnsAnswer.noData(), answer("private." + BALANCER, client, 28), "the interfaces are IPv4 only");
            assertEquals(List.of(), answer(BALANCER, client, 1).addresses(), "its own name waits for the nodes");
        }
    }

    @Test
    void aRecordOfAHostedZoneCanLeadToSuchAName() {
        String zone = route53.createHostedZone("example.test", "example.test", null, null).zone().getId();
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName("peer.example.test");
        record.setType("CNAME");
        record.setTtl(60L);
        record.setRecords(List.of(new ResourceRecord("all.private." + BALANCER)));
        route53.changeResourceRecordSets(zone, List.of(Map.of("action", "UPSERT", "rrs", record)), null);

        for (String client : List.of(CLIENT, OUTSIDE)) {
            assertEquals(PRIVATE, answer("peer.example.test", client, 1).addresses(), client);
        }
    }

    @Test
    void aLoadBalancerWithoutPrivateAddressesAnswersNone() {
        ElbV2DnsOwnerFixture.privateAddresses(networks, balancer, List.of());

        assertEquals(DnsAnswer.noData(), answer("private." + BALANCER, CLIENT, 1));
    }

    @Test
    void anyOtherNameDoesNotExist() {
        for (String name : List.of("private.gone-1.us-east-1.elb.amazonaws.com", "other." + BALANCER)) {
            assertFalse(answer(name, OUTSIDE, 1).nameExists(), name);
        }
        labels();
        assertFalse(answer("private." + BALANCER, OUTSIDE, 1).nameExists(), "without the setting");
    }

    private void labels(String... labels) {
        when(config.services().elbv2().privateNameLabels())
                .thenReturn(labels.length == 0 ? Optional.empty() : Optional.of(List.of(labels)));
    }

    private DnsAnswer answer(String name, String client, int type) {
        Optional<DnsAnswer> answer = dns.planQuery(name, client, FLOCI, type).answer();
        assertTrue(answer.isPresent(), name);
        return answer.orElseThrow();
    }
}
