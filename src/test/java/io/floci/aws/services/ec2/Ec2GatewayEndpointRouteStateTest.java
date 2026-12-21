package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Only an available gateway endpoint routes a subnet's requests, and with them gives a request its condition keys
 * and its policy: one stored in any other state, as a store written by another version may hold, routes nothing.
 */
class Ec2GatewayEndpointRouteStateTest {

    @Test
    void anEndpointThatIsNotAvailableRoutesNothing() {
        Ec2Service service = new Ec2Service(config(), mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory("000000000000"));
        String region = "us-east-1";
        String s3 = "com.amazonaws.us-east-1.s3";
        Vpc vpc = service.createVpc(region, "10.84.0.0/16", false);
        String subnet = service.createSubnet(region, vpc.getVpcId(), "10.84.1.0/24", "us-east-1a").getSubnetId();
        String mainTable = service.describeRouteTables(region, List.of(), Map.of("vpc-id", List.of(vpc.getVpcId())))
                .stream()
                .filter(table -> table.getAssociations().stream().anyMatch(RouteTableAssociation::isMain))
                .findFirst().orElseThrow().getRouteTableId();
        String endpointId = service.createVpcEndpoint(region, vpc.getVpcId(), s3, "Gateway", List.of(mainTable),
                List.of(), List.of(), null, null, List.of()).getVpcEndpointId();
        assertEquals(List.of(endpointId), routing(service, vpc, subnet, s3));

        for (String state : List.of("pending", "deleting", "deleted", "failed")) {
            stored(service, region, endpointId).setState(state);
            assertEquals(List.of(), routing(service, vpc, subnet, s3), state);
        }
        stored(service, region, endpointId).setState("available");
        assertEquals(List.of(endpointId), routing(service, vpc, subnet, s3));
    }

    private static VpcEndpoint stored(Ec2Service service, String region, String endpointId) {
        return service.describeVpcEndpoints(region, List.of(endpointId), Map.of()).getFirst();
    }

    private static List<String> routing(Ec2Service service, Vpc vpc, String subnet, String serviceName) {
        return service.gatewayEndpointsRouting(vpc.getOwnerId(), "us-east-1", vpc.getVpcId(), subnet, serviceName)
                .stream().map(VpcEndpoint::getVpcEndpointId).toList();
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage()).thenReturn(storage);
        when(storage.mode()).thenReturn("persistent");
        when(storage.services().ec2().mode()).thenReturn(Optional.empty());
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.enabled()).thenReturn(true);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.DOCUMENTATION);
        when(ec2.mockPublicAddress()).thenReturn(Optional.empty());
        return config;
    }
}
