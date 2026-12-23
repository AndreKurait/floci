package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.*;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.*;
import java.util.concurrent.CompletableFuture;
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
        first.setState("pending");
        links.reconcile(a.accountId(),first,ec2,services);
        assertFalse(links.resolve("vpce-first.example",1,a).orElseThrow().addresses().isEmpty());
        first.setState("rejected");
        links.reconcile(a.accountId(),first,ec2,services);
        assertTrue(links.resolve("vpce-first.example",1,a).isEmpty());
        assertFalse(links.resolve("vpce-second.example",1,b).orElseThrow().addresses().isEmpty());
        verify(networks, times(2)).detachPrivateLinks(List.of("vpce-first0", "vpce-first1"));
    }

    @Test void anEndpointsInterfacesAttachInOneBatchAndOneThatFailsIsRetiredAndLeavesNoAnswer() {
        when(networks.frontendsEnabled()).thenReturn(true);
        doThrow(new IllegalStateException("no namespace for vpce-first1")).when(networks)
                .attachPrivateLinks(anyString(), anyString(), anyList());
        ClientVpc owner = new ClientVpc("111", REGION, "vpc-a");

        assertEquals("no namespace for vpce-first1",
                assertThrows(IllegalStateException.class, () -> create("vpce-first", owner)).getMessage());

        verify(networks).attachPrivateLinks(eq("111"), eq(REGION), argThat(batch ->
                batch.stream().map(ElbV2VpcNetworkManager.Launch::eniId).toList().equals(List.of("vpce-first0", "vpce-first1"))
                        && batch.stream().allMatch(launch -> launch.balancer().equals("nlb"))));
        verify(networks).detachPrivateLinks(List.of("vpce-first0", "vpce-first1"));
        assertTrue(links.resolve("vpce-first.example", 1, owner).isEmpty());
    }

    @Test void interfacesAFailedAttachCouldNotRetireAreRetiredByTheDeletion() {
        when(networks.frontendsEnabled()).thenReturn(true);
        IllegalStateException refused = new IllegalStateException("helper still in use");
        doThrow(new IllegalStateException("no namespace")).when(networks)
                .attachPrivateLinks(anyString(), anyString(), anyList());
        doThrow(refused).doNothing().when(networks).detachPrivateLinks(anyList());
        ClientVpc owner = new ClientVpc("111", REGION, "vpc-a");

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> create("vpce-first", owner));
        assertEquals("no namespace", failure.getMessage());
        assertEquals(List.of(refused), List.of(failure.getSuppressed()));

        VpcEndpoint deleted = new VpcEndpoint();
        deleted.setVpcEndpointId("vpce-first");
        deleted.setState("deleted");
        links.reconcile(owner.accountId(), deleted, ec2, services);
        links.reconcile(owner.accountId(), deleted, ec2, services);

        verify(networks, times(2)).detachPrivateLinks(List.of("vpce-first0", "vpce-first1"));
    }

    @Test void purgingAnAccountRetiresItsEndpointsAloneAndTriesAgain() {
        when(networks.frontendsEnabled()).thenReturn(true);
        ClientVpc closed = new ClientVpc("111", REGION, "vpc-a");
        ClientVpc kept = new ClientVpc("222", REGION, "vpc-b");
        create("vpce-first", closed);
        create("vpce-second", kept);
        doThrow(new IllegalStateException("helper still in use")).doNothing()
                .when(networks).detachPrivateLinks(anyList());

        assertThrows(IllegalStateException.class, () -> links.purgeAccount("111"));
        links.purgeAccount("111");
        links.purgeAccount("111");

        verify(networks, times(2)).detachPrivateLinks(List.of("vpce-first0", "vpce-first1"));
        verify(networks, never()).detachPrivateLinks(List.of("vpce-second0", "vpce-second1"));
        assertTrue(links.resolve("vpce-first.example", 1, closed).isEmpty());
        assertFalse(links.resolve("vpce-second.example", 1, kept).orElseThrow().addresses().isEmpty());
    }

    @Test void aDeletionDuringTheAttachmentRetiresWhatItAttached() throws Exception {
        when(networks.frontendsEnabled()).thenReturn(true);
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(invocation -> {
            attaching.countDown();
            assertTrue(proceed.await(10, TimeUnit.SECONDS));
            return null;
        }).when(networks).attachPrivateLinks(anyString(), anyString(), anyList());
        ClientVpc owner = new ClientVpc("111", REGION, "vpc-a");
        CompletableFuture<VpcEndpoint> creation = CompletableFuture.supplyAsync(() -> create("vpce-first", owner),
                Thread::startVirtualThread);
        assertTrue(attaching.await(10, TimeUnit.SECONDS));
        VpcEndpoint deleted = new VpcEndpoint();
        deleted.setVpcEndpointId("vpce-first");
        deleted.setState("deleted");
        CompletableFuture<Void> deletion = CompletableFuture.runAsync(
                () -> links.reconcile(owner.accountId(), deleted, ec2, services), Thread::startVirtualThread);
        proceed.countDown();
        creation.get(10, TimeUnit.SECONDS);
        deletion.get(10, TimeUnit.SECONDS);

        InOrder ordered = inOrder(networks);
        ordered.verify(networks).attachPrivateLinks(anyString(), anyString(), anyList());
        ordered.verify(networks).detachPrivateLinks(List.of("vpce-first0", "vpce-first1"));
        assertTrue(links.resolve("vpce-first.example", 1, owner).isEmpty());
    }
}
