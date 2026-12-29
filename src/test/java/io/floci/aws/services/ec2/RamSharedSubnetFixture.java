package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Ipv6Fixtures;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;

/**
 * An organization of its own with an owner and one member, and a VPC of the owner's with three subnets in three zones:
 * the first two get shared with the member through AWS RAM, the third never. A service that takes a subnet by id
 * (Lambda, ELBv2) extends it and brings its own clients.
 */
abstract class RamSharedSubnetFixture {

    /** Its own management account, so no other class meets this organization. */
    static final String OWNER = "666666666666";

    final OrganizationsFixture organizations = new OrganizationsFixture();
    String member;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    Ec2Client ownerEc2;
    Ec2Client memberEc2;
    RamClient ownerRam;

    /** An organization of its own, and the clients that outlive the test body; the organization is deleted last. */
    @BeforeEach
    void anOrganizationWithAMember() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        organizations.request(OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}").post("/").then()
                .statusCode(200);
        cleanup.register(organizations::cleanup);
        member = organizations.createAccount(OWNER, "member@example.com", "member");
        try (RamClient management = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1)) {
            management.enableSharingWithAwsOrganization();
        }
        ownerEc2 = AwsTestClients.create(Ec2Client.builder(), OWNER, Region.US_EAST_1);
        memberEc2 = AwsTestClients.create(Ec2Client.builder(), member, Region.US_EAST_1);
        ownerRam = AwsTestClients.create(RamClient.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            memberEc2.close();
            ownerRam.close();
        });
    }

    /** The owner's DeleteSubnet is refused for {@code subnet} because of what a member has in it. */
    void assertKept(String subnet) {
        assertAwsError("DependencyViolation", 400, () -> ownerEc2.deleteSubnet(request -> request.subnetId(subnet)));
    }

    static String name() {
        return "shared-" + UUID.randomUUID().toString().substring(0, 8);
    }

    String group(Ec2Client client, String vpc) {
        String group = client.createSecurityGroup(request -> request.groupName("shared-" + UUID.randomUUID())
                .description("shared").vpcId(vpc)).groupId();
        cleanup.register(() -> client.deleteSecurityGroup(request -> request.groupId(group)));
        return group;
    }

    /** A VPC of the owner's with three subnets in three zones: the first two get shared, the third never. */
    Network network(String prefix, boolean ipv6) {
        String vpc = ownerEc2.createVpc(request -> request.cidrBlock(prefix + ".0.0/16")
                .amazonProvidedIpv6CidrBlock(ipv6)).vpc().vpcId();
        cleanup.register(() -> ownerEc2.deleteVpc(request -> request.vpcId(vpc)));
        String block = !ipv6 ? null : ownerEc2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String shared = subnet(vpc, prefix + ".1.0/24", "us-east-1a", block, 1);
        String other = subnet(vpc, prefix + ".2.0/24", "us-east-1b", block, 2);
        String unshared = subnet(vpc, prefix + ".3.0/24", "us-east-1c", block, 3);
        return new Network(vpc, shared, other, unshared, arn(shared), arn(other));
    }

    private String subnet(String vpc, String cidr, String zone, String vpcBlock, int number) {
        String ipv6 = vpcBlock == null ? null : Ec2Ipv6Fixtures.subnetBlock(vpcBlock, number);
        String subnet = ownerEc2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)
                .availabilityZone(zone).ipv6CidrBlock(ipv6)).subnet().subnetId();
        cleanup.register(() -> {
            try {
                ownerEc2.deleteSubnet(request -> request.subnetId(subnet));
            } catch (AwsServiceException ignored) {
                // A subnet the test deleted is not there to delete.
            }
        });
        return subnet;
    }

    Network network(String prefix) {
        return network(prefix, false);
    }

    /** A client of {@code account}, open until the test's resources are deleted. */
    <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder, String account) {
        C client = AwsTestClients.create(builder, account, Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    /** Shares the first two subnets of the network with the member; the share's ARN. */
    String share(Network network) {
        return share(member, false, network.sharedArn(), network.otherArn());
    }

    /** Shares {@code arns} with {@code principal}, of the organization unless {@code external}; the share's ARN. */
    String share(String principal, boolean external, String... arns) {
        String share = ownerRam.createResourceShare(request -> request.name("share-" + UUID.randomUUID())
                .principals(principal).resourceArns(arns).allowExternalPrincipals(external))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> unshare(share));
        return share;
    }

    void unshare(String share) {
        try {
            ownerRam.deleteResourceShare(request -> request.resourceShareArn(share));
        } catch (AwsServiceException ignored) {
            // A share the test ended is not there to end.
        }
    }

    private static String arn(String subnet) {
        return "arn:aws:ec2:us-east-1:" + OWNER + ":subnet/" + subnet;
    }

    record Network(String vpc, String shared, String other, String unshared, String sharedArn, String otherArn) {
    }
}
