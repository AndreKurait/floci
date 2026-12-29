package io.floci.aws.services.route53;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsLookupHelper;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Route53PublicAliasTest {
    private static final String ACCOUNT = "000000000000";
    private static final String TARGET = "one.elb.example.net.";
    private static final String TARGET_ZONE = "ZALB";
    private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
    private final StorageFactory factory = mock(StorageFactory.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final RegionResolver regions = new RegionResolver("us-east-1", ACCOUNT);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private Route53Service service;
    private String zone;

    @BeforeEach
    void createZone() {
        when(factory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                stores.computeIfAbsent(invocation.getArgument(1),
                        ignored -> spy(AccountAwareStorageBackend.inMemory(ACCOUNT))));
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Route53ServiceConfig route53 = mock(EmulatorConfig.Route53ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.route53()).thenReturn(route53);
        when(route53.defaultNameserver1()).thenReturn(Optional.empty());
        when(route53.defaultNameserver2()).thenReturn(Optional.empty());
        when(route53.defaultNameserver3()).thenReturn(Optional.empty());
        when(route53.defaultNameserver4()).thenReturn(Optional.empty());
        service = new Route53Service(factory, config, regions, ec2);
        zone = service.createHostedZone("example.test.", "aliases", null, null).zone().getId();
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "AAAA"})
    void addressAliasesNormalizeNamesAndHostedZonePrefixes(String type) {
        put(alias("api.example.test.", type, "ONE.ELB.EXAMPLE.NET", "/hostedzone/" + TARGET_ZONE));
        assertEquals(new Route53Service.PublicAlias(TARGET, TARGET_ZONE),
                service.lookupPublicAlias("API.EXAMPLE.TEST"));
    }

    @Test
    void addressFamiliesCanAgreeOnTheSameAlias() {
        put(alias("api.example.test.", "A", TARGET, TARGET_ZONE),
                alias("api.example.test.", "AAAA", TARGET, "/hostedzone/" + TARGET_ZONE));
        assertEquals(new Route53Service.PublicAlias(TARGET, TARGET_ZONE), service.lookupPublicAlias("api.example.test."));
    }

    @Test
    void conflictingAddressFamiliesCannotSelectAnArbitraryLoadBalancer() {
        put(alias("api.example.test.", "A", TARGET, TARGET_ZONE),
                alias("api.example.test.", "AAAA", "two.elb.example.net.", TARGET_ZONE));
        assertUnresolved("api.example.test.");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void weightedAliasesRequireTheSameTargetForListenerAdmission(boolean sameTarget) {
        ResourceRecordSet first = alias("api.example.test.", "A", TARGET, TARGET_ZONE);
        first.setSetIdentifier("first");
        first.setWeight(1L);
        ResourceRecordSet second = alias("api.example.test.", "A",
                sameTarget ? TARGET : "two.elb.example.net.", TARGET_ZONE);
        second.setSetIdentifier("second");
        second.setWeight(1L);
        put(first, second);
        if (sameTarget) {
            assertEquals(new Route53Service.PublicAlias(TARGET, TARGET_ZONE),
                    service.lookupPublicAlias("api.example.test."));
        } else {
            assertUnresolved("api.example.test.");
        }
    }

    @Test
    void aDrawFollowsTheWeightsThroughTheAliasesBehindThem() {
        put(weighted("api.example.test.", "A", "one.example.test.", zone, "first", 1),
                weighted("api.example.test.", "A", "two.example.test.", zone, "second", 3),
                weighted("api.example.test.", "A", "three.example.test.", zone, "idle", 0),
                alias("one.example.test.", "A", TARGET, TARGET_ZONE),
                alias("two.example.test.", "A", "two.elb.example.net.", TARGET_ZONE));
        List<String> drawn = new ArrayList<>();
        for (long number = 0; number < 4; number++) {
            long next = number;
            drawn.add(service.lookupPublicAlias("api.example.test.", bound -> {
                assertEquals(4, bound);
                return next;
            }).dnsName());
        }
        assertEquals(List.of(TARGET, "two.elb.example.net.", "two.elb.example.net.", "two.elb.example.net."), drawn);
        assertUnresolved("api.example.test.");
        assertEquals(TARGET, service.drawPublicAlias("one.example.test.").dnsName());
        assertNull(service.drawPublicAlias("missing.example.test."));
    }

    // Catches: a draw that refuses the health evaluation of records which all lead to one load balancer.
    @Test
    void aDrawKeepsTheOneTargetOfRecordsThatEvaluateItsHealth() {
        ResourceRecordSet only = weighted("only.example.test.", "A", TARGET, TARGET_ZONE, "first", 1);
        ResourceRecordSet left = weighted("same.example.test.", "A", TARGET, TARGET_ZONE, "first", 1);
        ResourceRecordSet right = weighted("same.example.test.", "A", TARGET, TARGET_ZONE, "second", 1);
        List.of(only, left, right).forEach(record -> record.getAliasTarget().setEvaluateTargetHealth(true));
        put(only, left, right);

        assertEquals(TARGET, service.drawPublicAlias("only.example.test.").dnsName());
        assertEquals(TARGET, service.drawPublicAlias("same.example.test.").dnsName());
    }

    @Test
    void aDrawNeverSettlesAnotherConflict() {
        ResourceRecordSet checked = weighted("checked.example.test.", "A", TARGET, TARGET_ZONE, "first", 1);
        checked.getAliasTarget().setEvaluateTargetHealth(true);
        put(checked, weighted("checked.example.test.", "A", "two.elb.example.net.", TARGET_ZONE, "second", 1),
                weighted("families.example.test.", "A", TARGET, TARGET_ZONE, "first", 1),
                weighted("families.example.test.", "AAAA", "two.elb.example.net.", TARGET_ZONE, "first", 1),
                alias("simple.example.test.", "A", TARGET, TARGET_ZONE),
                alias("simple.example.test.", "AAAA", "two.elb.example.net.", TARGET_ZONE));
        for (String name : List.of("checked", "families", "simple")) {
            assertNull(service.drawPublicAlias(name + ".example.test.").dnsName(), name);
        }
    }

    @Test
    void aliasesWithinTheSameZoneAcceptAPrefixedZoneId() {
        put(alias("api.example.test.", "A", "next.example.test.", "/hostedzone/" + zone),
                alias("next.example.test.", "AAAA", TARGET, TARGET_ZONE));
        assertEquals(new Route53Service.PublicAlias(TARGET, TARGET_ZONE), service.lookupPublicAlias("api.example.test."));
    }

    @Test
    void missingCnameTargetIsClaimedButAnUnconfiguredNameIsNot() {
        put(record("api.example.test.", "CNAME", "missing.example.test."));
        assertUnresolved("api.example.test.");
        assertNull(service.lookupPublicAlias("missing.example.test."));
        assertNull(service.lookupPublicAlias("outside.example.net."));
    }

    @Test
    void cyclesCannotBecomeListenerFallbacks() {
        put(record("api.example.test.", "CNAME", "other.example.test."),
                record("other.example.test.", "CNAME", "api.example.test."));
        assertUnresolved("api.example.test.");
    }

    @Test
    void wildcardStopsAtACloserEmptyNonterminal() {
        put(alias("*.example.test.", "A", TARGET, TARGET_ZONE));
        assertEquals(TARGET, service.lookupPublicAlias("api.deep.example.test.").dnsName());
        put(record("leaf.deep.example.test.", "TXT", "\"present\""));
        assertNull(service.lookupPublicAlias("api.deep.example.test."));
        assertUnresolved("deep.example.test.");
        put(alias("*.deep.example.test.", "AAAA", "two.elb.example.net.", TARGET_ZONE));
        assertEquals("two.elb.example.net.", service.lookupPublicAlias("api.deep.example.test.").dnsName());
    }

    @Test
    void delegationChangesTakeEffectBeforeTheNextLookup() {
        put(alias("api.child.example.test.", "A", TARGET, TARGET_ZONE));
        ResourceRecordSet delegation = record("child.example.test.", "NS", "ns.outside.example.net.");
        put(delegation);
        assertUnresolved("api.child.example.test.");
        delete(delegation);
        assertEquals(TARGET, service.lookupPublicAlias("api.child.example.test.").dnsName());
    }

    @Test
    void recordUpdatesDeletesAndZoneDeletionRetireTheIndexedAnswer() {
        ResourceRecordSet first = alias("api.example.test.", "A", TARGET, TARGET_ZONE);
        put(first);
        ResourceRecordSet replacement = alias("api.example.test.", "A", "two.elb.example.net.", TARGET_ZONE);
        put(replacement);
        assertEquals("two.elb.example.net.", service.lookupPublicAlias("api.example.test.").dnsName());
        delete(replacement);
        assertNull(service.lookupPublicAlias("api.example.test."));
        service.deleteHostedZone(zone);
        assertNull(service.lookupPublicAlias("api.example.test."));
    }

    @Test
    void persistedRecordsRebuildTheIndexAndResetClearsIt() {
        put(alias("api.example.test.", "A", TARGET, TARGET_ZONE));
        Route53Service restored = new Route53Service(factory, config, regions, ec2);
        assertEquals(TARGET, restored.lookupPublicAlias("api.example.test.").dnsName());
        restored.clear();
        assertNull(restored.lookupPublicAlias("api.example.test."));
    }

    @Test
    void equallySpecificPublicZonesAreAmbiguousAndTheLongerZoneWins() {
        put(alias("api.example.test.", "A", TARGET, TARGET_ZONE));
        String duplicate = service.createHostedZone("example.test.", "duplicate", null, null).zone().getId();
        assertUnresolved("api.example.test.");
        service.deleteHostedZone(duplicate);
        assertEquals(TARGET, service.lookupPublicAlias("api.example.test.").dnsName());
        String child = service.createHostedZone("api.example.test.", "child", null, null).zone().getId();
        service.changeResourceRecordSets(child, List.of(change("UPSERT",
                alias("api.example.test.", "AAAA", "child.elb.example.net.", TARGET_ZONE))), null);
        assertEquals("child.elb.example.net.", service.lookupPublicAlias("api.example.test.").dnsName());
    }

    @Test
    void anAliasAcrossZonesLeadsToAnotherAccountsZoneWhileThatAloneAnswersForTheName() {
        String cell = service.createHostedZone("cell.example.test.", "cell", null, null).zone().getId();
        service.changeResourceRecordSets(cell, List.of(change("UPSERT",
                record("api.cell.example.test.", "A", "192.0.2.9"))), null);
        stores.values().forEach(store -> giveToAnotherAccount(store, cell));
        put(alias("api.example.test.", "A", "api.cell.example.test.", cell));
        when(config.services().route53().aliasesAcrossZones()).thenReturn(true);
        Route53DnsRecordSource source = new Route53DnsRecordSource(service, config, mock(DnsLookupHelper.class),
                mock(EmbeddedDnsServer.class));

        assertEquals(List.of("192.0.2.9"),
                source.resolveAuthoritative("api.example.test.", 1, "192.0.2.20").orElseThrow().addresses());
        service.createHostedZone("cell.example.test.", "second", null, null);
        assertEquals(5, source.resolveAuthoritative("api.example.test.", 1, "192.0.2.20").orElseThrow().responseCode());
    }

    @Test
    void aSharedPortFollowsAnAliasIntoAnotherZoneWithoutTheSettingThatDnsNeeds() {
        String cell = service.createHostedZone("cell.example.test.", "cell", null, null).zone().getId();
        service.changeResourceRecordSets(cell, List.of(change("UPSERT",
                alias("api.cell.example.test.", "A", TARGET, TARGET_ZONE))), null);
        put(alias("api.example.test.", "A", "api.cell.example.test.", cell));
        Route53DnsRecordSource source = new Route53DnsRecordSource(service, config, mock(DnsLookupHelper.class),
                mock(EmbeddedDnsServer.class));

        assertEquals(TARGET, service.lookupPublicAlias("api.example.test.").dnsName());
        assertEquals(5, source.resolveAuthoritative("api.example.test.", 1, "192.0.2.20").orElseThrow().responseCode());
    }

    @Test
    void aliasesAreFollowedOverAsManyNamesAsInDns() {
        EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
        when(dns.resolvePublicAliasTarget(any(), eq(TARGET), eq(TARGET_ZONE), anyInt(), any(), any()))
                .thenReturn(Optional.of(DnsAnswer.records(List.of("192.0.2.9"), 60)));
        put(alias("n1.example.test.", "A", TARGET, TARGET_ZONE));
        for (int name = 2; name <= 9; name++) {
            put(alias("n" + name + ".example.test.", "A", "n" + (name - 1) + ".example.test.", zone));
        }
        Route53DnsRecordSource source = new Route53DnsRecordSource(service, config, mock(DnsLookupHelper.class), dns);

        assertEquals(List.of("192.0.2.9"),
                source.resolveAuthoritative("n8.example.test.", 1, "192.0.2.20").orElseThrow().addresses());
        assertEquals(TARGET, service.lookupPublicAlias("n8.example.test.").dnsName());
        assertEquals(5, source.resolveAuthoritative("n9.example.test.", 1, "192.0.2.20").orElseThrow().responseCode());
        assertUnresolved("n9.example.test.");
    }

    private static <V> void giveToAnotherAccount(AccountAwareStorageBackend<V> store, String zoneId) {
        store.scanAllAccountEntries(key -> key.contains(zoneId)).forEach(entry -> {
            store.putForAccount("111111111111", entry.key(), entry.value());
            store.deleteForAccount(ACCOUNT, entry.key());
        });
    }

    @Test
    void repeatedLookupsNeverScanRecordsOrLoadStorageOnTheRequestThread() {
        List<Map<String, Object>> changes = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            changes.add(change("UPSERT", record("unrelated-" + i + ".example.test.", "TXT", "\"present\"")));
        }
        changes.add(change("UPSERT", alias("api.example.test.", "A", TARGET, TARGET_ZONE)));
        service.changeResourceRecordSets(zone, changes, null);
        stores.values().forEach(store -> clearInvocations(store));
        for (int i = 0; i < 100; i++) {
            assertEquals(TARGET, service.lookupPublicAlias("api.example.test.").dnsName());
        }
        stores.values().forEach(store -> verifyNoInteractions(store));
    }

    private void assertUnresolved(String name) {
        Route53Service.PublicAlias answer = service.lookupPublicAlias(name);
        assertNotNull(answer, "A configured but broken DNS answer must prevent listener fallback");
        assertNull(answer.dnsName());
    }

    private void put(ResourceRecordSet... records) {
        service.changeResourceRecordSets(zone,
                List.of(records).stream().map(record -> change("UPSERT", record)).toList(), null);
    }

    private void delete(ResourceRecordSet record) {
        service.changeResourceRecordSets(zone, List.of(change("DELETE", record)), null);
    }

    private static Map<String, Object> change(String action, ResourceRecordSet record) {
        return Map.of("action", action, "rrs", record);
    }

    private static ResourceRecordSet alias(String name, String type, String target, String zoneId) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        AliasTarget alias = new AliasTarget();
        alias.setDnsName(target);
        alias.setHostedZoneId(zoneId);
        record.setAliasTarget(alias);
        return record;
    }

    private static ResourceRecordSet weighted(String name, String type, String target, String zoneId, String identifier,
                                              long weight) {
        ResourceRecordSet record = alias(name, type, target, zoneId);
        record.setSetIdentifier(identifier);
        record.setWeight(weight);
        return record;
    }

    private static ResourceRecordSet record(String name, String type, String value) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(60L);
        record.setRecords(List.of(new ResourceRecord(value)));
        return record;
    }
}
