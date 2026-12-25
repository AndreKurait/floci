package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** VPCs of a stack whose CIDR blocks are allocated from the pools of an IPAM. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIpamVpcBlockIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    @Inject
    Ec2IpamService ipams;

    @Inject
    Ec2Service ec2;

    @Test
    void aVpcHasBlocksOfItsPoolsUntilTheStackGivesItOthers() {
        deploy("CreateStack", root, template(24, "one", ""), "CREATE_COMPLETE");
        Vpc vpc = vpc();
        String pool = pool("ipv4");
        assertEquals(List.of("10.50.0.0/24", "10.50.1.0/25"), blocks(vpc));
        VpcIpv6CidrBlockAssociation ipv6 = vpc.getIpv6CidrBlockAssociationSet().getFirst();
        assertEquals("fd12:3456:7800::/56", ipv6.getIpv6CidrBlock());
        assertEquals(List.of("10.50.0.0/24", "10.50.1.0/25"), allocated(pool));
        assertEquals(List.of("fd12:3456:7800::/56"), allocated(pool("ipv6")));
        assertThat(cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().asString(),
                containsString("<OutputValue>10.50.0.0/24 none private</OutputValue>"));

        deploy("UpdateStack", root, template(24, "two", ""), "UPDATE_COMPLETE");
        assertEquals(vpc.getVpcId(), vpc().getVpcId());
        deploy("UpdateStack", root, template(23, "two", CfnStackWaits.failingResourceAfter("Block")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(vpc.getVpcId(), vpc().getVpcId());
        assertEquals(List.of("10.50.0.0/24", "10.50.1.0/25"), allocated(pool));

        deploy("UpdateStack", root, template(23, "two", ""), "UPDATE_COMPLETE");
        Vpc replaced = vpc();
        assertNotEquals(vpc.getVpcId(), replaced.getVpcId());
        assertEquals("10.50.2.0/23", replaced.getCidrBlock());
        assertEquals(blocks(replaced), allocated(pool));

        deleteStack(root);
        assertEquals(List.of(), inAccount(() -> ipams.describeIpams(REGION, List.of())));
    }

    @Test
    void aVpcTakesABlockOnlyFromAPoolItsCallerMayUse() {
        IpamPool pool = inAccount(() -> {
            IpamPool made = ipams.createIpamPool(REGION, ipams.createIpam(REGION, null, List.of(REGION), account)
                    .getPrivateDefaultScopeId(), REGION, null, "ipv4", null, account);
            ipams.provisionIpamPoolCidr(REGION, made.getIpamPoolId(), "10.52.0.0/16");
            return made;
        });
        String template = resource("AWS::EC2::VPC",
                "\"Ipv4IpamPoolId\": \"" + pool.getIpamPoolId() + "\", \"Ipv4NetmaskLength\": 24");
        String vpcs = statement("Allow", "ec2:CreateVpc", "arn:aws:ec2:us-east-1:" + account + ":vpc/*");
        String rest = allow("ec2:DeleteVpc", "ec2:ModifyVpcAttribute", "ec2:CreateTags");
        assertCreateRefused(caller(STACKS_ONLY, rest, vpcs), template, "ec2:CreateVpc", pool.getIpamPoolArn());
        assertEquals(List.of(), allocated(pool.getIpamPoolId()));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, rest, vpcs,
                statement("Allow", "ec2:CreateVpc", pool.getIpamPoolArn())), template, "CREATE_COMPLETE");
        assertEquals(List.of("10.52.0.0/24"), allocated(pool.getIpamPoolId()));
    }

    private Vpc vpc() {
        List<Vpc> own = inAccount(() -> ec2.describeVpcs(REGION, List.of(), Map.of())).stream()
                .filter(vpc -> !vpc.isDefault()).toList();
        assertEquals(1, own.size());
        return own.getFirst();
    }

    private static List<String> blocks(Vpc vpc) {
        return vpc.getCidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::getCidrBlock).toList();
    }

    private String pool(String addressFamily) {
        return inAccount(() -> ipams.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("address-family", List.of(addressFamily))))).getFirst().getIpamPoolId();
    }

    private List<String> allocated(String pool) {
        return inAccount(() -> ipams.getIpamPoolAllocations(REGION, pool)).stream().map(IpamPoolAllocation::getCidr)
                .toList();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private static String template(int netmaskLength, String name, String more) {
        return """
                {"Resources": {
                  "Ipam": {"Type": "AWS::EC2::IPAM"},
                  "Pool": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv4", "Locale": "us-east-1",
                    "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]},
                    "ProvisionedCidrs": [{"Cidr": "10.50.0.0/16"}],
                    "AllocationResourceTags": [{"Key": "team", "Value": "red"}]}},
                  "Pool6": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv6",
                    "Locale": "us-east-1", "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]},
                    "ProvisionedCidrs": [{"Cidr": "fd12:3456:7800::/40"}]}},
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"Ipv4IpamPoolId": {"Ref": "Pool"},
                    "Ipv4NetmaskLength": %d, "Tags": [{"Key": "team", "Value": "red"},
                    {"Key": "Name", "Value": "%s"}]}},
                  "Block": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "Ipv4IpamPoolId": {"Ref": "Pool"}, "Ipv4NetmaskLength": 25}},
                  "Block6": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "Ipv6IpamPoolId": {"Ref": "Pool6"}, "Ipv6NetmaskLength": 56}}%s},
                 "Outputs": {"Blocks": {"Value": {"Fn::Sub":
                   "${Vpc.CidrBlock} ${Block6.IpSource} ${Block6.Ipv6AddressAttribute}"}}}}"""
                .formatted(netmaskLength, name, more);
    }
}
