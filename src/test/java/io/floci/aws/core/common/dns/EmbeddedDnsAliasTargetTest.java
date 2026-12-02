package io.floci.aws.core.common.dns;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EmbeddedDnsAliasTargetTest {
    private static final String TARGET = "owned.example.test";

    @Test
    void anUnclaimedAliasTargetHasNoSuffixOrRecursiveFallback() {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of("example.test"), List.of());
        assertEquals(Optional.empty(), dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10"));
    }

    @Test
    void aUniqueResourceRetainsItsAddressAndTtl() {
        DnsAnswer answer = DnsAnswer.records(List.of("192.0.2.10"), 37);
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(source(Optional.empty()),
                source(Optional.of(answer))));
        assertEquals(Optional.of(answer), dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10"));
    }

    @Test
    void twoResourceClaimsAreRefusedEvenIfOneHasNoAddress() {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(source(Optional.of(DnsAnswer.noData())),
                source(Optional.of(DnsAnswer.records(List.of("192.0.2.10"), 37)))));
        assertEquals(Optional.of(DnsAnswer.refused()), dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10"));
    }

    @Test
    void aBrokenResourceSourceCannotFallThroughToAnotherOwner() {
        DnsRecordSource broken = mock(DnsRecordSource.class);
        DnsRecordSource next = mock(DnsRecordSource.class);
        when(broken.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10")).thenThrow(new IllegalStateException("unavailable"));
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(broken, next));
        assertEquals(Optional.of(DnsAnswer.refused()), dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10"));
        verifyNoInteractions(next);
    }

    @Test
    void resourceAliasResolutionPreservesTheReceivingListenerAndVpc() {
        DnsClientVpcSource.ClientVpc origin = new DnsClientVpcSource.ClientVpc("111122223333", "us-east-1", "vpc-owned");
        DnsAnswer answer = DnsAnswer.records(List.of("192.0.2.20"), 37);
        DnsRecordSource source = mock(DnsRecordSource.class);
        when(source.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10", origin))
                .thenReturn(Optional.of(answer));
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(source));
        assertEquals(Optional.of(answer), dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10", origin));
    }

    @Test
    void listenerOnlyAliasProviderKeepsItsAnswerForVpcClients() {
        DnsClientVpcSource.ClientVpc origin = new DnsClientVpcSource.ClientVpc("111122223333", "us-east-1", "vpc-owned");
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(new ListenerAliasSource()));

        assertEquals(Optional.of(DnsAnswer.records(List.of("192.0.2.10"), 37)),
                dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10", origin));
    }

    @Test
    void emptyVpcAliasAnswerDoesNotFallBackToTheListener() {
        DnsClientVpcSource.ClientVpc origin = new DnsClientVpcSource.ClientVpc("111122223333", "us-east-1", "vpc-owned");
        DnsRecordSource denied = new ListenerAliasSource() {
            @Override
            public Optional<DnsAnswer> resolveAliasTargetInVpc(String name, String hostedZoneId, int type,
                                                                DnsClientVpcSource.ClientVpc clientVpc) {
                return Optional.empty();
            }
        };
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(denied));

        assertEquals(Optional.empty(), dns.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10", origin));
    }

    private static class ListenerAliasSource implements DnsRecordSource {
        @Override
        public Optional<DnsAnswer> resolveIpv4(String name) {
            return Optional.empty();
        }

        @Override
        public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type,
                                                       String listenerAddress) {
            return Optional.of(DnsAnswer.records(List.of(listenerAddress), 37));
        }
    }

    @Test
    void publicApiAliasesKeepTheExplicitListenerOutsideVpcRouting() {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of());
        assertEquals(Optional.of("192.0.2.10"), dns.publicApiAddress("192.0.2.10", null));
        assertEquals(Optional.empty(), dns.publicApiAddress(null, null));
    }

    private static DnsRecordSource source(Optional<DnsAnswer> answer) {
        DnsRecordSource source = mock(DnsRecordSource.class);
        when(source.resolveAliasTarget(TARGET, "ZOWNED", 1, "192.0.2.10")).thenReturn(answer);
        return source;
    }
}
