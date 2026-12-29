package io.floci.aws.services.route53;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsLookupHelper;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.core.dns.DnsRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Route53PublicAliasAnswerTest {
    private static final String NAME = "api.example.test.";
    private static final String ZONE = "ZEXAMPLE";
    private final EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
    private final DnsLookupHelper lookup = mock(DnsLookupHelper.class);

    @ParameterizedTest
    @ValueSource(strings = {"identifier", "weight", "region", "failover", "healthCheck",
            "multivalue", "ttl", "values", "type", "multiple"})
    void unsupportedOrMalformedStoredAliasesAreRefusedBeforeTargetLookup(String invalid) {
        ResourceRecordSet record = alias();
        int type = 1;
        switch (invalid) {
            case "identifier" -> record.setSetIdentifier("weighted");
            case "weight" -> record.setWeight(1L);
            case "region" -> record.setRegion("eu-west-1");
            case "failover" -> record.setFailover("PRIMARY");
            case "healthCheck" -> record.setHealthCheckId("health-check");
            case "multivalue" -> record.setMultiValueAnswer(true);
            case "ttl" -> record.setTtl(60L);
            case "values" -> record.setRecords(List.of(new ResourceRecord("192.0.2.1")));
            case "type" -> {
                record.setType("TXT");
                type = 16;
            }
            case "multiple" -> record.getAliasTarget().setDnsName("other.example.test.");
            default -> throw new AssertionError(invalid);
        }
        List<ResourceRecordSet> records = "multiple".equals(invalid) ? List.of(record, alias()) : List.of(record);
        for (boolean evaluateTargetHealth : new boolean[]{false, true}) {
            record.getAliasTarget().setEvaluateTargetHealth(evaluateTargetHealth);
            assertEquals(5, source(records).resolveAuthoritative(NAME, type, "192.0.2.20").orElseThrow().responseCode());
        }
        verifyNoInteractions(dns, lookup);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void validTargetsRetainTheirTtlAndZoneAuthority(boolean explicitSimpleRecord, boolean evaluateTargetHealth) {
        when(dns.resolvePublicAliasTarget(NAME, "target.example.test.", "ZOWNED", 1, "192.0.2.20", null))
                .thenReturn(Optional.of(DnsAnswer.records(List.of("192.0.2.20"), 73)));
        ResourceRecordSet record = alias();
        record.getAliasTarget().setEvaluateTargetHealth(evaluateTargetHealth);
        if (explicitSimpleRecord) {
            record.setMultiValueAnswer(false);
        }
        DnsAnswer answer = source(List.of(record)).resolveAuthoritative(NAME, 1, "192.0.2.20").orElseThrow();
        assertEquals(List.of("192.0.2.20"), answer.addresses());
        assertEquals(73, answer.ttlSeconds());
        assertNotNull(answer.authority());
        verifyNoInteractions(lookup);
    }

    @Test
    void missingTargetsAndWrongAddressFamiliesRemainRefused() {
        when(dns.resolvePublicAliasTarget(NAME, "target.example.test.", "ZOWNED", 1, "192.0.2.20", null)).thenReturn(Optional.empty());
        assertEquals(5, source(List.of(alias())).resolveAuthoritative(NAME, 1, "192.0.2.20").orElseThrow().responseCode());
        when(dns.resolvePublicAliasTarget(NAME, "target.example.test.", "ZOWNED", 1, "192.0.2.20", null)).thenReturn(
                Optional.of(DnsAnswer.typedRecords(List.of(new DnsRecord.Address(28, "2001:db8::1")), 60)));
        assertEquals(5, source(List.of(alias())).resolveAuthoritative(NAME, 1, "192.0.2.20").orElseThrow().responseCode());
        verifyNoInteractions(lookup);
    }

    @ParameterizedTest
    @CsvSource({"false,A,1,192.0.2.9", "true,A,1,192.0.2.9", "false,AAAA,28,2001:db8::9", "true,AAAA,28,2001:db8::9"})
    void anAliasOfARecordOfItsZoneHasThatRecordsValuesAndTtl(boolean weighted, String type, int query, String address) {
        for (String zoneId : List.of(ZONE, "/hostedzone/" + ZONE)) {
            DnsAnswer answer = answer(query, beside(NAME, type, zoneId, "Address.example.test", weighted),
                    address("address.example.test.", type, 41, address));
            assertEquals(0, answer.responseCode());
            assertEquals(List.of(new DnsRecord.Address(query, address)), answer.records());
            assertEquals(41, answer.ttlSeconds());
            assertNotNull(answer.authority());
        }
        verifyNoInteractions(dns, lookup);
    }

    /** The names of a service with cells: the service's is an alias of a cell's, which is one of a load balancer. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAliasOfAnAliasOfItsZoneLeadsToTheLoadBalancerBehindIt(boolean weighted) {
        when(dns.resolvePublicAliasTarget(NAME, "balancer.example.net.", "ZBALANCER", 1, "192.0.2.20", null))
                .thenReturn(Optional.of(DnsAnswer.records(List.of("198.51.100.4", "198.51.100.5"), 60)));
        DnsAnswer answer = answer(1, beside(NAME, "A", ZONE, "cells.example.test.", weighted),
                beside("cells.example.test.", "A", ZONE, "cell-1.example.test.", weighted),
                beside("cell-1.example.test.", "A", "ZBALANCER", "balancer.example.net.", weighted));
        assertEquals(List.of("198.51.100.4", "198.51.100.5"), answer.addresses());
        assertEquals(60, answer.ttlSeconds());
        assertNotNull(answer.authority());
        verifyNoInteractions(lookup);
    }

    @Test
    void anAliasOfAWeightedGroupOfItsZoneHasTheChosenRecord() {
        ResourceRecordSet chosen = address("group.example.test.", "A", 60, "192.0.2.1");
        chosen.setSetIdentifier("chosen");
        chosen.setWeight(1L);
        ResourceRecordSet idle = address("group.example.test.", "A", 60, "192.0.2.2");
        idle.setSetIdentifier("idle");
        idle.setWeight(0L);
        assertEquals(List.of("192.0.2.1"), answer(1, beside(NAME, "A", ZONE, "group.example.test.", false),
                idle, chosen).addresses());
    }

    /** "The alias record must have the same type as the record that you're routing traffic to." */
    @ParameterizedTest
    @ValueSource(strings = {"AAAA", "CNAME", "none"})
    void anAliasWhoseRecordIsNotThereHasNoData(String there) {
        List<ResourceRecordSet> records = new ArrayList<>();
        records.add(beside(NAME, "A", ZONE, "gone.example.test.", false));
        if (!"none".equals(there)) {
            records.add(address("gone.example.test.", there, 60,
                    "AAAA".equals(there) ? "2001:db8::9" : "a.example.net."));
        }
        DnsAnswer answer = answer(1, records.toArray(ResourceRecordSet[]::new));
        assertEquals(0, answer.responseCode());
        assertTrue(answer.isEmpty());
        assertTrue(answer.nameExists());
        assertNotNull(answer.authority());
    }

    @Test
    void anAliasThatLeadsBackToItselfOrTooFarIsRefused() {
        assertEquals(5, answer(1, beside(NAME, "A", ZONE, NAME, false)).responseCode());
        assertEquals(5, answer(1, beside(NAME, "A", ZONE, "other.example.test.", false),
                beside("other.example.test.", "A", ZONE, NAME, false)).responseCode());

        for (int aliases : List.of(7, 8)) {
            List<ResourceRecordSet> chain = new ArrayList<>();
            for (int step = 0; step < aliases; step++) {
                chain.add(beside(step == 0 ? NAME : "step-" + step + ".example.test.", "A", ZONE,
                        "step-" + (step + 1) + ".example.test.", false));
            }
            chain.add(address("step-" + aliases + ".example.test.", "A", 60, "192.0.2.9"));
            assertEquals(aliases == 7 ? 0 : 5, answer(1, chain.toArray(ResourceRecordSet[]::new)).responseCode());
        }
    }

    /** "An alias resource record set can't reference a resource record set in a different hosted zone." */
    @Test
    void anAliasOfARecordOfAnotherHostedZoneIsRefused() {
        when(dns.resolvePublicAliasTarget(NAME, "address.example.test.", "ZOTHER", 1, "192.0.2.20", null))
                .thenReturn(Optional.empty());
        assertEquals(5, answer(1, beside(NAME, "A", "ZOTHER", "address.example.test.", false),
                address("address.example.test.", "A", 60, "192.0.2.9")).responseCode());
    }

    /** The names of a service with a zone for each cell: the service's zone has an alias of the cell's record. */
    @ParameterizedTest
    @CsvSource({"true,ZCELL,0", "false,ZCELL,5", "true,ZTHIRD,5"})
    void anAliasLeadsToAnotherZoneOnlyWhereThatIsAllowedAndOnlyToTheZoneItNames(boolean allowed, String named, int code) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().route53().aliasesAcrossZones()).thenReturn(allowed);
        when(dns.resolvePublicAliasTarget(NAME, "api.cell-1.example.test.", named, 1, "192.0.2.20", null))
                .thenReturn(Optional.empty());
        when(dns.resolvePublicAliasTarget(NAME, "balancer.example.net.", "ZBALANCER", 1, "192.0.2.20", null))
                .thenReturn(Optional.of(DnsAnswer.records(List.of("198.51.100.4"), 60)));
        Route53Service zones = mock(Route53Service.class);
        List<ResourceRecordSet> own = List.of(beside(NAME, "A", named, "api.cell-1.example.test.", true), soa());
        List<ResourceRecordSet> cell = List.of(beside("api.cell-1.example.test.", "A", "ZBALANCER", "balancer.example.net.", true));
        when(zones.publicDnsZones(NAME)).thenReturn(List.of(new Route53Service.PublicDnsZone(ZONE, "example.test.",
                Route53Service.findRecordsForName(NAME, List.of(own)), own)));
        when(zones.publicDnsZones("api.cell-1.example.test.")).thenReturn(
                List.of(new Route53Service.PublicDnsZone("ZCELL", "cell-1.example.test.", cell, cell)));
        DnsAnswer answer = new Route53DnsRecordSource(zones, config, lookup, dns)
                .resolveAuthoritative(NAME, 1, "192.0.2.20").orElseThrow();
        assertEquals(code, answer.responseCode());
        assertEquals(code == 0 ? List.of("198.51.100.4") : List.of(), answer.addresses());
    }

    /** What the zone {@link #ZONE} with these records answers for {@link #NAME}. */
    private DnsAnswer answer(int type, ResourceRecordSet... records) {
        Route53Service zones = mock(Route53Service.class);
        List<ResourceRecordSet> all = new ArrayList<>(List.of(records));
        all.add(soa());
        when(zones.publicDnsZones(NAME)).thenReturn(List.of(new Route53Service.PublicDnsZone(ZONE, "example.test.",
                Route53Service.findRecordsForName(NAME, List.of(all)), all)));
        return new Route53DnsRecordSource(zones, null, lookup, dns).resolveAuthoritative(NAME, type, "192.0.2.20")
                .orElseThrow();
    }

    private static ResourceRecordSet beside(String name, String type, String zoneId, String target, boolean weighted) {
        ResourceRecordSet record = alias();
        record.setName(name);
        record.setType(type);
        record.getAliasTarget().setHostedZoneId(zoneId);
        record.getAliasTarget().setDnsName(target);
        if (weighted) {
            record.setSetIdentifier("one");
            record.setWeight(1L);
        }
        return record;
    }

    private static ResourceRecordSet address(String name, String type, long ttl, String value) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(ttl);
        record.setRecords(List.of(new ResourceRecord(value)));
        return record;
    }

    private static ResourceRecordSet soa() {
        return address("example.test.", "SOA", 60, "ns.example.test. hostmaster.example.test. 1 60 60 60 60");
    }

    private Route53DnsRecordSource source(List<ResourceRecordSet> records) {
        Route53Service zones = mock(Route53Service.class);
        when(zones.publicDnsZones(NAME)).thenReturn(
                List.of(new Route53Service.PublicDnsZone(ZONE, "example.test.", records, List.of(soa()))));
        return new Route53DnsRecordSource(zones, null, lookup, dns);
    }

    private static ResourceRecordSet alias() {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(NAME);
        record.setType("A");
        AliasTarget target = new AliasTarget();
        target.setDnsName("target.example.test.");
        target.setHostedZoneId("ZOWNED");
        record.setAliasTarget(target);
        return record;
    }
}
