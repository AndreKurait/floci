package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApiGatewayDnsRecordSourceTest {
    private static final String NAME = "api.example.test.regional.local";
    private final ApiGatewayService service = mock(ApiGatewayService.class);
    private final EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
    private final ApiGatewayDnsRecordSource source = new ApiGatewayDnsRecordSource(service, dns);

    @BeforeEach
    void configureListenerAddress() {
        when(dns.publicApiAddress("192.0.2.10", null)).thenReturn(Optional.of("192.0.2.10"));
    }

    @Test
    void anAliasToARegionalDomainUsesTheListenerAddress() {
        when(service.findDomainDnsTarget(NAME)).thenReturn(Optional.of(domain()));
        assertEquals(Optional.of(DnsAnswer.records(List.of("192.0.2.10"), 60)),
                source.resolveAliasTarget(NAME, "ZOWNED", 1, "192.0.2.10"));
        assertEquals(Optional.of(DnsAnswer.records(List.of("192.0.2.10"), 60)),
                source.resolveAliasTarget(NAME + ".", "ZOWNED", 1, "192.0.2.10"));
    }

    @Test
    void mismatchedZonesUnsupportedTypesAndAmbiguousDomainsAreRefused() {
        when(service.findDomainDnsTarget(NAME)).thenReturn(Optional.of(domain()));
        assertEquals(Optional.of(DnsAnswer.refused()), source.resolveAliasTarget(NAME, "WRONG", 1, "192.0.2.10"));
        assertEquals(Optional.of(DnsAnswer.refused()), source.resolveAliasTarget(NAME, null, 1, "192.0.2.10"));
        assertEquals(Optional.of(DnsAnswer.refused()), source.resolveAliasTarget(NAME, "ZOWNED", 16, "192.0.2.10"));
        when(service.findDomainDnsTarget(NAME)).thenThrow(new AwsException("ConflictException", "Ambiguous", 409));
        assertEquals(Optional.of(DnsAnswer.refused()), source.resolveAliasTarget(NAME, "ZOWNED", 1, "192.0.2.10"));
    }

    @Test
    void ipv6AndAMissingListenerAddressReturnNoData() {
        when(service.findDomainDnsTarget(NAME)).thenReturn(Optional.of(domain()));
        assertEquals(Optional.of(DnsAnswer.noData()), source.resolveAliasTarget(NAME, "ZOWNED", 28, "192.0.2.10"));
        assertEquals(Optional.of(DnsAnswer.noData()), source.resolveAliasTarget(NAME, "ZOWNED", 1, (String) null));
    }

    @Test
    void unknownNamesAreUnclaimedAndRawNamesAreNotClaimed() {
        when(service.findDomainDnsTarget(NAME)).thenReturn(Optional.empty());
        assertEquals(Optional.empty(), source.resolveAliasTarget(NAME, "ZOWNED", 1, "192.0.2.10"));
        assertEquals(Optional.empty(), source.resolveIpv4(NAME));
    }

    private static ApiGatewayService.DomainDnsTarget domain() {
        return new ApiGatewayService.DomainDnsTarget("ZOWNED");
    }
}
