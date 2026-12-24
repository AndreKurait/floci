package io.floci.aws.services.elb;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ElbClassicDnsRecordSourceTest {
    private final ElbClassicService service = mock(ElbClassicService.class);
    private final ElbClassicFrontendManager frontends = mock(ElbClassicFrontendManager.class);
    private final ElbClassicDnsRecordSource source = new ElbClassicDnsRecordSource(service, frontends);

    @Test
    void dualstackAliasUsesTheManagedTargetsCanonicalZoneAndAddresses() {
        ClassicLoadBalancer target = target();
        when(service.findByDnsName("frontend.elb.example.")).thenReturn(List.of(target));
        when(frontends.addresses(target, true)).thenReturn(List.of("198.51.100.4", "198.51.100.5"));

        DnsAnswer answer = source.resolveAliasTarget("DUALSTACK.FRONTEND.ELB.EXAMPLE.", "ZTARGET", 1).orElseThrow();
        assertEquals(List.of("198.51.100.4", "198.51.100.5"), answer.addresses());
        assertEquals(60, answer.ttlSeconds());
        assertEquals(answer.addresses(), source.resolve("frontend.elb.example.", 1, null).orElseThrow().addresses());
        assertEquals(5, source.resolveAliasTarget("frontend.elb.example.", "ZOTHER", 1).orElseThrow().responseCode());
        assertEquals(5, source.resolveAliasTarget("frontend.elb.example.", "ZTARGET", 28).orElseThrow().responseCode());
    }

    @Test
    void aliasesDoNotInventAddressesForMissingOrDisabledFrontends() {
        ClassicLoadBalancer target = target();
        when(service.findByDnsName("frontend.elb.example")).thenReturn(List.of(target));
        when(frontends.addresses(target, true)).thenReturn(List.of());
        assertTrue(source.resolveAliasTarget("frontend.elb.example", "ZTARGET", 1).orElseThrow().isEmpty());
        assertTrue(source.resolveAliasTarget("missing.elb.example", "ZTARGET", 1).isEmpty());

        when(frontends.enabled()).thenReturn(false);
        assertTrue(source.resolveAliasTarget("frontend.elb.example", "ZTARGET", 1).isEmpty());
    }

    // Catches: a client outside every VPC that gets an address only the VPCs have a route to.
    @Test
    void aClientInAVpcAndOneOutsideGetTheAddressThatEachCanReach() {
        ClassicLoadBalancer target = target();
        ClientVpc vpc = new ClientVpc("111111111111", "us-east-1", "vpc-1");
        when(service.findByDnsName("frontend.elb.example")).thenReturn(List.of(target));
        when(frontends.addresses(target, false)).thenReturn(List.of("198.51.100.4"));
        when(frontends.addresses(target, true)).thenReturn(List.of("172.18.0.9"));

        assertEquals(List.of("198.51.100.4"), source.resolve("frontend.elb.example", 1, vpc).orElseThrow().addresses());
        assertEquals(List.of("198.51.100.4"), source.resolveAliasTargetInVpc("frontend.elb.example", "ZTARGET", 1, vpc)
                .orElseThrow().addresses());
        assertEquals(List.of("172.18.0.9"), source.resolve("frontend.elb.example", 1, null).orElseThrow().addresses());
        assertEquals(List.of("172.18.0.9"), source.resolveAliasTarget("frontend.elb.example", "ZTARGET", 1)
                .orElseThrow().addresses());
        assertTrue(source.resolve("frontend.elb.example", 28, null).orElseThrow().isEmpty());
    }

    @Test
    void ambiguousOwnersAndMissingAliasMetadataNeverChooseAFrontend() {
        ClassicLoadBalancer target = target();
        when(service.findByDnsName("frontend.elb.example")).thenReturn(List.of(target, target));
        assertEquals(5, source.resolveAliasTarget("frontend.elb.example", "ZTARGET", 1)
                .orElseThrow().responseCode());
        assertTrue(source.resolveAliasTarget(null, "ZTARGET", 1).isEmpty());
        assertTrue(source.resolveAliasTarget("frontend.elb.example", null, 1).isEmpty());
    }

    private ClassicLoadBalancer target() {
        when(frontends.enabled()).thenReturn(true);
        ClassicLoadBalancer target = new ClassicLoadBalancer();
        target.setCanonicalHostedZoneNameId("ZTARGET");
        return target;
    }
}
