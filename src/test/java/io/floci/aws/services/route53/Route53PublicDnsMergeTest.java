package io.floci.aws.services.route53;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsLookupHelper;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Route53PublicDnsMergeTest {
    private final Route53Service zones = mock(Route53Service.class);
    private final DnsLookupHelper lookup = mock(DnsLookupHelper.class);
    private final EmbeddedDnsServer server = mock(EmbeddedDnsServer.class);
    private final Route53DnsRecordSource source = new Route53DnsRecordSource(zones, null, lookup, server);

    @Test
    void publicCnameKeepsItsOwnedTargetAnswerAndTheShorterTtl() {
        String name = "api.example.test.";
        publish(name, List.of(record(name, "CNAME", "target.example.test.", 41)));
        when(server.resolveOwnedName("target.example.test", 1, (ClientVpc) null))
                .thenReturn(Optional.of(DnsAnswer.records(List.of("192.0.2.17"), 17)));

        DnsAnswer answer = source.resolveAuthoritative(name, 1, null, null).orElseThrow();

        assertEquals(0, answer.responseCode());
        assertEquals(List.of("192.0.2.17"), answer.addresses());
        assertEquals(17, answer.ttlSeconds());
        assertNotNull(answer.authority());
        assertTrue(answer.aliased());
        verify(server).resolveOwnedName("target.example.test", 1, (ClientVpc) null);
        verifyNoInteractions(lookup);
    }

    @Test
    void anAliasAnswerSaysItsTargetServesTheNameAndAPlainRecordsDoesNot() {
        String name = "api.example.test.";
        ResourceRecordSet alias = record(name, "A", "unused", 60);
        alias.setTtl(null);
        alias.setRecords(null);
        AliasTarget target = new AliasTarget();
        target.setHostedZoneId("Z1");
        target.setDnsName("lb.example.net.");
        alias.setAliasTarget(target);
        publish(name, List.of(alias));
        when(server.resolvePublicAliasTarget(name, "lb.example.net.", "Z1", 1, null, (ClientVpc) null))
                .thenReturn(Optional.of(DnsAnswer.records(List.of("198.51.100.1"), 60)));

        DnsAnswer answer = source.resolveAuthoritative(name, 1, null, null).orElseThrow();
        assertEquals(List.of("198.51.100.1"), answer.addresses());
        assertTrue(answer.aliased());

        publish(name, List.of(record(name, "A", "192.0.2.10", 60)));
        answer = source.resolveAuthoritative(name, 1, null, null).orElseThrow();
        assertEquals(List.of("192.0.2.10"), answer.addresses());
        assertFalse(answer.aliased());
    }

    @Test
    void aDelegationRefusesTheParentAnswerBeforeChasingItsCname() {
        String name = "api.sub.example.test.";
        publish(name, List.of(record(name, "CNAME", "target.example.test.", 41),
                record("sub.example.test.", "NS", "ns.example.net.", 60)));

        DnsAnswer answer = source.resolveAuthoritative(name, 1, null, null).orElseThrow();

        assertEquals(5, answer.responseCode());
        assertEquals(List.of(), answer.addresses());
        verifyNoInteractions(server, lookup);
    }

    private void publish(String name, List<ResourceRecordSet> records) {
        List<ResourceRecordSet> all = new ArrayList<>(records);
        all.add(record("example.test.", "SOA",
                "ns.example.test. hostmaster.example.test. 1 60 60 60 60", 60));
        when(zones.publicDnsZones(name)).thenReturn(List.of(
                new Route53Service.PublicDnsZone("example.test.", records, all)));
    }

    private static ResourceRecordSet record(String name, String type, String value, long ttl) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(ttl);
        record.setRecords(List.of(new ResourceRecord(value)));
        return record;
    }
}
