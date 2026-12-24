package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElbV2AddressModesTest {

    private static final String NAME = "owned.elb.example.test";
    private static final ClientVpc OWNER = new ClientVpc("111111111111", "us-west-2", "vpc-owner");
    private static final ClientVpc FOREIGN = new ClientVpc("222222222222", "us-west-2", "vpc-other");
    private final ElbV2Service service = mock(ElbV2Service.class);
    private final ElbV2VpcNetworkManager protectedNetworks = mock(ElbV2VpcNetworkManager.class);
    private final ElbV2LoadBalancerAddresses nodes = mock(ElbV2LoadBalancerAddresses.class);
    private final LoadBalancer target = new LoadBalancer();
    private final ElbV2DnsRecordSource source = new ElbV2DnsRecordSource(
            service, null, null, protectedNetworks, nodes);

    @BeforeEach
    void setUp() {
        target.setType("application");
        target.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-west-2:111111111111:loadbalancer/app/owned/id");
        target.setCanonicalHostedZoneId("OWNED");
        AvailabilityZone zone = new AvailabilityZone();
        zone.setSubnetId("subnet-a");
        zone.setZoneName("us-west-2a");
        target.setAvailabilityZones(List.of(zone));
        when(service.findByDnsName(NAME)).thenReturn(List.of(target));
        when(protectedNetworks.frontendsEnabled()).thenReturn(true);
        when(nodes.enabled()).thenReturn(true);
        when(nodes.inVpc(target)).thenReturn(true);
        when(nodes.addresses(eq(target), any())).thenReturn(List.of("10.0.99.99"));
    }

    @Test
    void foreignVpcQueriesCannotFallBackToTheUnprotectedNodes() {
        assertTrue(source.resolve(NAME, 1, FOREIGN).orElseThrow().isEmpty());
        assertTrue(source.resolveAliasTarget(NAME, "OWNED", 1, FOREIGN).orElseThrow().isEmpty());
        assertTrue(source.resolveAuthoritative("us-west-2a." + NAME, 1, FOREIGN).orElseThrow().isEmpty());
        verify(nodes, never()).addresses(eq(target), any());
    }

    @Test
    void aPermittedVpcGetsOnlyItsProtectedFrontendAnswers() {
        when(protectedNetworks.frontendAddresses(target, OWNER)).thenReturn(List.of("10.0.1.10"));

        assertEquals(List.of("10.0.1.10"), source.resolve(NAME, 1, OWNER).orElseThrow().addresses());
        assertEquals(List.of("10.0.1.10"),
                source.resolveAliasTarget(NAME, "OWNED", 1, OWNER).orElseThrow().addresses());
        verify(nodes, never()).addresses(eq(target), any());
    }

    @Test
    void aZoneSpecificNameKeepsTheOriginalVpcWhenSelectingTheProtectedNode() {
        when(protectedNetworks.frontendAddresses(target, OWNER, "us-west-2a")).thenReturn(List.of("10.0.1.10"));

        assertEquals(List.of("10.0.1.10"),
                source.resolveAuthoritative("us-west-2a." + NAME, 1, OWNER).orElseThrow().addresses());
        verify(protectedNetworks).frontendAddresses(target, OWNER, "us-west-2a");
        verify(nodes, never()).addresses(eq(target), any());
    }

    @Test
    void networkLoadBalancersKeepTheirOwnNodeAddressPath() {
        target.setType("network");

        assertEquals(List.of("10.0.99.99"), source.resolve(NAME, 1, OWNER).orElseThrow().addresses());
        assertEquals(List.of("10.0.99.99"),
                source.resolveAliasTarget(NAME, "OWNED", 1, OWNER).orElseThrow().addresses());
        verify(protectedNetworks, never()).frontendAddresses(eq(target), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application", "network"})
    void aNodesOwnNameNeverLeadsToFlociWhereOnlyTheProtectedFrontendsServe(String type) {
        when(nodes.enabled()).thenReturn(false);
        when(nodes.inVpc(target)).thenReturn(false);
        target.setType(type);
        target.setScheme("internal");
        target.setRegion("us-west-2");
        target.setVpcId("vpc-owner");
        String node = "us-west-2a." + NAME;

        assertEquals(Optional.of(DnsAnswer.noData()), source.resolve(node, 1, OWNER));
        assertEquals(Optional.of(DnsAnswer.noData()), source.resolveAuthoritative(node, 1, "192.0.2.10", OWNER));
        when(protectedNetworks.frontendAddresses(target, OWNER, "us-west-2a")).thenReturn(List.of("10.0.1.10"));
        assertEquals(List.of("10.0.1.10"), source.resolve(node, 1, OWNER).orElseThrow().addresses());
        assertEquals(List.of("10.0.1.10"),
                source.resolveAuthoritative(node, 1, "192.0.2.10", OWNER).orElseThrow().addresses());
        assertEquals(source.resolve(NAME, 1, FOREIGN), source.resolve(node, 1, FOREIGN),
                "Another VPC gets the answer that the load balancer's name gives it");
        assertEquals(Optional.empty(), source.resolve("us-west-2z." + NAME, 1, OWNER));
    }
}
