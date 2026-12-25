package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.route53.model.VpcAssociation;
import io.floci.aws.testing.StateResets;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A VPC's resolver "caches queries that originate in your VPCs, and responds from the cache whenever possible" (Route
 * 53 Developer Guide, "Resolver query logging"). So a deleted name that was asked for still answers for its TTL, while
 * Floci shows a new or changed record at once.
 */
@QuarkusTest
class ResolverCacheTest {

    private static final String NAME = "api.example.internal";
    private static final String CLIENT = "10.73.1.10";
    private static final String NEIGHBOUR = "10.73.1.11";
    private static final String OTHER_VPC = "10.74.1.10";
    private static final String OTHER_ACCOUNT = "10.75.1.10";
    private static final String OUTSIDE = "172.18.0.9";
    private static final String ALSO_OUTSIDE = "172.18.0.10";
    private static final String CONTROL = "127.0.0.1";
    private static final int A = 1;
    private static final int AAAA = 28;
    private static final DnsClientVpcSource.ClientVpc VPC =
            new DnsClientVpcSource.ClientVpc("000000000000", "us-east-1", "vpc-1");

    @Inject
    Route53Service route53;
    @Inject
    Route53DnsRecordSource zones;

    private final Map<String, DnsAnswer> records = new ConcurrentHashMap<>();
    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(30));

    @Test
    void aDeletedNameAnswersUntilTheTtlOfTheLastAnswerHasPassed() {
        EmbeddedDnsServer dns = server(true, List.of());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        assertEquals(60, answer(dns, CLIENT, A).ttlSeconds());
        pass(40);
        assertEquals(60, answer(dns, CLIENT, A).ttlSeconds());
        records.clear();
        pass(9);

        assertEquals(DnsAnswer.records(List.of("10.73.2.1"), 51), answer(dns, CLIENT, A));
        assertEquals(List.of("10.73.2.1"), dns.planQuery("API.Example.Internal", CLIENT, CONTROL, A).answer()
                .orElseThrow().addresses());
        pass(50);
        assertEquals(1, answer(dns, CLIENT, A).ttlSeconds());
        pass(1);
        assertFalse(answer(dns, CLIENT, A).nameExists());
    }

    @Test
    void theClientsOfAVpcShareItsCacheAndTheClientsInNoneShareAnother() {
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        EmbeddedDnsServer askedInTheVpc = server(true, List.of());
        EmbeddedDnsServer askedOutside = server(true, List.of());
        EmbeddedDnsServer off = server(false, List.of());
        assertEquals(List.of("10.73.2.1"), answer(askedInTheVpc, CLIENT, A).addresses());
        assertEquals(List.of("10.73.2.1"), answer(askedOutside, OUTSIDE, A).addresses());
        assertEquals(List.of("10.73.2.1"), answer(off, CLIENT, A).addresses());
        records.clear();

        assertEquals(List.of("10.73.2.1"), answer(askedInTheVpc, NEIGHBOUR, A).addresses());
        assertEquals(List.of("10.73.2.1"), answer(askedOutside, ALSO_OUTSIDE, A).addresses());
        assertFalse(answer(askedInTheVpc, OTHER_VPC, A).nameExists());
        assertFalse(answer(askedInTheVpc, OUTSIDE, A).nameExists());
        assertFalse(answer(askedOutside, CLIENT, A).nameExists());
        assertFalse(answer(off, CLIENT, A).nameExists());
    }

    @Test
    void aNewOrChangedRecordAnswersAtOnceAndIsWhatStaysOnceItIsDeleted() {
        EmbeddedDnsServer dns = server(true, List.of());
        assertFalse(answer(dns, CLIENT, A).nameExists());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
        pass(30);
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.2"), 300));
        assertEquals(List.of("10.73.2.2"), answer(dns, CLIENT, A).addresses());

        records.clear();
        pass(100);
        assertEquals(DnsAnswer.records(List.of("10.73.2.2"), 200), answer(dns, CLIENT, A));
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.3"), 60));
        assertEquals(List.of("10.73.2.3"), answer(dns, CLIENT, A).addresses());
    }

    @Test
    void aNameThatStillAnswersForOneTypeExistsForTheOthers() {
        EmbeddedDnsServer dns = server(true, List.of());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
        assertEquals(DnsAnswer.noData(), answer(dns, CLIENT, AAAA));
        records.clear();

        // A client asks for both, and must not read the end of the name out of the one that it never had.
        assertEquals(DnsAnswer.noData(), answer(dns, CLIENT, AAAA));
        pass(60);
        assertFalse(answer(dns, CLIENT, AAAA).nameExists());
    }

    @Test
    void anAwsNameWhoseResourceIsGoneLeadsToFlociOnlyAfterItsTtl() {
        EmbeddedDnsServer dns = server(true, List.of());
        String database = "db.c1.us-east-1.rds.amazonaws.com";
        assertEquals(List.of(CONTROL), dns.planQuery(database, CLIENT, CONTROL, A).answer().orElseThrow().addresses());
        records.put(database, DnsAnswer.records(List.of("10.73.2.1"), 5));
        assertEquals(List.of("10.73.2.1"),
                dns.planQuery(database, CLIENT, CONTROL, A).answer().orElseThrow().addresses());
        records.clear();

        assertEquals(List.of("10.73.2.1"),
                dns.planQuery(database, CLIENT, CONTROL, A).answer().orElseThrow().addresses());
        pass(5);
        assertEquals(List.of(CONTROL), dns.planQuery(database, CLIENT, CONTROL, A).answer().orElseThrow().addresses());
    }

    @Test
    void whatARuleForwardsOrTheFirewallBlocksIsNotAnsweredFromTheCache() {
        AtomicReference<List<DnsForwardingRule>> rules = new AtomicReference<>(List.of());
        AtomicReference<Optional<DnsAnswer>> block = new AtomicReference<>(Optional.empty());
        DnsForwardingRuleSource vpcRules = new DnsForwardingRuleSource() {
            @Override
            public List<DnsForwardingRule> rulesFor(String accountId, String region, String vpcId) {
                return rules.get();
            }

            @Override
            public Optional<DnsAnswer> blocked(String accountId, String region, String vpcId, String name, int type) {
                return block.get();
            }
        };
        EmbeddedDnsServer dns = server(true, List.of(vpcRules));
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
        records.clear();
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());

        List<DnsForwardingRule.Target> targets = List.of(new DnsForwardingRule.Target("192.0.2.53", 53));
        rules.set(List.of(new DnsForwardingRule("example.internal", targets)));
        assertEquals(EmbeddedDnsServer.QueryPlan.forwardingTo(targets), dns.planQuery(NAME, CLIENT, CONTROL, A));
        block.set(Optional.of(DnsAnswer.nxDomain()));
        assertEquals(DnsAnswer.nxDomain(), answer(dns, CLIENT, A));
    }

    @Test
    void theOldestNameMakesRoomForAnother() {
        ResolverCache cache = new ResolverCache(now::get);
        Optional<DnsAnswer> address = Optional.of(DnsAnswer.records(List.of("10.73.2.1"), 60));
        for (int name = 0; name <= 10_000; name++) {
            cache.through(VPC, "n" + name, A, address);
        }
        assertEquals(Optional.empty(), cache.through(VPC, "n0", A, Optional.empty()));
        assertEquals(address, cache.through(VPC, "n1", A, Optional.empty()));
    }

    @Test
    void aDeletedNameIsGoneAfterAStateReset() {
        EmbeddedDnsServer dns = server(true, List.of());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
        assertEquals(List.of("10.73.2.1"), answer(dns, OUTSIDE, A).addresses());
        records.clear();
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());

        StateResets.reset(mock(StorageFactory.class), dns);

        assertFalse(answer(dns, CLIENT, A).nameExists());
        assertFalse(answer(dns, OUTSIDE, A).nameExists());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.2"), 60));
        assertEquals(List.of("10.73.2.2"), answer(dns, CLIENT, A).addresses());
        records.clear();
        assertEquals(List.of("10.73.2.2"), answer(dns, CLIENT, A).addresses());
    }

    @Test
    void whatIsAskedDuringAStateResetIsNotKept() {
        EmbeddedDnsServer dns = server(true, List.of());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        Resettable clearsLater = () -> {
            assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
            records.clear();
        };

        StateResets.reset(mock(StorageFactory.class), dns, clearsLater);

        assertFalse(answer(dns, CLIENT, A).nameExists());
    }

    @Test
    void aQueryThatReadItsRecordBeforeAStateResetDoesNotKeepIt() {
        AtomicReference<Runnable> meanwhile = new AtomicReference<>(() -> { });
        DnsRecordSource source = source((name, type) -> {
            DnsAnswer read = records.getOrDefault(name, DnsAnswer.nxDomain());
            meanwhile.getAndSet(() -> { }).run();
            return Optional.of(read);
        });
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(source), List.of(), List.of(clients()));
        dns.useResolverCache(now::get);
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        meanwhile.set(() -> {
            records.clear();
            StateResets.reset(mock(StorageFactory.class), dns);
        });

        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
        assertFalse(answer(dns, CLIENT, A).nameExists());
    }

    @Test
    void closingAnAccountForgetsOnlyWhatItsVpcsAsked() {
        EmbeddedDnsServer dns = server(true, List.of());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        for (String client : List.of(CLIENT, OTHER_VPC, OTHER_ACCOUNT, OUTSIDE)) {
            assertEquals(List.of("10.73.2.1"), answer(dns, client, A).addresses());
        }
        records.clear();

        dns.purgeAccount(VPC.accountId());

        assertFalse(answer(dns, CLIENT, A).nameExists());
        assertFalse(answer(dns, OTHER_VPC, A).nameExists());
        assertEquals(List.of("10.73.2.1"), answer(dns, OTHER_ACCOUNT, A).addresses());
        assertEquals(List.of("10.73.2.1"), answer(dns, OUTSIDE, A).addresses());
    }

    @Test
    void aStateResetAndAClosedAccountLeaveAServerWithoutACacheAlone() {
        EmbeddedDnsServer dns = server(false, List.of());
        StateResets.reset(mock(StorageFactory.class), dns);
        dns.purgeAccount(VPC.accountId());
        records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
        assertEquals(List.of("10.73.2.1"), answer(dns, CLIENT, A).addresses());
        records.clear();
        assertFalse(answer(dns, CLIENT, A).nameExists());
    }

    /** The flags of every answer from the resolver at 169.254.169.253, as an EC2 instance sees them: qr rd ra. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aVpcsResolverOffersRecursionAndIsTheAuthorityForNothing(boolean inVpc) throws Exception {
        DnsRecord.Soa soa = new DnsRecord.Soa("ns.example.internal. admin.example.internal. 1 7200 900 1209600 60");
        DnsRecordSource zone = source((name, type) -> Optional.of((records.containsKey(name) ? records.get(name)
                : DnsAnswer.nxDomain()).withAuthority("example.internal", soa, 60)));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.dns().listenAddress()).thenReturn(Optional.of(CONTROL));
        when(config.dns().containerFallbackServers()).thenReturn(List.of());
        when(config.dns().authoritativeSuffixes()).thenReturn(Optional.empty());
        when(config.dns().forwardEnabled()).thenReturn(Optional.of(false));
        when(config.dns().resolverCache()).thenReturn(true);
        DnsClientVpcSource clients = address -> inVpc ? Optional.of(VPC) : Optional.empty();
        AtomicReference<DatagramSocket> socket = new AtomicReference<>();
        Vertx vertx = Vertx.vertx();
        EmbeddedDnsServer dns = new EmbeddedDnsServer(config, mock(ContainerDetector.class), vertx, List.of(zone),
                List.of(), List.of(clients), mock(CurrentContainerNetworkResolver.class), 0) {
            @Override
            Future<DatagramSocket> bind(Vertx instance, String host, int port, boolean forwardsUnknownNames) {
                return super.bind(instance, host, port, forwardsUnknownNames).onSuccess(socket::set);
            }
        };
        try {
            records.put(NAME, DnsAnswer.records(List.of("10.73.2.1"), 60));
            byte[] held = DnsTestQuery.query(socket.get(), NAME, A);
            DnsTestQuery.assertAddress(held, "10.73.2.1", NAME);
            records.clear();
            byte[] deleted = DnsTestQuery.query(socket.get(), NAME, A);
            byte[] absent = DnsTestQuery.query(socket.get(), "absent.example.internal", A);

            DnsTestQuery.assertAddress(deleted, "10.73.2.1", NAME);
            assertEquals(3, DnsTestQuery.rcode(absent));
            // What comes out of a cache is no authority's answer for a client outside of a VPC either.
            assertEquals(0x8180, ByteBuffer.wrap(deleted).getShort(2) & 0xFFF0);
            for (byte[] response : List.of(held, absent)) {
                assertEquals(inVpc ? 0x8180 : 0x8500, ByteBuffer.wrap(response).getShort(2) & 0xFFF0);
            }
        } finally {
            dns.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aRecordDeletedFromAHostedZoneAnswersForItsTtl() {
        String zone = "z" + UUID.randomUUID().toString().substring(0, 8) + ".internal";
        String name = "api." + zone;
        String id = route53.createHostedZone(zone, UUID.randomUUID().toString(), null,
                new VpcAssociation(VPC.vpcId(), VPC.region())).zone().getId();
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType("A");
        record.setTtl(60L);
        record.setRecords(List.of(new ResourceRecord("10.73.2.1")));
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(zones), List.of(), List.of(clients()));
        dns.useResolverCache(now::get);
        try {
            route53.changeResourceRecordSets(id, List.of(Map.of("action", "CREATE", "rrs", record)), null);
            assertEquals(List.of("10.73.2.1"),
                    dns.planQuery(name, CLIENT, CONTROL, A).answer().orElseThrow().addresses());
            route53.changeResourceRecordSets(id, List.of(Map.of("action", "DELETE", "rrs", record)), null);

            DnsAnswer cached = dns.planQuery(name, CLIENT, CONTROL, A).answer().orElseThrow();
            assertEquals(List.of("10.73.2.1"), cached.addresses());
            assertNull(cached.authority());
            pass(60);
            assertFalse(dns.planQuery(name, CLIENT, CONTROL, A).answer().orElseThrow().nameExists());
        } finally {
            route53.deleteHostedZone(id);
        }
    }

    private void pass(long seconds) {
        now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    private static DnsAnswer answer(EmbeddedDnsServer dns, String client, int type) {
        return dns.planQuery(NAME, client, CONTROL, type).answer().orElseThrow();
    }

    /** A server whose one source holds {@link #records}, and denies every other name of its zone. */
    private EmbeddedDnsServer server(boolean cache, List<DnsForwardingRuleSource> rules) {
        DnsRecordSource source = source((name, type) -> {
            DnsAnswer record = records.get(name);
            if (record != null) {
                return Optional.of(type == A ? record : DnsAnswer.noData());
            }
            return name.endsWith(".example.internal") ? Optional.of(DnsAnswer.nxDomain()) : Optional.empty();
        });
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.copyOf(TlsConfigSource.awsEndpointSuffixes()),
                List.of(source), rules, List.of(clients()));
        if (cache) {
            dns.useResolverCache(now::get);
        }
        return dns;
    }

    private static DnsClientVpcSource clients() {
        return address -> switch (address) {
            case CLIENT, NEIGHBOUR -> Optional.of(VPC);
            case OTHER_VPC -> Optional.of(new DnsClientVpcSource.ClientVpc("000000000000", "us-east-1", "vpc-2"));
            case OTHER_ACCOUNT -> Optional.of(new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-3"));
            default -> Optional.empty();
        };
    }

    private interface Zone {
        Optional<DnsAnswer> answer(String name, int type);
    }

    private static DnsRecordSource source(Zone zone) {
        return new DnsRecordSource() {
            @Override
            public Optional<DnsAnswer> resolveIpv4(String name) {
                return Optional.empty();
            }

            @Override
            public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
                return zone.answer(name.toLowerCase(), type);
            }
        };
    }
}
