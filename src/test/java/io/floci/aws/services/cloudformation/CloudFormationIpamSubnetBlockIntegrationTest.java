package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolSourceResource;
import io.floci.aws.services.ec2.model.Subnet;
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

/** Subnets of a stack whose CIDR blocks are allocated from the pools that plan the address space of their VPC. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIpamSubnetBlockIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    /** A VPC with an IPv4 and an IPv6 block, and a pool that plans each of them. */
    private static final String PLANNED_VPC = """
            "Ipam": {"Type": "AWS::EC2::IPAM"},
            "Pool6": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv6", "Locale": "us-east-1",
              "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]},
              "ProvisionedCidrs": [{"Cidr": "fd12:3456:7800::/40"}]}},
            "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.60.0.0/16"}},
            "Block6": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": {"Ref": "Vpc"},
              "Ipv6IpamPoolId": {"Ref": "Pool6"}, "Ipv6NetmaskLength": 56}},
            "Plan6": {"Type": "AWS::EC2::IPAMPool", "DependsOn": "Block6", "Properties": {"AddressFamily": "ipv6",
              "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]}, "Description": "plan6",
              "SourceResource": {"ResourceId": {"Ref": "Vpc"}, "ResourceType": "vpc",
                "ResourceRegion": {"Ref": "AWS::Region"}, "ResourceOwner": {"Ref": "AWS::AccountId"}},
              "ProvisionedCidrs": [{"Cidr": "fd12:3456:7800::/56"}]}},
            """;

    @Inject
    Ec2IpamService ipams;

    @Inject
    Ec2Service ec2;

    @Test
    void aSubnetHasBlocksOfThePoolsOfItsVpcUntilTheStackGivesItOthers() {
        deploy("CreateStack", root, template(28, "one", ""), "CREATE_COMPLETE");
        Subnet subnet = subnet();
        assertEquals("10.60.1.0/28", subnet.getCidrBlock());
        assertEquals(List.of("fd12:3456:7800::/64"), subnet.getIpv6CidrBlockAssociationSet().stream()
                .map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock).toList());
        assertEquals(new IpamPoolSourceResource(subnet.getVpcId(), "vpc", REGION, account),
                pool("development").getSourceResource());
        assertEquals(List.of("10.60.1.0/28"), allocated("development"));
        assertEquals(List.of("fd12:3456:7800::/64"), allocated("plan6"));
        assertThat(cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().asString(),
                containsString("<OutputValue>none private</OutputValue>"));

        deploy("UpdateStack", root, template(28, "two", ""), "UPDATE_COMPLETE");
        assertEquals(subnet.getSubnetId(), subnet().getSubnetId());
        deploy("UpdateStack", root, template(27, "two", CfnStackWaits.failingResourceAfter("Subnet")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(subnet.getSubnetId(), subnet().getSubnetId());
        assertEquals(List.of("10.60.1.0/28"), allocated("development"));

        deploy("UpdateStack", root, template(27, "two", ""), "UPDATE_COMPLETE");
        assertNotEquals(subnet.getSubnetId(), subnet().getSubnetId());
        assertEquals("10.60.1.32/27", subnet().getCidrBlock());
        assertEquals(List.of("10.60.1.32/27"), allocated("development"));

        deleteStack(root);
        assertEquals(List.of(), inAccount(() -> ipams.describeIpams(REGION, List.of())));
    }

    @Test
    void anotherIpv6BlockOfThePoolTakesThePlaceOfTheOneASubnetHas() {
        deploy("CreateStack", root, ipv6Template("fd12:3456:7800::/64"), "CREATE_COMPLETE");
        String subnet = subnet().getSubnetId();
        assertEquals(List.of("fd12:3456:7800::/64"), allocated("plan6"));
        deploy("UpdateStack", root, ipv6Template("fd12:3456:7800:20::/60"), "UPDATE_COMPLETE");
        assertEquals(subnet, subnet().getSubnetId());
        assertEquals(List.of("fd12:3456:7800:20::/60"), allocated("plan6"));
        deleteStack(root);
    }

    @Test
    void aSubnetTakesABlockOnlyFromAPoolItsCallerMayUse() {
        String vpc = inAccount(() -> ec2.createVpc(REGION, "10.61.0.0/16", false)).getVpcId();
        IpamPool pool = inAccount(() -> {
            IpamPool made = ipams.createIpamPool(REGION, ipams.createIpam(REGION, null, List.of(REGION), account)
                    .getPrivateDefaultScopeId(), null, null, "ipv4", null, account,
                    new Ec2IpamService.PoolSettings(null, null, null, null, null, null, null, null,
                            new IpamPoolSourceResource(vpc, "vpc", REGION, account)), null, List.of());
            ipams.provisionIpamPoolCidr(REGION, made.getIpamPoolId(), "10.61.0.0/16");
            return made;
        });
        String template = resource("AWS::EC2::Subnet", "\"VpcId\": \"" + vpc + "\", \"Ipv4IpamPoolId\": \""
                + pool.getIpamPoolId() + "\", \"Ipv4NetmaskLength\": 24");
        String ec2Arn = "arn:aws:ec2:us-east-1:" + account + ":";
        String subnets = statement("Allow", "ec2:CreateSubnet", ec2Arn + "subnet/*");
        String ofVpc = statement("Allow", "ec2:CreateSubnet", ec2Arn + "vpc/*");
        String rest = allow("ec2:DeleteSubnet", "ec2:ModifySubnetAttribute", "ec2:CreateTags");
        assertCreateRefused(caller(STACKS_ONLY, rest, subnets, ofVpc), template, "ec2:CreateSubnet",
                pool.getIpamPoolArn());
        assertEquals(List.of(), allocated(pool));
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, rest, subnets, ofVpc,
                statement("Allow", "ec2:CreateSubnet", pool.getIpamPoolArn())), template, "CREATE_COMPLETE");
        assertEquals(List.of("10.61.0.0/24"), allocated(pool));
    }

    private Subnet subnet() {
        List<Subnet> own = inAccount(() -> ec2.describeSubnets(REGION, List.of(), Map.of())).stream()
                .filter(subnet -> !subnet.isDefaultForAz()).toList();
        assertEquals(1, own.size());
        return own.getFirst();
    }

    private IpamPool pool(String description) {
        return inAccount(() -> ipams.describeIpamPools(REGION, List.of(),
                List.of(Map.entry("description", List.of(description))))).getFirst();
    }

    private List<String> allocated(String pool) {
        return allocated(pool(pool));
    }

    private List<String> allocated(IpamPool pool) {
        return inAccount(() -> ipams.getIpamPoolAllocations(REGION, pool.getIpamPoolId())).stream()
                .map(IpamPoolAllocation::getCidr).toList();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private static String template(int netmaskLength, String name, String more) {
        return "{\"Resources\": {" + PLANNED_VPC + """
                  "Plan": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv4",
                    "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]},
                    "SourceResource": {"ResourceId": {"Ref": "Vpc"}, "ResourceType": "vpc",
                      "ResourceRegion": {"Ref": "AWS::Region"}, "ResourceOwner": {"Ref": "AWS::AccountId"}},
                    "ProvisionedCidrs": [{"Cidr": "10.60.0.0/16"}]}},
                  "Development": {"Type": "AWS::EC2::IPAMPool", "Properties": {"AddressFamily": "ipv4",
                    "IpamScopeId": {"Fn::GetAtt": ["Ipam", "PrivateDefaultScopeId"]}, "Description": "development",
                    "SourceIpamPoolId": {"Ref": "Plan"}, "ProvisionedCidrs": [{"Cidr": "10.60.1.0/24"}],
                    "AllocationResourceTags": [{"Key": "team", "Value": "red"}]}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "Ipv4IpamPoolId": {"Ref": "Development"}, "Ipv4NetmaskLength": %d,
                    "Tags": [{"Key": "team", "Value": "red"}, {"Key": "Name", "Value": "%s"}]}},
                  "SubnetBlock6": {"Type": "AWS::EC2::SubnetCidrBlock", "Properties": {"SubnetId": {"Ref": "Subnet"},
                    "Ipv6IpamPoolId": {"Ref": "Plan6"}, "Ipv6NetmaskLength": 64}}%s},
                 "Outputs": {"Source": {"Value": {"Fn::Sub":
                   "${SubnetBlock6.IpSource} ${SubnetBlock6.Ipv6AddressAttribute}"}}}}"""
                .formatted(netmaskLength, name, more);
    }

    private static String ipv6Template(String cidr) {
        return "{\"Resources\": {" + PLANNED_VPC + """
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.60.0.0/24", "Ipv6IpamPoolId": {"Ref": "Plan6"}, "Ipv6CidrBlock": "%s"}}}}"""
                .formatted(cidr);
    }
}
