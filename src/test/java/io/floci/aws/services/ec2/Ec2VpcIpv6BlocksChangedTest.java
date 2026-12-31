package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.ec2.net.VpcIpv6Blocks;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The router between VPCs hears of each IPv6 block that a VPC gets or loses, once the block is stored. */
class Ec2VpcIpv6BlocksChangedTest {
    private static final String REGION = "us-east-1";

    @Test
    @SuppressWarnings("unchecked")
    void theRouterSeesTheBlocksThatAreLeftAfterEachChange() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                new Ec2ImageCatalog(), new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory("000000000000"));
        service.restoreMetadataRegistrations();
        ArgumentCaptor<Supplier<VpcIpv6Blocks>> given = ArgumentCaptor.forClass(Supplier.class);
        verify(containers).setVpcIpv6Blocks(given.capture());
        List<Set<String>> crossing = new ArrayList<>();
        doAnswer(call -> crossing.add(given.getValue().get().crossing())).when(containers).vpcIpv6BlocksChanged();

        String first = service.createVpc(REGION, "10.1.0.0/16", false).getVpcId();
        String second = service.createVpc(REGION, "10.2.0.0/16", false).getVpcId();
        service.associateIpamIpv6CidrBlock(REGION, first, block("1", "2600:1f18:0:a600::/56"));
        service.associateIpamIpv6CidrBlock(REGION, second, block("2", "2600:1f18:0:a680::/60"));
        service.disassociateVpcCidrBlock(REGION, "vpc-cidr-assoc-1");
        service.deleteVpc(REGION, second);

        assertEquals(List.of(Set.of("2600:1f18:0:a600::/56"), Set.of(), Set.of("2600:1f18:0:a680::/60"), Set.of()), crossing);
    }

    private static VpcIpv6CidrBlockAssociation block(String id, String cidr) {
        return new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-" + id, cidr, REGION);
    }
}
