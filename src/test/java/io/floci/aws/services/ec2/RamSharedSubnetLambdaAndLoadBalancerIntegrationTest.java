package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionCode;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.lambda.model.VpcConfig;
import software.amazon.awssdk.services.ram.RamClient;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Lambda function and a load balancer name the subnet that another member of the organization shares through AWS
 * RAM. Neither service takes a shared subnet yet: both answer as for a subnet that is not there, and neither makes a
 * network interface in the owner's subnet. The owner is not refused for its own subnet, so it is the share that is
 * not taken, not the request.
 */
@QuarkusTest
class RamSharedSubnetLambdaAndLoadBalancerIntegrationTest {

    /** Its own management account, so no other class meets this organization. */
    private static final String OWNER = "666666666666";
    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String member;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ownerEc2;
    private Ec2Client memberEc2;
    private RamClient ownerRam;
    private LambdaClient memberLambda;
    private LambdaClient ownerLambda;
    private ElasticLoadBalancingV2Client memberElb;
    private ElasticLoadBalancingV2Client ownerElb;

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
        memberLambda = AwsTestClients.create(LambdaClient.builder(), member, Region.US_EAST_1);
        ownerLambda = AwsTestClients.create(LambdaClient.builder(), OWNER, Region.US_EAST_1);
        memberElb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), member, Region.US_EAST_1);
        ownerElb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(() -> {
            ownerEc2.close();
            memberEc2.close();
            ownerRam.close();
            memberLambda.close();
            ownerLambda.close();
            memberElb.close();
            ownerElb.close();
        });
    }

    @Test
    void aFunctionOfAMemberIsNotPutInASubnetSharedWithIt() {
        Network network = network("10.97");
        share(network);
        String group = group(memberEc2, network.vpc());
        String ownersGroup = group(ownerEc2, network.vpc());

        AwsServiceException refused = assertAwsError("InvalidParameterValueException", 400,
                () -> createFunction(memberLambda, member, network.shared(), group));
        assertTrue(refused.getMessage().contains("One or more subnet IDs in VpcConfig do not exist"),
                refused.getMessage());
        assertEquals(0, memberLambda.listFunctions().functions().size());

        String owned = createFunction(ownerLambda, OWNER, network.shared(), ownersGroup);
        assertEquals(List.of(network.shared()), ownerLambda.getFunctionConfiguration(request -> request
                .functionName(owned)).vpcConfig().subnetIds());
        assertEquals(0, memberInterfaceCount());
    }

    @Test
    void aLoadBalancerOfAMemberIsNotPutInASubnetSharedWithIt() {
        Network network = network("10.98");
        share(network);

        assertAwsError("SubnetNotFound", 400, () -> createLoadBalancer(memberElb, network.shared(),
                network.other()));
        assertEquals(0, memberElb.describeLoadBalancers().loadBalancers().size());

        String owned = createLoadBalancer(ownerElb, network.shared(), network.other());
        assertEquals(1, ownerElb.describeLoadBalancers(request -> request.loadBalancerArns(owned))
                .loadBalancers().size());
        assertEquals(0, memberInterfaceCount());
    }

    private String createFunction(LambdaClient client, String account, String subnet, String group) {
        String name = "shared-" + UUID.randomUUID().toString().substring(0, 8);
        String role;
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1)) {
            role = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                    "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                    """)).role().arn();
            cleanup.register(() -> {
                try (IamClient again = AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1)) {
                    again.deleteRole(request -> request.roleName(name));
                }
            });
        }
        byte[] zip = LambdaCodeFixtures.nodeJsZip("exports.handler = async event => event;");
        cleanup.register(() -> {
            try {
                client.deleteFunction(request -> request.functionName(name));
            } catch (AwsServiceException ignored) {
                // A refused create leaves no function to delete.
            }
        });
        client.createFunction(request -> request.functionName(name).runtime(Runtime.NODEJS22_X).role(role)
                .handler("index.handler").code(FunctionCode.builder().zipFile(SdkBytes.fromByteArray(zip)).build())
                .vpcConfig(VpcConfig.builder().subnetIds(subnet).securityGroupIds(group).build()));
        return name;
    }

    private String createLoadBalancer(ElasticLoadBalancingV2Client client, String subnet, String other) {
        String arn = client.createLoadBalancer(request -> request.name("shared-" + UUID.randomUUID().toString()
                .substring(0, 8)).scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnet, other))
                .loadBalancers().getFirst().loadBalancerArn();
        cleanup.register(() -> client.deleteLoadBalancer(request -> request.loadBalancerArn(arn)));
        return arn;
    }

    private int memberInterfaceCount() {
        return memberEc2.describeNetworkInterfaces().networkInterfaces().size();
    }

    private String group(Ec2Client client, String vpc) {
        String group = client.createSecurityGroup(request -> request.groupName("shared-" + UUID.randomUUID())
                .description("shared").vpcId(vpc)).groupId();
        cleanup.register(() -> client.deleteSecurityGroup(request -> request.groupId(group)));
        return group;
    }

    /** A VPC of the owner's with two subnets in two zones, both shared. */
    private Network network(String prefix) {
        String vpc = ownerEc2.createVpc(request -> request.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
        cleanup.register(() -> ownerEc2.deleteVpc(request -> request.vpcId(vpc)));
        String shared = subnet(vpc, prefix + ".1.0/24", "us-east-1a");
        String other = subnet(vpc, prefix + ".2.0/24", "us-east-1b");
        return new Network(vpc, shared, other, arn(shared), arn(other));
    }

    private String subnet(String vpc, String cidr, String zone) {
        String subnet = ownerEc2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)
                .availabilityZone(zone)).subnet().subnetId();
        cleanup.register(() -> ownerEc2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    private void share(Network network) {
        String share = ownerRam.createResourceShare(request -> request.name("subnet-" + UUID.randomUUID())
                .principals(member).resourceArns(network.sharedArn(), network.otherArn())
                .allowExternalPrincipals(false))
                .resourceShare().resourceShareArn();
        cleanup.register(() -> ownerRam.deleteResourceShare(request -> request.resourceShareArn(share)));
    }

    private static String arn(String subnet) {
        return "arn:aws:ec2:us-east-1:" + OWNER + ":subnet/" + subnet;
    }

    private record Network(String vpc, String shared, String other, String sharedArn, String otherArn) {
    }
}
