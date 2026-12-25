package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DisassociateSubnetCidrBlockResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.SubnetIpv6CidrBlockAssociation;

import java.net.UnknownHostException;
import java.util.List;

import static io.floci.aws.testing.Ec2Ipv6Fixtures.subnetPrefix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AssociateSubnetCidrBlock and DisassociateSubnetCidrBlock through the AWS SDK. */
@QuarkusTest
class Ec2AssociateSubnetCidrBlockIntegrationTest {

    private static final String ACCOUNT = "555566668131";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Ec2Service service;

    private Ec2Client ec2;
    private String vpc;
    private String prefix;

    @BeforeEach
    void aVpcWithAnIpv6Block() throws UnknownHostException {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_WEST_2);
        cleanup.register(ec2::close);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.97.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        prefix = subnetPrefix(ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock());
    }

    @Test
    void aSubnetGivesAddressesFromTheBlockItWasGivenAndKeepsItWhileOneIsHeld() {
        String subnet = subnet("10.97.1.0/24");
        SubnetIpv6CidrBlockAssociation given = associate(subnet, prefix.toUpperCase() + ":0:0:0:abcd/64");
        assertTrue(given.associationId().startsWith("subnet-cidr-assoc-"));
        assertEquals(prefix + "::/64", given.ipv6CidrBlock());
        assertEquals("associated", given.ipv6CidrBlockState().stateAsString());
        assertEquals(List.of(given), blocks(subnet));

        String eni = ec2.createNetworkInterface(request -> request.subnetId(subnet).ipv6AddressCount(1))
                .networkInterface().networkInterfaceId();
        String address = ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni)).networkInterfaces()
                .getFirst().ipv6Addresses().getFirst().ipv6Address();
        assertTrue(address.startsWith(prefix), address);
        assertError("DependencyViolation", () -> disassociate(given.associationId()));
        assertEquals(List.of(given), blocks(subnet));
        ec2.unassignIpv6Addresses(request -> request.networkInterfaceId(eni).ipv6Addresses(address));

        DisassociateSubnetCidrBlockResponse taken = disassociate(given.associationId());
        assertEquals(subnet, taken.subnetId());
        assertEquals(given.ipv6CidrBlock(), taken.ipv6CidrBlockAssociation().ipv6CidrBlock());
        assertEquals("disassociated", taken.ipv6CidrBlockAssociation().ipv6CidrBlockState().stateAsString());
        assertEquals(List.of(), blocks(subnet));
        assertError("InvalidSubnetCidrBlockAssociationID.NotFound", () -> disassociate(given.associationId()));
        assertError("InvalidParameterValue", () -> ec2.assignIpv6Addresses(request ->
                request.networkInterfaceId(eni).ipv6AddressCount(1)));
        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
    }

    @Test
    void aBlockHasToBeTheVpcsAndNoOtherSubnets() {
        String subnet = subnet("10.97.1.0/24");
        String other = subnet("10.97.2.0/24");
        associate(other, prefix + "::/64");
        assertError("InvalidSubnet.Conflict", () -> associate(subnet, prefix + "::/64"));
        String wider = prefix.substring(0, prefix.length() - 1) + "0::/60";
        assertError("InvalidSubnet.Conflict", () -> associate(subnet, wider));
        assertError("InvalidSubnet.Range", () -> associate(subnet, "2001:db8:1234:1a00::/64"));
        assertError("InvalidSubnet.Range", () -> associate(subnet, prefix + "::/68"));
        assertError("InvalidSubnet.Range", () -> associate(subnet, prefix + "::/63"));
        assertError("InvalidParameterValue", () -> associate(subnet, "10.97.3.0/24"));
        assertError("InvalidParameterValue", () -> associate(other, prefix + "::/64"));
        assertError("InvalidSubnetID.NotFound", () -> associate("subnet-00000000", prefix + "::/64"));
        assertError("MissingParameter", () -> associate(subnet, null));
        assertError("InvalidIpamPoolId.NotFound", () -> ec2.associateSubnetCidrBlock(request -> request.subnetId(subnet)
                .ipv6IpamPoolId("ipam-pool-0123456789abcdef0").ipv6NetmaskLength(64)));
        assertEquals(List.of(), blocks(subnet));
    }

    @Test
    void theMetadataOfAnInstanceListsTheBlockItsSubnetGot() {
        String subnet = subnet("10.97.1.0/24");
        String instance = ec2.runInstances(request -> request.imageId("ami-ipv6-subnet").instanceType("t3.micro")
                .minCount(1).maxCount(1).subnetId(subnet)).instances().getFirst().instanceId();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(instance)));
        assertEquals(List.of(), listed(instance));
        String association = associate(subnet, prefix + "::/64").associationId();
        assertEquals(List.of(prefix + "::/64"), listed(instance));
        disassociate(association);
        assertEquals(List.of(), listed(instance));
    }

    private List<String> listed(String instance) {
        return service.findInstanceById(ACCOUNT, instance).getNetworkInterfaces().getFirst().getSubnetIpv6CidrBlocks();
    }

    private String subnet(String cidrBlock) {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidrBlock)).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    private SubnetIpv6CidrBlockAssociation associate(String subnet, String cidrBlock) {
        return ec2.associateSubnetCidrBlock(request -> request.subnetId(subnet).ipv6CidrBlock(cidrBlock))
                .ipv6CidrBlockAssociation();
    }

    private DisassociateSubnetCidrBlockResponse disassociate(String association) {
        return ec2.disassociateSubnetCidrBlock(request -> request.associationId(association));
    }

    private List<SubnetIpv6CidrBlockAssociation> blocks(String subnet) {
        return ec2.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .ipv6CidrBlockAssociationSet();
    }

    private static void assertError(String code, Runnable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode());
    }
}
