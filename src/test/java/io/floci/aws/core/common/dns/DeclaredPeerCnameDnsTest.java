package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.core.dns.DnsRecord;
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
 * A public hosted zone leads to a public peer that is served outside Floci by a CNAME. A client in a VPC reaches the peer
 * at the routed address only, so the name of the record answers with it as the peer's own name does.
 */
class DeclaredPeerCnameDnsTest {
    private static final String ACCOUNT = "111111111111";
    private static final String FLOCI = "172.18.0.2";
    private static final String CLIENT = "10.87.1.10";
    private static final String OUTSIDE = "172.18.0.20";
    private static final ClientVpc VPC = new ClientVpc(ACCOUNT, "us-east-1", "vpc-caller");
    private static final String PEER = "api.cell-1.peer.example";
    private static final String PEER_ADDRESS = "172.18.0.9";
    private static final String NAME = "api.peer.example";
    private static final String ROUTED = EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS;

    private final DnsLookupHelper lookup = mock(DnsLookupHelper.class);
    private EmbeddedDnsServer dns;
    private Route53Service route53;
    private String zone;

    @BeforeEach
    void aZoneWithACnameToThePeer() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.dns().extraSuffixes()).thenReturn(Optional.empty());
        EmulatorConfig.Route53ServiceConfig nameservers = mock(EmulatorConfig.Route53ServiceConfig.class);
        when(config.services().route53()).thenReturn(nameservers);
        when(lookup.resolveIpv4(anyString())).thenReturn(List.of(PEER_ADDRESS));
        route53 = new Route53Service(storage, config, new RegionResolver("us-east-1", ACCOUNT), mock(Ec2Service.class));
        List<DnsRecordSource> records = new ArrayList<>();
        dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()), records, List.of(),
                List.of(address -> CLIENT.equals(address) ? Optional.of(VPC) : Optional.empty()), true,
                List.of(PEER, NAME, "peer.example"));
        records.add(new Route53DnsRecordSource(route53, config, lookup, dns));
        zone = route53.createHostedZone("peer.example", "peer.example", null, null).zone().getId();
        put(NAME, "CNAME", PEER);
    }

    @Test
    void aClientInAVpcGetsTheRoutedAddressOfThePeerTheCnameLeadsTo() {
        assertEquals(List.of(ROUTED), addresses(PEER, CLIENT, 1), "the peer's own name");
        assertEquals(List.of(ROUTED), addresses(NAME, CLIENT, 1));
        assertEquals(List.of(ROUTED), addresses("API.peer.example", CLIENT, 1));
        DnsAnswer ipv6 = answer(NAME, CLIENT, 28);
        assertEquals(0, ipv6.responseCode());
        assertEquals(List.of(), ipv6.addresses());

        put("second.peer.example", "CNAME", NAME);
        assertEquals(List.of(ROUTED), addresses("second.peer.example", CLIENT, 1), "a CNAME to that name");
    }

    @Test
    void everyOtherClientAndTargetKeepsItsAnswer() {
        assertEquals(List.of(PEER_ADDRESS), addresses(NAME, OUTSIDE, 1), "outside a VPC, where the peer's host answers");

        put("elsewhere.peer.example", "CNAME", "undeclared.example");
        assertEquals(List.of(PEER_ADDRESS), addresses("elsewhere.peer.example", CLIENT, 1), "a target that is no peer");

        put(PEER, "A", "198.51.100.7");
        for (String client : List.of(CLIENT, OUTSIDE)) {
            assertEquals(List.of("198.51.100.7"), addresses(NAME, client, 1), "the zone's own record of the peer");
        }
    }

    /** A record of another type is the zone's word on the name, but not one beneath it or those that every zone has. */
    @Test
    void aPeerWithARecordOfAnotherTypeHasTheZonesAnswer() {
        put("beneath." + PEER, "A", "198.51.100.7");
        assertEquals(List.of(ROUTED), addresses(PEER, CLIENT, 1));
        assertEquals(List.of(ROUTED), addresses("peer.example", CLIENT, 1), "the zone's own name");

        for (String name : List.of(PEER, "peer.example")) {
            put(name, "AAAA", "2001:db8::7");
            for (String client : List.of(CLIENT, OUTSIDE)) {
                DnsAnswer ipv4 = answer(name, client, 1);
                assertEquals(0, ipv4.responseCode());
                assertEquals(List.of(), ipv4.records());
                assertEquals("peer.example.", ipv4.authority().name());
                assertEquals(List.of(new DnsRecord.Address(28, "2001:db8::7")), answer(name, client, 28).records());
            }
        }
    }

    @Test
    void aPeerWithATextRecordHasNoAddress() {
        put(PEER, "TXT", "\"owner\"");
        assertEquals(List.of(), answer(PEER, CLIENT, 1).records());

        put(PEER, "A", "198.51.100.7");
        assertEquals(List.of("198.51.100.7"), addresses(PEER, CLIENT, 1));
    }

    private List<String> addresses(String name, String client, int type) {
        return answer(name, client, type).addresses();
    }

    private DnsAnswer answer(String name, String client, int type) {
        return dns.planQuery(name, client, FLOCI, type).answer().orElseThrow();
    }

    private void put(String name, String type, String value) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(60L);
        record.setRecords(List.of(new ResourceRecord(value)));
        route53.changeResourceRecordSets(zone, List.of(Map.of("action", "UPSERT", "rrs", record)), null);
    }
}
