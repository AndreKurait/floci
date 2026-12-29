package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddressFamily;
import software.amazon.awssdk.services.ec2.model.CreateIpamPoolRequest;
import software.amazon.awssdk.services.ec2.model.CreateVpcRequest;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ec2.model.IpamPoolAllocation;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ec2.model.VpcIpv6CidrBlockAssociation;
import software.amazon.awssdk.services.ec2.model.VpcState;
import software.amazon.awssdk.services.ram.RamClient;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** VPCs whose CIDR blocks are allocated from the pools of an IPAM. */
@QuarkusTest
class Ec2IpamVpcBlockIntegrationTest {

    private static final String OWNER = "555566668167";
    private static final String OTHER = "555566668168";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private Ipam ipam;

    @BeforeEach
    void anIpam() {
        ec2 = client(OWNER, Region.US_EAST_1);
        ipam = ec2.createIpam(request -> request.operatingRegions(region -> region.regionName("us-east-1"))).ipam();
        cleanup.register(() -> ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()).cascade(true)));
    }

    @Test
    void aVpcHasTheFirstFreeBlockOfItsPoolUntilItIsDeleted() {
        String pool = pool("10.40.0.0/16", request -> request.allocationDefaultNetmaskLength(24));
        Vpc first = vpc(request -> request.ipv4IpamPoolId(pool).ipv4NetmaskLength(20));
        assertEquals("10.40.0.0/20", first.cidrBlock());
        Vpc second = vpc(request -> request.ipv4IpamPoolId(pool));
        assertEquals("10.40.16.0/24", second.cidrBlock());
        assertEquals("10.40.128.0/20",
                vpc(request -> request.ipv4IpamPoolId(pool).cidrBlock("10.40.128.0/20")).cidrBlock());

        IpamPoolAllocation allocation = allocations(pool).getFirst();
        assertEquals("10.40.0.0/20", allocation.cidr());
        assertEquals("vpc", allocation.resourceTypeAsString());
        assertEquals(first.vpcId(), allocation.resourceId());
        assertEquals("us-east-1", allocation.resourceRegion());
        assertEquals(OWNER, allocation.resourceOwner());
        String added = ec2.associateVpcCidrBlock(request -> request.vpcId(second.vpcId()).ipv4IpamPoolId(pool)
                .ipv4NetmaskLength(25)).cidrBlockAssociation().associationId();
        assertEquals(List.of("10.40.0.0/20", "10.40.16.0/24", "10.40.128.0/20", "10.40.17.0/25"), cidrs(pool));
        ec2.disassociateVpcCidrBlock(request -> request.associationId(added));
        ec2.deleteVpc(request -> request.vpcId(first.vpcId()));
        assertEquals(List.of("10.40.16.0/24", "10.40.128.0/20"), cidrs(pool));
        assertEquals("10.40.0.0/22", ec2.allocateIpamPoolCidr(request -> request.ipamPoolId(pool).netmaskLength(22))
                .ipamPoolAllocation().cidr());
    }

    /**
     * What
     * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_ipam_release_of_vpc_owned_allocation_frees_the_cidr_for_reuse.py">
     * AWS answered</a>.
     */
    @Test
    void aVpcKeepsItsBlockWhenItsAllocationIsReleased() {
        String pool = pool("10.48.0.0/16", request -> {});
        Vpc vpc = vpc(request -> request.ipv4IpamPoolId(pool).ipv4NetmaskLength(20));
        String allocation = allocations(pool).getFirst().ipamPoolAllocationId();
        assertAwsError("InvalidParameterCombination", 400,
                "No allocation found with ID " + allocation + " and CIDR 10.48.16.0/20.",
                () -> release(pool, allocation, "10.48.16.0/20"));
        assertEquals(List.of("10.48.0.0/20"), cidrs(pool));

        release(pool, allocation, "10.48.0.0/20");
        assertEquals(List.of(), cidrs(pool));
        assertAwsError("InvalidParameterCombination", 400,
                "No allocation found with ID " + allocation + " and CIDR 10.48.0.0/20.",
                () -> release(pool, allocation, "10.48.0.0/20"));
        Vpc kept = ec2.describeVpcs(request -> request.vpcIds(vpc.vpcId())).vpcs().getFirst();
        assertEquals("10.48.0.0/20", kept.cidrBlock());
        assertEquals(VpcState.AVAILABLE, kept.state());

        String manual = ec2.allocateIpamPoolCidr(request -> request.ipamPoolId(pool).cidr("10.48.0.0/20"))
                .ipamPoolAllocation().ipamPoolAllocationId();
        assertAwsError("InvalidParameterCombination", 400, () -> release(pool, manual, "10.48.0.0/24"));
        assertAwsError("MissingParameter", 400, () -> release(pool, null, "10.48.0.0/20"));
        assertAwsError("MissingParameter", 400, () -> release(pool, manual, null));
        ec2.deleteVpc(request -> request.vpcId(vpc.vpcId()));
        assertEquals(List.of("10.48.0.0/20"), cidrs(pool));
    }

    private void release(String pool, String allocation, String cidr) {
        ec2.releaseIpamPoolAllocation(request -> request.ipamPoolId(pool).ipamPoolAllocationId(allocation).cidr(cidr));
    }

    @Test
    void aVpcThatThePoolDoesNotTakeIsNotMadeAndTakesNothing() {
        String pool = pool("10.41.0.0/16", request -> request.allocationMinNetmaskLength(20)
                .allocationMaxNetmaskLength(24).allocationResourceTags(tag -> tag.key("env").value("prod")));
        String everywhere = ec2.createIpamPool(request -> request.ipamScopeId(ipam.privateDefaultScopeId())
                .addressFamily(AddressFamily.IPV4)).ipamPool().ipamPoolId();
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(everywhere).cidr("10.42.0.0/16"));
        String unbounded = pool("10.45.0.0/16", request -> {});
        int before = ec2.describeVpcs().vpcs().size();

        refused(request -> tagged(request, "prod").ipv4IpamPoolId(pool).ipv4NetmaskLength(19));
        refused(request -> tagged(request, "prod").ipv4IpamPoolId(pool).ipv4NetmaskLength(25));
        refused(request -> tagged(request, "prod").ipv4IpamPoolId(pool).cidrBlock("10.41.0.0/19"));
        refused(request -> tagged(request, "prod").ipv4IpamPoolId(pool).cidrBlock("10.43.0.0/24"));
        refused(request -> tagged(request, "test").ipv4IpamPoolId(pool).ipv4NetmaskLength(24));
        refused(request -> request.ipv4IpamPoolId(pool).ipv4NetmaskLength(24));
        refused(request -> tagged(request, "prod").cidrBlock("10.44.0.0/16").ipv6IpamPoolId(pool)
                .ipv6NetmaskLength(24));
        refused(request -> request.ipv4IpamPoolId(everywhere).ipv4NetmaskLength(24));
        assertAwsError("InvalidParameterValue", 400, () -> client(OWNER, Region.US_WEST_2).createVpc(request ->
                tagged(request, "prod").ipv4IpamPoolId(pool).ipv4NetmaskLength(24)));
        assertAwsError("DryRunOperation", 412, () -> ec2.createVpc(request ->
                tagged(request, "prod").ipv4IpamPoolId(pool).ipv4NetmaskLength(24).dryRun(true)));
        assertAwsError("InvalidVpc.Range", 400, () -> ec2.createVpc(request -> request.ipv4IpamPoolId(unbounded)
                .ipv4NetmaskLength(29)));
        assertEquals(before, ec2.describeVpcs().vpcs().size());
        assertEquals(List.of(), cidrs(pool));
        assertEquals(List.of(), cidrs(unbounded));

        assertEquals("10.41.0.0/24", vpc(request -> tagged(request, "prod").ipv4IpamPoolId(pool)
                .ipv4NetmaskLength(24)).cidrBlock());
    }

    @Test
    void aVpcTakesIpv6BlocksOfPoolsOfAmazonsAndOfPrivateAddresses() {
        String regional = ec2.createIpamPool(request -> request.ipamScopeId(ipam.publicDefaultScopeId())
                .addressFamily(AddressFamily.IPV6).locale("us-east-1").publicIpSource("amazon").awsService("ec2"))
                .ipamPool().ipamPoolId();
        assertAwsError("InvalidParameterValue", 400, () -> ec2.provisionIpamPoolCidr(request -> request
                .ipamPoolId(regional).netmaskLength(56)));
        String space = ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(regional).netmaskLength(52))
                .ipamPoolCidr().cidr();
        String development = ec2.createIpamPool(request -> request.ipamScopeId(ipam.publicDefaultScopeId())
                .addressFamily(AddressFamily.IPV6).locale("us-east-1").sourceIpamPoolId(regional)).ipamPool()
                .ipamPoolId();
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(development).netmaskLength(54));

        Vpc vpc = vpc(request -> request.cidrBlock("10.46.0.0/16").ipv6IpamPoolId(development).ipv6NetmaskLength(56));
        VpcIpv6CidrBlockAssociation block = vpc.ipv6CidrBlockAssociationSet().getFirst();
        assertEquals(space.replace("/52", "/56"), block.ipv6CidrBlock());
        assertEquals("IPAM Managed", block.ipv6Pool());
        assertEquals("amazon", block.ipSourceAsString());
        assertEquals("public", block.ipv6AddressAttributeAsString());

        String own = pool("fd12:3456:7800::/40", request -> request.addressFamily(AddressFamily.IPV6)
                .allocationDefaultNetmaskLength(56));
        VpcIpv6CidrBlockAssociation added = ec2.associateVpcCidrBlock(request -> request.vpcId(vpc.vpcId())
                .ipv6IpamPoolId(own)).ipv6CidrBlockAssociation();
        assertEquals("fd12:3456:7800::/56", added.ipv6CidrBlock());
        assertEquals("none", added.ipSourceAsString());
        assertEquals("private", added.ipv6AddressAttributeAsString());
        assertAwsError("InvalidVpc.Range", 400, () -> ec2.associateVpcCidrBlock(request -> request
                .vpcId(vpc.vpcId()).ipv6IpamPoolId(own).ipv6NetmaskLength(62)));
        assertEquals(List.of("fd12:3456:7800::/56"), cidrs(own));

        ec2.disassociateVpcCidrBlock(request -> request.associationId(added.associationId()));
        assertEquals(List.of(), cidrs(own));
        assertEquals(List.of(block.ipv6CidrBlock()), cidrs(development));

        // A VPC keeps its block without the pool, so that a new pool gets another one.
        ec2.deleteIpamPool(request -> request.ipamPoolId(development).cascade(true));
        ec2.deleteIpamPool(request -> request.ipamPoolId(regional).cascade(true));
        String next = ec2.createIpamPool(request -> request.ipamScopeId(ipam.publicDefaultScopeId())
                .addressFamily(AddressFamily.IPV6).locale("us-east-1").publicIpSource("amazon")).ipamPool()
                .ipamPoolId();
        assertNotEquals(space, ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(next).netmaskLength(52))
                .ipamPoolCidr().cidr());
    }

    @Test
    void anotherAccountsPoolIsUsedOnceItIsSharedWithTheCaller() {
        IpamPool pool = ec2.createIpamPool(request -> request.ipamScopeId(ipam.privateDefaultScopeId())
                .addressFamily(AddressFamily.IPV4).locale("us-east-1")).ipamPool();
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool.ipamPoolId()).cidr("10.47.0.0/16"));
        Ec2Client other = client(OTHER, Region.US_EAST_1);
        Consumer<CreateVpcRequest.Builder> wanted = request -> request.ipv4IpamPoolId(pool.ipamPoolId())
                .ipv4NetmaskLength(24);
        assertAwsError("InvalidIpamPoolId.NotFound", 400, () -> other.createVpc(wanted));
        assertAwsError("InvalidIpamPoolId.NotFound", 400, () -> other.allocateIpamPoolCidr(request -> request
                .ipamPoolId(pool.ipamPoolId()).netmaskLength(24)));
        assertAwsError("InvalidIpamPoolId.NotFound", 400, () -> other.getIpamPoolAllocations(request -> request
                .ipamPoolId(pool.ipamPoolId())));

        try (RamClient ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1, endpoint);
                RamClient otherRam = AwsTestClients.create(RamClient.builder(), OTHER, Region.US_EAST_1, endpoint)) {
            String share = ownerRam.createResourceShare(request -> request.name("pool-" + UUID.randomUUID())
                    .principals(OTHER).resourceArns(pool.ipamPoolArn()).allowExternalPrincipals(true))
                    .resourceShare().resourceShareArn();
            cleanup.register(() -> {
                try (RamClient ram = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1, endpoint)) {
                    ram.deleteResourceShare(request -> request.resourceShareArn(share));
                }
            });
            assertAwsError("InvalidIpamPoolId.NotFound", 400, () -> other.createVpc(wanted));
            String invitation = otherRam.getResourceShareInvitations(request -> request.resourceShareArns(share))
                    .resourceShareInvitations().getFirst().resourceShareInvitationArn();
            otherRam.acceptResourceShareInvitation(request -> request.resourceShareInvitationArn(invitation));
        }
        Vpc vpc = other.createVpc(wanted).vpc();
        cleanup.register(() -> other.deleteVpc(request -> request.vpcId(vpc.vpcId())));
        assertEquals("10.47.0.0/24", vpc.cidrBlock());
        IpamPoolAllocation allocation = allocations(pool.ipamPoolId()).getFirst();
        assertEquals(OTHER, allocation.resourceOwner());
        assertEquals(vpc.vpcId(), allocation.resourceId());
        assertEquals("10.47.1.0/24", other.allocateIpamPoolCidr(request -> request.ipamPoolId(pool.ipamPoolId())
                .netmaskLength(24)).ipamPoolAllocation().cidr());
        assertEquals(2, other.getIpamPoolAllocations(request -> request.ipamPoolId(pool.ipamPoolId()))
                .ipamPoolAllocations().size());
    }

    private void refused(Consumer<CreateVpcRequest.Builder> request) {
        assertAwsError("InvalidParameterValue", 400, () -> ec2.createVpc(request));
    }

    private static CreateVpcRequest.Builder tagged(CreateVpcRequest.Builder request, String env) {
        return request.tagSpecifications(tags -> tags.resourceType(ResourceType.VPC)
                .tags(tag -> tag.key("env").value(env)));
    }

    private Vpc vpc(Consumer<CreateVpcRequest.Builder> request) {
        Vpc vpc = ec2.createVpc(request).vpc();
        cleanup.register(() -> {
            if (ec2.describeVpcs().vpcs().stream().anyMatch(held -> held.vpcId().equals(vpc.vpcId()))) {
                ec2.deleteVpc(delete -> delete.vpcId(vpc.vpcId()));
            }
        });
        return vpc;
    }

    private String pool(String cidr, Consumer<CreateIpamPoolRequest.Builder> settings) {
        String pool = ec2.createIpamPool(request -> settings.accept(request.ipamScopeId(ipam.privateDefaultScopeId())
                .addressFamily(AddressFamily.IPV4).locale("us-east-1"))).ipamPool().ipamPoolId();
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).cidr(cidr));
        return pool;
    }

    private List<IpamPoolAllocation> allocations(String pool) {
        return ec2.getIpamPoolAllocations(request -> request.ipamPoolId(pool)).ipamPoolAllocations();
    }

    private List<String> cidrs(String pool) {
        return allocations(pool).stream().map(IpamPoolAllocation::cidr).toList();
    }

    private Ec2Client client(String account, Region region) {
        return AwsTestClients.create(Ec2Client.builder(), account, region, endpoint);
    }
}
