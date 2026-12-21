package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Gateway endpoint is a route-table target, so each change to it reconciles native packet routes. */
class Ec2GatewayEndpointRoutingNotificationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Test
    void gatewayEndpointLifecycleReconcilesRoutingAndInterfaceEndpointsDoNot() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.199.0.0/16", false).getVpcId();
        String table = service.describeRouteTables(REGION, List.of(), Map.of()).stream()
                .filter(candidate -> vpc.equals(candidate.getVpcId())).findFirst().orElseThrow().getRouteTableId();

        service.createVpcEndpoint(REGION, vpc, "com.amazonaws.vpce." + REGION + ".vpce-svc-0123456789abcdef0",
                "Interface", List.of(), List.of(), List.of(), null, null, List.of());
        verify(routing, never()).reconcile();

        String id = service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".s3", "Gateway",
                List.of(table), List.of(), List.of(), null, null, List.of()).getVpcEndpointId();
        verify(routing, times(1)).reconcile();
        service.modifyVpcEndpoint(REGION, id, List.of(), List.of(table), List.of(), List.of(), List.of(),
                List.of(), null, null, null);
        verify(routing, times(2)).reconcile();
        service.deleteVpcEndpoints(REGION, List.of(id));
        verify(routing, times(3)).reconcile();
    }

    @Test
    void anInterfaceEndpointWithAPrivateNameReconcilesOnCreateModifyAndDelete() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.198.0.0/16", false).getVpcId();

        VpcEndpoint endpoint = service.createVpcEndpoint(REGION, vpc, "com.amazonaws." + REGION + ".inspector-scan",
                "Interface", List.of(), List.of(), List.of(), true, null, List.of());
        verify(routing, times(1)).reconcile();
        assertEquals("inspector-scan." + REGION + ".amazonaws.com", Ec2Service.endpointPrivateDnsName(endpoint));
        assertTrue(service.endpointDnsEntries(endpoint).stream()
                .anyMatch(entry -> entry.dnsName().equals(Ec2Service.endpointPrivateDnsName(endpoint))),
                "The routed name is the private name DnsEntries lists");

        service.modifyVpcEndpoint(REGION, endpoint.getVpcEndpointId(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), null, null, false);
        verify(routing, times(2)).reconcile();
        service.deleteVpcEndpoints(REGION, List.of(endpoint.getVpcEndpointId()));
        verify(routing, times(3)).reconcile();
    }

    /**
     * An internet gateway is a route target too: its attach and its detach each reconcile native packet routes, and an
     * attach or a detach EC2 refuses reconciles nothing.
     */
    @Test
    void anInternetGatewaysAttachAndDetachReconcileRoutingAndRefusedOnesDoNot() throws Exception {
        VpcRoutingManager routing = mock(VpcRoutingManager.class);
        Ec2Service service = service(routing);
        String vpc = service.createVpc(REGION, "10.197.0.0/16", false).getVpcId();
        String gateway = service.createInternetGateway(REGION).getInternetGatewayId();
        String second = service.createInternetGateway(REGION).getInternetGatewayId();
        clearInvocations(routing);

        service.attachInternetGateway(REGION, gateway, vpc);
        verify(routing, times(1)).reconcile();
        assertEquals("Resource.AlreadyAssociated", assertThrows(AwsException.class,
                () -> service.attachInternetGateway(REGION, gateway, vpc)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.attachInternetGateway(REGION, second, vpc)).getErrorCode());
        assertEquals("Gateway.NotAttached", assertThrows(AwsException.class,
                () -> service.detachInternetGateway(REGION, second, vpc)).getErrorCode());
        verify(routing, times(1)).reconcile();

        service.detachInternetGateway(REGION, gateway, vpc);
        verify(routing, times(2)).reconcile();
        assertEquals("Gateway.NotAttached", assertThrows(AwsException.class,
                () -> service.detachInternetGateway(REGION, gateway, vpc)).getErrorCode());
        verify(routing, times(2)).reconcile();
    }

    @SuppressWarnings("unchecked")
    private static Ec2Service service(VpcRoutingManager routing) throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2Service service = new Ec2Service(config, mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), new Ec2ImageCatalog(),
                new Ec2InstanceTypeCatalog(), new MemoryFactory());
        when(routing.enabled()).thenReturn(true);
        Instance<VpcRoutingManager> managers = mock(Instance.class);
        when(managers.get()).thenReturn(routing);
        Field field = Ec2Service.class.getDeclaredField("vpcRoutingManagers");
        field.setAccessible(true);
        field.set(service, managers);
        return service;
    }

    private static final class MemoryFactory extends StorageFactory {
        private MemoryFactory() {
            super(null, null);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                         TypeReference<Map<String, V>> type) {
            return AccountAwareStorageBackend.inMemory(ACCOUNT);
        }
    }
}
