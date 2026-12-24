package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Reverse lookups: the server answers those of private and local addresses itself, as the resolver of a VPC does. The
 * names, and which address has none, are what that resolver said in a VPC of us-west-2.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmbeddedDnsReverseLookupTest {
    private static final int PTR = 12;
    private static final String FLOCI = "127.0.0.1";
    private static final String GUEST = "10.0.1.10";
    private static final String OUTSIDE = "172.18.0.9";
    private static final String PRIVATE = "190.0.79.10.in-addr.arpa";
    private static final DnsClientVpcSource VPC = address -> GUEST.equals(address)
            ? Optional.of(new DnsClientVpcSource.ClientVpc("000000000000", "us-west-2", "vpc-reverse"))
            : Optional.empty();

    private final EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(), List.of(), List.of(VPC));

    @ParameterizedTest
    @CsvSource({
            "190.0.79.10.in-addr.arpa, ip-10-79-0-190",
            "0.0.79.10.in-addr.arpa, ip-10-79-0-0",
            "9.77.213.10.in-addr.arpa, ip-10-213-77-9",
            "1.0.16.172.in-addr.arpa, ip-172-16-0-1",
            "254.255.31.172.in-addr.arpa, ip-172-31-255-254",
            "9.7.168.192.IN-ADDR.ARPA, ip-192-168-7-9",
            "53.0.0.127.in-addr.arpa, ip-127-0-0-53",
            "254.169.254.169.in-addr.arpa, instance-data"})
    void aPrivateAddressHasItsNameInTheRegionOfTheVpc(String question, String host) {
        assertName(host + ".us-west-2.compute.internal", dns.planQuery(question, GUEST, FLOCI, PTR));
        assertName(host + ".ec2.internal", dns.planQuery(question, OUTSIDE, FLOCI, PTR));
    }

    @Test
    void theLoopbackAddressesAreLocalhost() {
        assertName("localhost", dns.planQuery("1.0.0.127.in-addr.arpa", GUEST, FLOCI, PTR));
        assertName("localhost", dns.planQuery("1." + "0.".repeat(31) + "ip6.arpa", GUEST, FLOCI, PTR));
    }

    @Test
    void eachNameItGivesLeadsBackToTheAddress() {
        for (String client : List.of(GUEST, OUTSIDE)) {
            for (String address : List.of("10.79.0.190", "172.20.3.4", "192.168.7.9", "169.254.169.254")) {
                String[] octets = address.split("\\.");
                String question = octets[3] + "." + octets[2] + "." + octets[1] + "." + octets[0] + ".in-addr.arpa";
                DnsRecord.Ptr name = (DnsRecord.Ptr) answer(dns.planQuery(question, client, FLOCI, PTR))
                        .records().getFirst();
                assertEquals(List.of(address), answer(dns.planQuery(name.target(), client, FLOCI, 1)).addresses());
            }
        }
        assertTrue(dns.resolveEc2PrivateDnsName("instance-data.invalid.compute.internal").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "253.169.254.169.in-addr.arpa", "7.7.254.169.in-addr.arpa", "4.3.64.100.in-addr.arpa",
            "4.3.127.100.in-addr.arpa", "4.3.18.198.in-addr.arpa", "4.3.19.198.in-addr.arpa", "7.2.0.192.in-addr.arpa",
            "0.0.0.0.in-addr.arpa", "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.d.f.ip6.arpa",
            "1.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.0.8.e.f.ip6.arpa",
            "x.190.0.79.10.in-addr.arpa", "300.0.79.10.in-addr.arpa", "010.0.79.10.in-addr.arpa"})
    void whatHasNoNameIsLookedUpNowhereElse(String question) {
        assertEquals(DnsAnswer.nxDomain(), answer(dns.planQuery(question, GUEST, FLOCI, PTR)));
    }

    @Test
    void aNameWithAnotherRecordTypeAndTheRangesThemselvesExist() {
        assertEquals(DnsAnswer.noData(), answer(dns.planQuery(PRIVATE, GUEST, FLOCI, 1)));
        assertEquals(DnsAnswer.noData(), answer(dns.planQuery("10.in-addr.arpa", GUEST, FLOCI, 6)));
        assertEquals(DnsAnswer.noData(), answer(dns.planQuery("0.79.10.in-addr.arpa", GUEST, FLOCI, 2)));
        assertEquals(DnsAnswer.noData(), answer(dns.planQuery("254.169.in-addr.arpa", GUEST, FLOCI, 6)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8.in-addr.arpa", "9.7.15.172.in-addr.arpa", "9.7.32.172.in-addr.arpa",
            "9.7.169.192.in-addr.arpa", "3.3.63.100.in-addr.arpa", "3.3.128.100.in-addr.arpa", "3.3.20.198.in-addr.arpa",
            "110.in-addr.arpa", "in-addr.arpa", "arpa", "10.in-addr.arpa.example", "example.org"})
    void everyOtherQuestionGoesUpstream(String question) {
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM, dns.planQuery(question, GUEST, FLOCI, PTR));
    }

    @Test
    void aPacketThatIsNoStandardQueryIsRefusedAndGoesNoFurther() {
        assertEquals(DnsAnswer.refused(), answer(dns.planQuery(PRIVATE, GUEST, FLOCI, PTR, false)));
        assertEquals(EmbeddedDnsServer.QueryPlan.UPSTREAM,
                dns.planQuery("8.8.8.8.in-addr.arpa", GUEST, FLOCI, PTR, false));
    }

    /** "If you want to override an autodefined rule, you can create a conditional forwarding rule for the same domain name." */
    @ParameterizedTest
    @CsvSource({"., false", "arpa, false", "in-addr.arpa, false", "10.in-addr.arpa, true", "79.10.in-addr.arpa, true",
            "190.0.79.10.in-addr.arpa, true", "11.in-addr.arpa, false"})
    void aForwardingRuleForTheRangeOrAPartOfItGoesFirst(String domain, boolean forwarded) {
        List<DnsForwardingRule.Target> targets = List.of(new DnsForwardingRule.Target("192.0.2.53"));
        EmbeddedDnsServer ruled = new EmbeddedDnsServer(List.of(), List.of(),
                List.of((account, region, vpc) -> List.of(DnsForwardingRule.forwardTo(domain, targets))), List.of(VPC));
        EmbeddedDnsServer.QueryPlan plan = ruled.planQuery(PRIVATE, GUEST, FLOCI, PTR);
        if (forwarded) {
            assertEquals(EmbeddedDnsServer.QueryPlan.forwardingTo(targets), plan);
        } else {
            assertName("ip-10-79-0-190.us-west-2.compute.internal", plan);
        }
    }

    @Test
    void aRuleForEveryNameTakesTheRangesThatHaveNoRuleOfTheirOwn() {
        List<DnsForwardingRule.Target> targets = List.of(new DnsForwardingRule.Target("192.0.2.53"));
        EmbeddedDnsServer ruled = new EmbeddedDnsServer(List.of(), List.of(),
                List.of((account, region, vpc) -> List.of(DnsForwardingRule.forwardTo(".", targets))), List.of(VPC));
        assertEquals(EmbeddedDnsServer.QueryPlan.forwardingTo(targets),
                ruled.planQuery("4.3.64.100.in-addr.arpa", GUEST, FLOCI, PTR));
    }

    @Test
    void whatAZoneHoldsForTheRangeGoesFirst() {
        DnsAnswer held = DnsAnswer.typedRecords(List.of(new DnsRecord.Ptr("db.corp.internal")), 17);
        DnsRecordSource zone = new DnsRecordSource() {
            @Override
            public Optional<DnsAnswer> resolveIpv4(String name) {
                return Optional.empty();
            }

            @Override
            public Optional<DnsAnswer> resolve(String name, int type) {
                return name.equals(PRIVATE) && type == PTR ? Optional.of(held) : Optional.empty();
            }
        };
        EmbeddedDnsServer zoned = new EmbeddedDnsServer(List.of(), List.of(zone), List.of(), List.of(VPC));
        assertEquals(held, answer(zoned.planQuery(PRIVATE, OUTSIDE, FLOCI, PTR)));
        assertName("ip-10-79-0-191.ec2.internal",
                zoned.planQuery("191.0.79.10.in-addr.arpa", OUTSIDE, FLOCI, PTR));
    }

    /** With forwarding off, a query the server would pass on is refused, so an answer never came from upstream. */
    @Test
    void theAnswerReachesTheClientWithoutAnUpstreamResolver() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultRegion()).thenReturn("eu-west-1");
        when(config.dns().listenAddress()).thenReturn(Optional.of(FLOCI));
        when(config.dns().containerFallbackServers()).thenReturn(List.of());
        when(config.dns().authoritativeSuffixes()).thenReturn(Optional.empty());
        when(config.dns().forwardEnabled()).thenReturn(Optional.of(false));
        AtomicReference<DatagramSocket> socket = new AtomicReference<>();
        Vertx vertx = Vertx.vertx();
        try {
            EmbeddedDnsServer server = new EmbeddedDnsServer(config, mock(ContainerDetector.class), vertx,
                    List.of(), List.of(), List.of(), mock(CurrentContainerNetworkResolver.class), 0) {
                @Override
                Future<DatagramSocket> bind(Vertx instance, String host, int port, boolean forwardsUnknownNames) {
                    return super.bind(instance, host, port, forwardsUnknownNames).onSuccess(socket::set);
                }
            };
            byte[] response = DnsTestQuery.query(socket.get(), PRIVATE, PTR);
            assertEquals(0, DnsTestQuery.rcode(response));
            ByteBuffer packet = ByteBuffer.wrap(response);
            assertEquals(1, packet.getShort(6), "one answer");
            packet.position(DnsTestQuery.query(PRIVATE, PTR, 1234).length);
            assertEquals(PRIVATE, EmbeddedDnsServer.readName(packet, response));
            assertEquals(PTR, packet.getShort());
            assertEquals(1, packet.getShort());
            assertEquals(300, packet.getInt());
            int length = packet.getShort();
            assertEquals(length, packet.remaining());
            assertEquals("ip-10-79-0-190.eu-west-1.compute.internal", EmbeddedDnsServer.readName(packet, response));

            assertEquals(3, DnsTestQuery.rcode(DnsTestQuery.query(socket.get(), "7.7.254.169.in-addr.arpa", PTR)));
            assertEquals(5, DnsTestQuery.rcode(DnsTestQuery.query(socket.get(), "8.8.8.8.in-addr.arpa", PTR)));
            server.stop();
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static DnsAnswer answer(EmbeddedDnsServer.QueryPlan plan) {
        return plan.answer().orElseThrow();
    }

    private static void assertName(String expected, EmbeddedDnsServer.QueryPlan plan) {
        assertEquals(DnsAnswer.typedRecords(List.of(new DnsRecord.Ptr(expected)), 300), answer(plan));
    }
}
