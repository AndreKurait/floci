package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.*;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PrivateLinkFrontendsTest {
    private final ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2PrivateLinkService services = mock(Ec2PrivateLinkService.class);
    private final PrivateLinkFrontends links = new PrivateLinkFrontends(networks);
    private static final String REGION = "eu-west-1";

    private VpcEndpoint create(String id, ClientVpc owner) {
        VpcEndpoint endpoint = new VpcEndpoint();
        endpoint.setVpcEndpointId(id);
        endpoint.setVpcId(owner.vpcId());
        endpoint.setRegion(REGION);
        endpoint.setServiceName("vpce-svc-service");
        endpoint.setSubnetIds(List.of("sub-a", "sub-b"));
        VpcEndpointServiceConfiguration service = new VpcEndpointServiceConfiguration();
        service.setNetworkLoadBalancerArns(List.of("nlb"));
        when(services.visibleService(REGION, endpoint.getServiceName())).thenReturn(Optional.of(service));
        List<NetworkInterface> interfaces = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            NetworkInterface eni = new NetworkInterface();
            eni.setNetworkInterfaceId(id + i);
            eni.setAvailabilityZone(REGION + (i == 0 ? "a" : "b"));
            eni.setPrivateIpAddress("10.0." + i + ".10");
            interfaces.add(eni);
        }
        List<String> ids = interfaces.stream().map(NetworkInterface::getNetworkInterfaceId).toList();
        when(ec2.endpointNetworkInterfaceIds(endpoint)).thenReturn(ids);
        when(ec2.describeNetworkInterfaces(REGION, ids, Map.of())).thenReturn(new NetworkInterfaceListResult(interfaces,null));
        when(ec2.endpointDnsEntries(endpoint)).thenReturn(List.of(new VpcEndpointDnsEntry(id+".example","zone"),
                new VpcEndpointDnsEntry(id+"-"+REGION+"b.example","zone")));
        links.reconcile(owner.accountId(), endpoint, ec2, services);
        return endpoint;
    }

    @Test void scopesRegionalAndZonalAnswersToEachEndpointAcrossAcceptanceAndRetirement() {
        when(networks.frontendsEnabled()).thenReturn(true);
        ClientVpc a = new ClientVpc("111",REGION,"vpc-a");
        ClientVpc b = new ClientVpc("222",REGION,"vpc-b");
        VpcEndpoint first = create("vpce-first", a);
        create("vpce-second", b);
        assertEquals(List.of("10.0.0.10","10.0.1.10"),links.resolve("VPCE-FIRST.EXAMPLE.",1,a).orElseThrow().addresses());
        assertEquals(List.of("10.0.1.10"),links.resolve("vpce-first-eu-west-1b.example",1,a).orElseThrow().addresses());
        assertTrue(links.resolve("vpce-first.example",1,b).orElseThrow().addresses().isEmpty());
        assertTrue(links.resolveAliasTargetInVpc("vpce-first.example","other",1,a).orElseThrow().addresses().isEmpty());
        first.setState("rejected");
        links.reconcile(a.accountId(),first,ec2,services);
        assertTrue(links.resolve("vpce-first.example",1,a).isEmpty());
        assertFalse(links.resolve("vpce-second.example",1,b).orElseThrow().addresses().isEmpty());
        verify(networks).detachPrivateLink("vpce-first0");
        verify(networks).detachPrivateLink("vpce-first1");
    }

    @Test void anEndpointsInterfacesAttachTogetherAndAFailureDetachesThoseThatDid() {
        when(networks.frontendsEnabled()).thenReturn(true);
        CountDownLatch attaching = new CountDownLatch(2);
        doAnswer(invocation -> {
            NetworkInterface eni = invocation.getArgument(3);
            attaching.countDown();
            assertTrue(attaching.await(10, TimeUnit.SECONDS), "every interface must attach at once");
            if (eni.getNetworkInterfaceId().endsWith("1")) {
                throw new IllegalStateException("no namespace for " + eni.getNetworkInterfaceId());
            }
            return null;
        }).when(networks).attachPrivateLink(anyString(), anyString(), anyString(), any(), anyList());
        ClientVpc owner = new ClientVpc("111", REGION, "vpc-a");

        assertEquals("no namespace for vpce-first1",
                assertThrows(IllegalStateException.class, () -> create("vpce-first", owner)).getMessage());

        verify(networks).detachPrivateLink("vpce-first0");
        verify(networks, never()).detachPrivateLink("vpce-first1");
        assertTrue(links.resolve("vpce-first.example", 1, owner).isEmpty());
    }
}
