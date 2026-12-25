package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddressFamily;
import software.amazon.awssdk.services.ec2.model.CreateIpamPoolRequest;
import software.amazon.awssdk.services.ec2.model.CreateSubnetRequest;
import software.amazon.awssdk.services.ec2.model.CreateVpcRequest;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ec2.model.IpamPoolAllocation;
import software.amazon.awssdk.services.ec2.model.IpamPoolSourceResource;
import software.amazon.awssdk.services.ec2.model.IpamPoolSourceResourceRequest;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.SubnetIpv6CidrBlockAssociation;
import software.amazon.awssdk.services.ec2.model.Vpc;

import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Subnets whose CIDR blocks are allocated from the pools that plan the address space of their VPC. */
@QuarkusTest
class Ec2IpamSubnetBlockIntegrationTest {

    private static final String ACCOUNT = "555566668169";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private Ipam ipam;

    @BeforeEach
    void anIpam() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        ipam = ec2.createIpam(request -> request.operatingRegions(region -> region.regionName("us-east-1"))).ipam();
        cleanup.register(() -> ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()).cascade(true)));
    }

    @Test
    void aSubnetHasTheFirstFreeBlockOfAPoolThatPlansItsVpc() {
        String vpc = vpc(request -> request.cidrBlock("10.50.0.0/20")).vpcId();
        IpamPool plan = pool(request -> request.sourceResource(of(vpc)));
        assertEquals(IpamPoolSourceResource.builder().resourceId(vpc).resourceType("vpc").resourceRegion("us-east-1")
                .resourceOwner(ACCOUNT).build(), plan.sourceResource());
        assertEquals("us-east-1", plan.locale());
        refused(() -> provision(plan, "10.50.0.0/24"));
        provision(plan, "10.50.0.0/20");
        IpamPool second = pool(request -> request.sourceResource(of(vpc)));
        refused(() -> provision(second, "10.50.0.0/20"));

        IpamPool development = pool(request -> request.sourceIpamPoolId(plan.ipamPoolId()));
        assertEquals(plan.sourceResource(), development.sourceResource());
        assertEquals("us-east-1", development.locale());
        assertEquals(List.of(plan.sourceResource(), plan.sourceResource()), ec2.describeIpamPools(request -> request
                .ipamPoolIds(plan.ipamPoolId(), development.ipamPoolId())).ipamPools().stream()
                .map(IpamPool::sourceResource).toList());
        provision(development, "10.50.0.0/24");

        Subnet first = subnet(vpc, request -> request.ipv4IpamPoolId(development.ipamPoolId()).ipv4NetmaskLength(28));
        assertEquals("10.50.0.0/28", first.cidrBlock());
        IpamPoolAllocation allocation = allocations(development).getFirst();
        assertEquals("subnet", allocation.resourceTypeAsString());
        assertEquals(first.subnetId(), allocation.resourceId());
        assertEquals("us-east-1", allocation.resourceRegion());
        assertEquals(ACCOUNT, allocation.resourceOwner());
        refused(() -> ec2.releaseIpamPoolAllocation(request -> request.ipamPoolId(development.ipamPoolId())
                .cidr(allocation.cidr()).ipamPoolAllocationId(allocation.ipamPoolAllocationId())));

        subnet(vpc, request -> request.cidrBlock("10.50.0.16/28"));
        assertEquals("10.50.0.32/28", subnet(vpc, request -> request.ipv4IpamPoolId(development.ipamPoolId())
                .ipv4NetmaskLength(28)).cidrBlock());
        assertEquals("10.50.0.128/25", subnet(vpc, request -> request.ipv4IpamPoolId(development.ipamPoolId())
                .cidrBlock("10.50.0.128/25")).cidrBlock());
        ec2.deleteSubnet(request -> request.subnetId(first.subnetId()));
        assertEquals(List.of("10.50.0.32/28", "10.50.0.128/25"), cidrs(development));
        assertEquals("10.50.0.0/28", subnet(vpc, request -> request.ipv4IpamPoolId(development.ipamPoolId())
                .ipv4NetmaskLength(28)).cidrBlock());
    }

    @Test
    void aPoolThatDoesNotPlanTheVpcGivesItsSubnetsNothing() {
        String vpc = vpc(request -> request.cidrBlock("10.51.0.0/16")).vpcId();
        String other = vpc(request -> request.cidrBlock("10.51.0.0/16")).vpcId();
        IpamPool regional = pool(request -> request.locale("us-east-1"));
        provision(regional, "10.51.0.0/16");
        IpamPool ofTheOther = pool(request -> request.sourceResource(of(other)));
        provision(ofTheOther, "10.51.0.0/16");
        for (IpamPool pool : List.of(regional, ofTheOther)) {
            refused(() -> ec2.createSubnet(request -> request.vpcId(vpc).ipv4IpamPoolId(pool.ipamPoolId())
                    .ipv4NetmaskLength(24)));
        }
        Consumer<CreateSubnetRequest.Builder> tooSmall = request -> request.vpcId(other)
                .ipv4IpamPoolId(ofTheOther.ipamPoolId()).ipv4NetmaskLength(29);
        assertAwsError("InvalidSubnet.Range", 400, () -> ec2.createSubnet(tooSmall));
        assertAwsError("DryRunOperation", 412, () -> ec2.createSubnet(tooSmall.andThen(request -> request
                .ipv4NetmaskLength(24).dryRun(true))));
        assertEquals(List.of(), cidrs(regional));
        assertEquals(List.of(), cidrs(ofTheOther));

        assertAwsError("InvalidParameterCombination", 400, () -> pool(request -> request
                .sourceIpamPoolId(ofTheOther.ipamPoolId()).sourceResource(of(vpc))));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> pool(request -> request
                .sourceResource(of("vpc-0123456789abcdef0"))));
        assertAwsError("InvalidVpcID.NotFound", 400, () -> pool(request -> request.sourceResource(of(vpc).toBuilder()
                .resourceOwner("555566668168").build())));
        assertAwsError("MissingParameter", 400, () -> pool(request -> request.sourceResource(of(vpc).toBuilder()
                .resourceRegion(null).build())));
    }

    @Test
    void aSubnetTakesAnIpv6BlockWhenItIsMadeAndLater() {
        IpamPool own = pool(request -> request.addressFamily(AddressFamily.IPV6).locale("us-east-1"));
        provision(own, "fd34:5678:9a00::/40");
        Vpc vpc = vpc(request -> request.cidrBlock("10.52.0.0/16").ipv6IpamPoolId(own.ipamPoolId())
                .ipv6NetmaskLength(56));
        IpamPool plan = pool(request -> request.addressFamily(AddressFamily.IPV6).sourceResource(of(vpc.vpcId()))
                .allocationDefaultNetmaskLength(64));
        provision(plan, "fd34:5678:9a00::/56");

        SubnetIpv6CidrBlockAssociation block = subnet(vpc.vpcId(), request -> request.cidrBlock("10.52.0.0/24")
                .ipv6IpamPoolId(plan.ipamPoolId())).ipv6CidrBlockAssociationSet().getFirst();
        assertEquals("fd34:5678:9a00::/64", block.ipv6CidrBlock());
        assertEquals("none", block.ipSourceAsString());
        assertEquals("private", block.ipv6AddressAttributeAsString());

        String later = subnet(vpc.vpcId(), request -> request.cidrBlock("10.52.1.0/24")).subnetId();
        assertAwsError("InvalidSubnet.Range", 400, () -> associate(later, plan, 62));
        assertEquals(List.of("fd34:5678:9a00::/64"), cidrs(plan));
        SubnetIpv6CidrBlockAssociation added = associate(later, plan, 60);
        assertEquals("fd34:5678:9a00:10::/60", added.ipv6CidrBlock());
        assertEquals("none", added.ipSourceAsString());
        assertEquals(List.of("fd34:5678:9a00::/64", "fd34:5678:9a00:10::/60"), cidrs(plan));
        ec2.disassociateSubnetCidrBlock(request -> request.associationId(added.associationId()));
        assertEquals(List.of("fd34:5678:9a00::/64"), cidrs(plan));

        // The pool keeps a block its VPC has given up, but no subnet gets a part of it.
        ec2.disassociateSubnetCidrBlock(request -> request.associationId(block.associationId()));
        ec2.disassociateVpcCidrBlock(request -> request
                .associationId(vpc.ipv6CidrBlockAssociationSet().getFirst().associationId()));
        ec2.associateVpcCidrBlock(request -> request.vpcId(vpc.vpcId()).amazonProvidedIpv6CidrBlock(true));
        assertAwsError("InvalidSubnet.Range", 400, () -> associate(later, plan, 64));
        assertAwsError("InvalidSubnet.Range", 400, () -> ec2.createSubnet(request -> request.vpcId(vpc.vpcId())
                .cidrBlock("10.52.2.0/24").ipv6IpamPoolId(plan.ipamPoolId())));
        assertEquals(List.of(), cidrs(plan));
    }

    private static IpamPoolSourceResourceRequest of(String vpc) {
        return IpamPoolSourceResourceRequest.builder().resourceId(vpc).resourceType("vpc").resourceRegion("us-east-1")
                .resourceOwner(ACCOUNT).build();
    }

    private static void refused(Runnable call) {
        assertAwsError("InvalidParameterValue", 400, call::run);
    }

    private IpamPool pool(Consumer<CreateIpamPoolRequest.Builder> settings) {
        return ec2.createIpamPool(request -> settings.accept(request.ipamScopeId(ipam.privateDefaultScopeId())
                .addressFamily(AddressFamily.IPV4))).ipamPool();
    }

    private void provision(IpamPool pool, String cidr) {
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool.ipamPoolId()).cidr(cidr));
    }

    private Vpc vpc(Consumer<CreateVpcRequest.Builder> request) {
        Vpc vpc = ec2.createVpc(request).vpc();
        cleanup.register(() -> ec2.deleteVpc(delete -> delete.vpcId(vpc.vpcId())));
        return vpc;
    }

    private Subnet subnet(String vpc, Consumer<CreateSubnetRequest.Builder> settings) {
        Subnet subnet = ec2.createSubnet(request -> settings.accept(request.vpcId(vpc))).subnet();
        cleanup.register(() -> {
            if (ec2.describeSubnets().subnets().stream().anyMatch(held -> held.subnetId().equals(subnet.subnetId()))) {
                ec2.deleteSubnet(request -> request.subnetId(subnet.subnetId()));
            }
        });
        return subnet;
    }

    private SubnetIpv6CidrBlockAssociation associate(String subnet, IpamPool pool, int netmaskLength) {
        return ec2.associateSubnetCidrBlock(request -> request.subnetId(subnet).ipv6IpamPoolId(pool.ipamPoolId())
                .ipv6NetmaskLength(netmaskLength)).ipv6CidrBlockAssociation();
    }

    private List<IpamPoolAllocation> allocations(IpamPool pool) {
        return ec2.getIpamPoolAllocations(request -> request.ipamPoolId(pool.ipamPoolId())).ipamPoolAllocations();
    }

    private List<String> cidrs(IpamPool pool) {
        return allocations(pool).stream().map(IpamPoolAllocation::cidr).toList();
    }
}
