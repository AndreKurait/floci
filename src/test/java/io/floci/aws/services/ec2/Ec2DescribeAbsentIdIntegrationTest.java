package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A describe action that names an ID which is not there is refused, with the code and text AWS's evaluation suite
 * records for the action. Before, it was answered with an empty list.
 */
@QuarkusTest
class Ec2DescribeAbsentIdIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726910000000L);

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            DescribeAddresses | AllocationId.1=eipalloc-0a1b2c3d4e5f60718 | InvalidAllocationID.NotFound \
            | The allocation ID 'eipalloc-0a1b2c3d4e5f60718' does not exist
            DescribeAddresses | PublicIp.1=198.51.100.7 | InvalidAddress.NotFound | Address '198.51.100.7' not found.
            DescribeDhcpOptions | DhcpOptionsId.1=dopt-0a1b2c3d4e5f60718 | InvalidDhcpOptionID.NotFound \
            | The dhcpOption ID 'dopt-0a1b2c3d4e5f60718' does not exist
            DescribeIamInstanceProfileAssociations | AssociationId.1=iip-assoc-0a1b2c3d4e5f60718 \
            | InvalidAssociationID.NotFound | An invalid association-id of 'iip-assoc-0a1b2c3d4e5f60718' was given
            DescribeInstanceConnectEndpoints | InstanceConnectEndpointId.1=eice-0a1b2c3d4e5f60718 \
            | InvalidInstanceConnectEndpointId.NotFound | The Instance Connect Endpoint eice-0a1b2c3d4e5f60718 does \
            not exist. Add an existing Instance Connect Endpoint ID and retry your request.
            DescribeInstanceCreditSpecifications | InstanceId.1=i-0a1b2c3d4e5f60718 | InvalidInstanceID.NotFound \
            | The instance ID i-0a1b2c3d4e5f60718 does not exist or has been terminated. Change the ID and try again.
            DescribeInstanceStatus | InstanceId.1=i-0a1b2c3d4e5f60718 | InvalidInstanceID.NotFound \
            | The instance ID 'i-0a1b2c3d4e5f60718' does not exist
            DescribeInstanceStatus | InstanceId.1=i-12345678&InstanceId.2=i-87654321 | InvalidInstanceID.NotFound \
            | The instance IDs 'i-12345678, i-87654321' do not exist
            DescribeInstances | InstanceId.1=i-12345678&InstanceId.2=i-87654321 | InvalidInstanceID.NotFound \
            | The instance IDs 'i-12345678, i-87654321' do not exist
            DescribeIpamPools | IpamPoolId.1=ipam-pool-0a1b2c3d4e5f60718 | InvalidIpamPoolId.NotFound \
            | The IPAM pool (ipam-pool-0a1b2c3d4e5f60718) does not exist.
            DescribeIpamScopes | IpamScopeId.1=ipam-scope-0a1b2c3d4e5f60718 | InvalidIpamScopeId.NotFound \
            | The IPAM scope (ipam-scope-0a1b2c3d4e5f60718) does not exist.
            DescribeIpams | IpamId.1=ipam-0a1b2c3d4e5f60718 | InvalidIpamId.NotFound \
            | The IPAM (ipam-0a1b2c3d4e5f60718) does not exist.
            DescribeKeyPairs | KeyPairId.1=key-0a1b2c3d4e5f60718 | InvalidKeyPair.NotFound \
            | The keyPairId 'key-0a1b2c3d4e5f60718' does not exist
            DescribeLaunchTemplateVersions | LaunchTemplateId=lt-0a1b2c3d4e5f60718 | InvalidLaunchTemplateId.NotFound \
            | The specified launch template, with template ID lt-0a1b2c3d4e5f60718, does not exist.
            DescribeLaunchTemplateVersions | LaunchTemplateName=absent | InvalidLaunchTemplateName.NotFoundException \
            | The specified launch template, with template name absent, does not exist.
            DescribeLaunchTemplates | LaunchTemplateId.1=lt-0a1b2c3d4e5f60718 | InvalidLaunchTemplateId.NotFound \
            | At least one of the launch templates specified in the request does not exist.
            DescribeLaunchTemplates | LaunchTemplateName.1=(b).c/d_e | InvalidLaunchTemplateName.NotFoundException \
            | At least one of the launch templates specified in the request does not exist.
            DescribeNetworkAcls | NetworkAclId.1=acl-0a1b2c3d4e5f60718 | InvalidNetworkAclID.NotFound \
            | The networkAcl ID 'acl-0a1b2c3d4e5f60718' does not exist
            DescribeNetworkInterfaces | NetworkInterfaceId.1=eni-12345 | InvalidNetworkInterfaceID.NotFound \
            | The networkInterface ID 'eni-12345' does not exist
            DescribePrefixLists | PrefixListId.1=pl-0a1b2c3d4e5f60718 | InvalidPrefixListId.NotFound \
            | The Prefix List Id 'pl-0a1b2c3d4e5f60718' does not exist
            DescribeRegions | RegionName.1=us-nowhere-9 | InvalidParameterValue | Invalid region: [us-nowhere-9]
            DescribeRouteTables | RouteTableId.1=rtb-0a1b2c3d4e5f60718 | InvalidRouteTableID.NotFound \
            | The routeTable ID 'rtb-0a1b2c3d4e5f60718' does not exist
            DescribeSecurityGroupRules | SecurityGroupRuleId.1=sgr-0a1b2c3d4e5f60718 \
            | InvalidSecurityGroupRuleId.NotFound | The security group rule ID 'sgr-0a1b2c3d4e5f60718' does not exist
            DescribeSecurityGroups | GroupId.1=sg-0a1b2c3d4e5f60718 | InvalidGroup.NotFound \
            | The security group 'sg-0a1b2c3d4e5f60718' does not exist
            DescribeVpcEndpoints | VpcEndpointId.1=vpce-123 | InvalidVpcEndpointId.NotFound \
            | The Vpc Endpoint Id 'vpce-123' does not exist
            DescribeVpcPeeringConnections | VpcPeeringConnectionId.1=pcx-0a1b2c3d4e5f60718 \
            | InvalidVpcPeeringConnectionID.NotFound \
            | The vpcPeeringConnection ID 'pcx-0a1b2c3d4e5f60718' does not exist
            GetIpamPoolAllocations | IpamPoolId=ipam-pool-0a1b2c3d4e5f60718 | InvalidIpamPoolId.NotFound \
            | The ipam-pool ID 'ipam-pool-0a1b2c3d4e5f60718' does not exist
            GetIpamPoolCidrs | IpamPoolId=ipam-pool-0a1b2c3d4e5f60718 | InvalidIpamPoolId.NotFound \
            | The ipam-pool ID 'ipam-pool-0a1b2c3d4e5f60718' does not exist
            GetManagedPrefixListEntries | PrefixListId=pl-0a1b2c3d4e5f60718 | InvalidPrefixListID.NotFound \
            | The prefix list (pl-0a1b2c3d4e5f60718) does not exist.
            GetTransitGatewayRouteTableAssociations | TransitGatewayRouteTableId=tgw-rtb-0a1b2c3d4e5f60718 \
            | InvalidRouteTableID.NotFound \
            | Transit Gateway Route Table tgw-rtb-0a1b2c3d4e5f60718 was deleted or does not exist.
            GetTransitGatewayRouteTablePropagations | TransitGatewayRouteTableId=tgw-rtb-0a1b2c3d4e5f60718 \
            | InvalidRouteTableID.NotFound \
            | Transit Gateway Route Table tgw-rtb-0a1b2c3d4e5f60718 was deleted or does not exist.
            """)
    void anAbsentIdIsRefused(String action, String query, String code, String message) {
        assertRefused(action, query, code, message);
    }

    /** The first ID is one that could be there, and is not named. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            DescribeInstances | InstanceId.1=i-0a1b2c3d4e5f60718&InstanceId.2=None | InvalidInstanceID.Malformed \
            | Invalid id: 'None'
            DescribeInstanceStatus | InstanceId.1=vpc-0a1b2c3d4e5f60718 | InvalidInstanceID.Malformed \
            | Invalid id: 'vpc-0a1b2c3d4e5f60718'
            DescribeKeyPairs | KeyPairId.1=key-123 | InvalidParameterValue | Invalid value 'key-123' for keyPairId.
            DescribeLaunchTemplateVersions | LaunchTemplateName=a:v1 | InvalidLaunchTemplateName.MalformedException \
            | A launch template name must be between 3 and 128 characters, and may contain letters, numbers, and the \
            following characters: - ( ) . / _.
            DescribeLaunchTemplates | LaunchTemplateName.1=absent&LaunchTemplateName.2=a copy \
            | InvalidLaunchTemplateName.MalformedException | The following launch template names are malformed: a copy
            DescribeNetworkInterfaces | NetworkInterfaceId.1=eni-0123456789abcdef0&NetworkInterfaceId.2=eni-10.80.4.37 \
            | InvalidNetworkInterfaceId.Malformed | Invalid id: 'eni-10.80.4.37'
            DescribeVpcEndpoints | VpcEndpointId.1=vpc-0000531316e310f9f | InvalidVpcEndpointId.Malformed \
            | Invalid Id: 'vpc-0000531316e310f9f' (expecting 'vpce-...; the Id may only contain lowercase \
            alphanumeric characters and a single dash')
            """)
    void aMalformedIdIsNamedFirst(String action, String query, String code, String message) {
        assertRefused(action, query, code, message.startsWith("Invalid id: ") ? message.replace('\'', '"') : message);
    }

    /** The filter leaves the named one out, which is no error. */
    @ParameterizedTest
    @CsvSource({
            "DescribeNetworkAcls,NetworkAclId.1,networkAclSet.item.networkAclId",
            "DescribeRouteTables,RouteTableId.1,routeTableSet.item.routeTableId",
            "DescribeSecurityGroups,GroupId.1,securityGroupInfo.item.groupId"
    })
    void aFilterNarrowsWhatIsNamed(String action, String parameter, String ids) {
        String vpc = vpc();
        String path = action + "Response." + ids;
        String id = ec2(account, action, "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc).getString(path);

        assertEquals(id, ec2(account, action, parameter, id, "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc)
                .getString(path));
        assertEquals("", ec2(account, action, parameter, id, "Filter.1.Name", "vpc-id", "Filter.1.Value.1",
                "vpc-0a1b2c3d4e5f60718").getString(path));
    }

    @Test
    void theFirstAbsentIdOfTheRequestIsNamed() {
        String table = ec2(account, "DescribeRouteTables", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc())
                .getString("DescribeRouteTablesResponse.routeTableSet.item.routeTableId");

        assertRefused("DescribeRouteTables", "RouteTableId.1=" + table + "&RouteTableId.2=rtb-0a1b2c3d4e5f60719"
                + "&RouteTableId.3=rtb-0a1b2c3d4e5f60718", "InvalidRouteTableID.NotFound",
                "The routeTable ID 'rtb-0a1b2c3d4e5f60719' does not exist");
    }

    @Test
    void aGroupNameIsLookedUpInTheDefaultVpcAlone() {
        String defaultVpc = ec2(account, "DescribeVpcs", "Filter.1.Name", "is-default", "Filter.1.Value.1", "true")
                .getString("DescribeVpcsResponse.vpcSet.item.vpcId");
        String inDefault = group("in-default", defaultVpc);
        String elsewhere = group("elsewhere", vpc());

        assertEquals(inDefault, groups("GroupName.1", "in-default"));
        assertEquals("", groups("GroupName.1", "in-default", "GroupId.1", elsewhere));
        assertEquals(elsewhere, groups("Filter.1.Name", "group-name", "Filter.1.Value.1", "elsewhere"));
        assertRefused("DescribeSecurityGroups", "GroupName.1=in-default&GroupName.2=elsewhere", "InvalidGroup.NotFound",
                "The security group 'elsewhere' does not exist in default VPC '" + defaultVpc + "'");
    }

    /** The status of an instance that does not run is left out, and the instance is there. */
    @Test
    void aStoppedInstanceHasNoStatusAndIsNoError() {
        String instance = ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType", "t3.micro",
                "MinCount", "1", "MaxCount", "1").getString("RunInstancesResponse.instancesSet.item.instanceId");
        ec2(account, "StopInstances", "InstanceId.1", instance);

        assertEquals("", ec2(account, "DescribeInstanceStatus", "InstanceId.1", instance)
                .getString("DescribeInstanceStatusResponse.instanceStatusSet.item.instanceId"));
        assertRefused("DescribeInstanceStatus", "InstanceId.1=" + instance + "&InstanceId.2=i-0a1b2c3d4e5f60718",
                "InvalidInstanceID.NotFound", "The instance ID 'i-0a1b2c3d4e5f60718' does not exist");
    }

    private String vpc() {
        return ec2(account, "CreateVpc", "CidrBlock", "10.75.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
    }

    private String group(String name, String vpc) {
        return ec2(account, "CreateSecurityGroup", "GroupName", name, "GroupDescription", "a group", "VpcId", vpc)
                .getString("CreateSecurityGroupResponse.groupId");
    }

    private String groups(String... params) {
        return ec2(account, "DescribeSecurityGroups", params)
                .getString("DescribeSecurityGroupsResponse.securityGroupInfo.item.groupId");
    }

    private void assertRefused(String action, String query, String code, String message) {
        XmlPath error = QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/").then()
                .statusCode(400).extract().xmlPath();
        assertEquals(code + ": " + message, error.getString("Response.Errors.Error.Code") + ": "
                + error.getString("Response.Errors.Error.Message"));
    }
}
