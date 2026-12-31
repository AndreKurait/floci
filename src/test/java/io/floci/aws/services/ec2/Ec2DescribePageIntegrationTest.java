package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The describe actions answer in pages of {@code MaxResults}, go on with {@code NextToken}, and refuse a page size
 * outside their range, a token they didn't issue and, where AWS does, a list of IDs with {@code MaxResults}.
 */
@QuarkusTest
class Ec2DescribePageIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726900000000L);
    private static final int MADE = 6;

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @ParameterizedTest
    @CsvSource({
            "DescribeCapacityReservations,capacityReservationSet.item.capacityReservationId",
            "DescribeClientVpnEndpoints,clientVpnEndpoint.item.clientVpnEndpointId",
            "DescribeFlowLogs,flowLogSet.item.flowLogId",
            "DescribeHosts,hostSet.item.hostId",
            "DescribeImages,imagesSet.item.imageId",
            "DescribeInternetGateways,internetGatewaySet.item.internetGatewayId",
            "DescribeIpamPools,ipamPoolSet.item.ipamPoolId",
            "DescribeLaunchTemplates,launchTemplates.item.launchTemplateId",
            "DescribeManagedPrefixLists,prefixListSet.item.prefixListId",
            "DescribeNatGateways,natGatewaySet.item.natGatewayId",
            "DescribeNetworkAcls,networkAclSet.item.networkAclId",
            "DescribeRouteTables,routeTableSet.item.routeTableId",
            "DescribeSecurityGroupRules,securityGroupRuleSet.item.securityGroupRuleId",
            "DescribeSecurityGroups,securityGroupInfo.item.groupId",
            "DescribeSnapshots,snapshotSet.item.snapshotId",
            "DescribeSpotInstanceRequests,spotInstanceRequestSet.item.spotInstanceRequestId",
            "DescribeSubnets,subnetSet.item.subnetId",
            "DescribeTransitGatewayAttachments,transitGatewayAttachments.item.transitGatewayAttachmentId",
            "DescribeTransitGatewayPeeringAttachments,transitGatewayPeeringAttachments.item.transitGatewayAttachmentId",
            "DescribeTransitGatewayRouteTables,transitGatewayRouteTables.item.transitGatewayRouteTableId",
            "DescribeTransitGatewayVpcAttachments,transitGatewayVpcAttachments.item.transitGatewayAttachmentId",
            "DescribeTransitGateways,transitGatewaySet.item.transitGatewayId",
            "DescribeVpcEndpoints,vpcEndpointSet.item.vpcEndpointId",
            "DescribeVpcPeeringConnections,vpcPeeringConnectionSet.item.vpcPeeringConnectionId",
            "DescribeVpcs,vpcSet.item.vpcId"
    })
    void aTaggedListComesInPages(String action, String ids) {
        List<String> made = make(action);
        tag(made);
        assertPages(action, ids, made, "Filter.1.Name", "tag:paged", "Filter.1.Value.1", "yes");
    }

    /** These have no tag filter, or their items no tags; the account has only what is made here. */
    @ParameterizedTest
    @CsvSource({
            "DescribeAddressesAttribute,addressSet.item.allocationId",
            "DescribeIpams,ipamSet.item.ipamId",
            "DescribeVolumesModifications,volumeModificationSet.item.volumeId"
    })
    void anUntaggedListComesInPages(String action, String ids) {
        assertPages(action, ids, make(action));
    }

    @Test
    void theScopesOfIpamsComeInPages() {
        IntStream.range(0, MADE / 2).forEach(i -> ec2(account, "CreateIpam"));
        String action = "DescribeIpamScopes";
        String ids = "ipamScopeSet.item.ipamScopeId";
        assertPages(action, ids, listed(ec2(account, action), action, ids));
    }

    /** An endpoint has one network per zone, fewer here than the smallest page holds. */
    @Test
    void theNetworksOfAClientVpnEndpointFitOnePage() {
        String vpc = vpc();
        String endpoint = ec2(account, "CreateClientVpnEndpoint", clientVpn(0)).getString(
                "CreateClientVpnEndpointResponse.clientVpnEndpointId");
        List<String> made = Stream.of("a", "b", "c").map(zone -> {
            String subnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock",
                    "10.0." + (zone.charAt(0) - 'a') + ".0/24", "AvailabilityZone", "us-east-1" + zone)
                    .getString("CreateSubnetResponse.subnet.subnetId");
            return ec2(account, "AssociateClientVpnTargetNetwork", "ClientVpnEndpointId", endpoint, "SubnetId", subnet)
                    .getString("AssociateClientVpnTargetNetworkResponse.associationId");
        }).sorted().toList();

        String action = "DescribeClientVpnTargetNetworks";
        XmlPath page = ec2(account, action, "ClientVpnEndpointId", endpoint, "MaxResults", "5");
        assertEquals(made, listed(page, action, "clientVpnTargetNetworks.item.associationId"));
        assertEquals("", token(page, action));
        assertRefused(action, "MaxResults=4&ClientVpnEndpointId=" + endpoint, "InvalidParameterValue",
                "Value (4) for parameter MaxResults is invalid.");
        assertRefused(action, "NextToken=garbage&ClientVpnEndpointId=" + endpoint, "InvalidParameterValue",
                "Value ( garbage ) for parameter NextToken is invalid. The token is invalid.");
    }

    @Test
    void theServicePrefixListsComeInPages() {
        String ids = "prefixListSet.item.prefixListId";
        List<String> all = listed(ec2(account, "DescribePrefixLists"), "DescribePrefixLists", ids);
        assertFalse(all.size() < 2, "there is more than one: " + all);

        assertEquals(all.stream().sorted().toList(), paged("DescribePrefixLists", ids, 1));
    }

    @Test
    void theInstanceTypesComeInPages() {
        String action = "DescribeInstanceTypes";
        String ids = "instanceTypeSet.item.instanceType";
        List<String> all = listed(ec2(account, action), action, ids);
        List<String> inOrder = all.stream().sorted().toList();
        assertTrue(all.size() > 105, "more than two pages: " + all.size());
        assertEquals(inOrder, paged(action, ids, 100));

        XmlPath first = ec2(account, action, "MaxResults", "5");
        assertEquals(inOrder.subList(0, 5), listed(first, action, ids));
        // AWS goes on in its largest page when the size isn't given again.
        XmlPath next = ec2(account, action, "NextToken", token(first, action));
        assertEquals(inOrder.subList(5, 105), listed(next, action, ids));
        assertFalse(token(next, action).isEmpty());
    }

    @Test
    void theVersionsOfALaunchTemplateComeInPagesNewestFirst() {
        String template = make("DescribeLaunchTemplates").getFirst();
        IntStream.rangeClosed(2, 11).forEach(version -> ec2(account, "CreateLaunchTemplateVersion",
                "LaunchTemplateId", template, "LaunchTemplateData.InstanceType", "t3.small"));
        String action = "DescribeLaunchTemplateVersions";
        String ids = "launchTemplateVersionSet.item.versionNumber";
        assertEquals(numbers(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11),
                listed(ec2(account, action, "LaunchTemplateId", template), action, ids));

        XmlPath first = ec2(account, action, "LaunchTemplateId", template, "MaxResults", "4");
        assertEquals(numbers(11, 10, 9, 8), listed(first, action, ids));
        // A version made in between is newer than the ones left.
        ec2(account, "CreateLaunchTemplateVersion", "LaunchTemplateId", template, "LaunchTemplateData.InstanceType",
                "t3.small");
        XmlPath rest = ec2(account, action, "LaunchTemplateId", template, "NextToken", token(first, action));
        assertEquals(numbers(7, 6, 5, 4, 3, 2, 1), listed(rest, action, ids));
        assertEquals("", token(rest, action));
    }

    @Test
    void theEntriesOfAPrefixListComeInPages() {
        List<String> cidrs = cidrs(16);
        List<String> params = new ArrayList<>(List.of("PrefixListName", "paged", "AddressFamily", "IPv4",
                "MaxEntries", Integer.toString(MADE)));
        for (int i = 0; i < MADE; i++) {
            params.addAll(List.of("Entry." + (i + 1) + ".Cidr", cidrs.get(i)));
        }
        String list = ec2(account, "CreateManagedPrefixList", params.toArray(String[]::new))
                .getString("CreateManagedPrefixListResponse.prefixList.prefixListId");
        assertPages("GetManagedPrefixListEntries", "entrySet.item.cidr", cidrs, "PrefixListId", list);
    }

    @Test
    void theSecurityGroupsForAVpcComeInPages() {
        String vpc = vpc();
        IntStream.range(1, MADE).forEach(i -> ec2(account, "CreateSecurityGroup", "VpcId", vpc, "GroupName",
                "paged-" + i, "GroupDescription", "paged"));
        String action = "GetSecurityGroupsForVpc";
        String ids = "securityGroupForVpcSet.item.groupId";
        // With the default group these are six.
        assertPages(action, ids, listed(ec2(account, action, "VpcId", vpc), action, ids), "VpcId", vpc);
    }

    @Test
    void theRulesAndRoutesOfAClientVpnEndpointComeInPages() {
        String subnet = ec2(account, "CreateSubnet", "VpcId", vpc(), "CidrBlock", "10.0.0.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
        String endpoint = ec2(account, "CreateClientVpnEndpoint", clientVpn(0)).getString(
                "CreateClientVpnEndpointResponse.clientVpnEndpointId");
        ec2(account, "AssociateClientVpnTargetNetwork", "ClientVpnEndpointId", endpoint, "SubnetId", subnet);
        List<String> cidrs = cidrs(24);
        for (String cidr : cidrs) {
            ec2(account, "AuthorizeClientVpnIngress", "ClientVpnEndpointId", endpoint, "TargetNetworkCidr", cidr,
                    "AuthorizeAllGroups", "true");
            ec2(account, "CreateClientVpnRoute", "ClientVpnEndpointId", endpoint, "DestinationCidrBlock", cidr,
                    "TargetVpcSubnetId", subnet);
        }
        assertPages("DescribeClientVpnAuthorizationRules", "authorizationRule.item.destinationCidr", cidrs,
                "ClientVpnEndpointId", endpoint);
        // The filter leaves out the route the association made.
        assertPages("DescribeClientVpnRoutes", "routes.item.destinationCidr", cidrs, "ClientVpnEndpointId", endpoint,
                "Filter.1.Name", "origin", "Filter.1.Value.1", "add-route");
        for (String action : List.of("DescribeClientVpnAuthorizationRules", "DescribeClientVpnRoutes")) {
            assertRefused(action, "MaxResults=4&ClientVpnEndpointId=" + endpoint, "InvalidParameterValue",
                    "Value (4) for parameter MaxResults is invalid.");
        }
    }

    @Test
    void theCidrsOfAnIpamPoolComeInPages() {
        String pool = make("DescribeIpamPools").getFirst();
        List<String> cidrs = cidrs(16);
        cidrs.forEach(cidr -> ec2(account, "ProvisionIpamPoolCidr", "IpamPoolId", pool, "Cidr", cidr));
        assertPages("GetIpamPoolCidrs", "ipamPoolCidrSet.item.cidr", cidrs, "IpamPoolId", pool);
        assertRefused("GetIpamPoolCidrs", "MaxResults=1001&IpamPoolId=" + pool, "InvalidMaxResults",
                "The number of requested max results must be between 1 and 1000.");
    }

    /** A page of these has at least a thousand items. */
    @Test
    void theAllocationsOfAnIpamPoolComeInPages() {
        String pool = make("DescribeIpamPools").getFirst();
        ec2(account, "ProvisionIpamPoolCidr", "IpamPoolId", pool, "Cidr", "10.0.0.0/16");
        List<String> made = IntStream.rangeClosed(0, 1000).mapToObj(i -> ec2(account, "AllocateIpamPoolCidr",
                        "IpamPoolId", pool, "Cidr", "10.0." + i / 16 + "." + i % 16 * 16 + "/28")
                .getString("AllocateIpamPoolCidrResponse.ipamPoolAllocation.ipamPoolAllocationId")).sorted().toList();
        String action = "GetIpamPoolAllocations";
        String ids = "ipamPoolAllocationSet.item.ipamPoolAllocationId";
        XmlPath first = ec2(account, action, "IpamPoolId", pool, "MaxResults", "1000");
        assertEquals(made.subList(0, 1000), listed(first, action, ids));
        XmlPath last = ec2(account, action, "IpamPoolId", pool, "MaxResults", "1000", "NextToken",
                token(first, action));
        assertEquals(made.subList(1000, 1001), listed(last, action, ids));
        assertEquals("", token(last, action));

        String range = "The number of requested max results must be between 1000 and 100000.";
        assertRefused(action, "MaxResults=999&IpamPoolId=" + pool, "InvalidMaxResults", range);
        assertRefused(action, "MaxResults=100001&IpamPoolId=" + pool, "InvalidMaxResults", range);
    }

    /** AWS looks the pool up before it checks the page size. */
    @ParameterizedTest
    @ValueSource(strings = {"GetIpamPoolAllocations", "GetIpamPoolCidrs"})
    void anUnknownIpamPoolIsReportedBeforeThePageSize(String action) {
        QueryRequests.request(account, "ec2", action).formParam("IpamPoolId", "ipam-pool-0123456789abcdef0")
                .formParam("MaxResults", "100001").post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidIpamPoolId.NotFound"));
    }

    /** One ASN can be associated with several CIDRs, so a page can end between two of the same ASN. */
    @Test
    void theAsnsOfAnIpamComeInPages() {
        List<String> asns = IntStream.range(0, MADE).mapToObj(i -> Integer.toString(65000 + i / 2)).toList();
        List<String> cidrs = cidrs(24);
        IntStream.range(0, MADE).forEach(i -> ec2(account, "AssociateIpamByoasn", "Asn", asns.get(i), "Cidr",
                cidrs.get(i)));
        assertPages("DescribeIpamByoasn", "byoasnSet.item.asn", asns);
        assertRefused("DescribeIpamByoasn", "MaxResults=101", "InvalidMaxResults",
                "The number of requested max results must be between 1 and 100.");
    }

    @Test
    void theConnectionsOfAnEndpointServiceComeInPages() {
        String vpc = vpc();
        String subnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.0.0.0/24")
                .getString("CreateSubnetResponse.subnet.subnetId");
        String loadBalancer = QueryRequests.request(account, "elasticloadbalancing", "CreateLoadBalancer")
                .formParams(params("Version=2015-12-01&Name=paged&Type=network&Scheme=internal&Subnets.member.1="
                        + subnet)).post("/").then().statusCode(200).extract().xmlPath()
                .getString("CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.LoadBalancerArn");
        String service = ec2(account, "CreateVpcEndpointServiceConfiguration", "NetworkLoadBalancerArn.1", loadBalancer)
                .getString("CreateVpcEndpointServiceConfigurationResponse.serviceConfiguration.serviceName");
        List<String> endpoints = six("CreateVpcEndpoint", "vpcEndpoint.vpcEndpointId", i -> new String[] {"VpcId", vpc,
                "SubnetId.1", subnet, "ServiceName", service, "VpcEndpointType", "Interface"});
        assertPages("DescribeVpcEndpointConnections", "vpcEndpointConnectionSet.item.vpcEndpointId", endpoints);
    }

    @Test
    void theEndpointServicesComeInPages() {
        String action = "DescribeVpcEndpointServices";
        String details = "serviceDetailSet.item.serviceName";
        List<String> all = listed(ec2(account, action), action, details);
        assertTrue(all.size() > 3, "more than one page: " + all);
        assertEquals(all.stream().sorted().toList(), paged(action, details, 3));
        assertEquals(all.stream().sorted().toList(), paged(action, "serviceNameSet.item", 3));
    }

    @Test
    void whatATransitGatewayRouteTableHoldsComesInPages() {
        String gateway = ec2(account, "CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String table = ec2(account, "DescribeTransitGateways", "TransitGatewayIds.1", gateway).getString(
                "DescribeTransitGatewaysResponse.transitGatewaySet.item.options.associationDefaultRouteTableId");
        List<String> attachments = attachments(gateway);
        assertPages("GetTransitGatewayRouteTableAssociations", "associations.item.transitGatewayAttachmentId",
                attachments, "TransitGatewayRouteTableId", table);
        assertPages("GetTransitGatewayRouteTablePropagations",
                "transitGatewayRouteTablePropagations.item.transitGatewayAttachmentId", attachments,
                "TransitGatewayRouteTableId", table);

        List<String> cidrs = cidrs(24);
        cidrs.forEach(cidr -> ec2(account, "CreateTransitGatewayRoute", "TransitGatewayRouteTableId", table,
                "DestinationCidrBlock", cidr, "Blackhole", "true"));
        String action = "SearchTransitGatewayRoutes";
        String[] ofTheTable = {"TransitGatewayRouteTableId", table, "Filter.1.Name", "type", "Filter.1.Value.1",
                "static"};
        assertPages(action, "routeSet.item.destinationCidrBlock", cidrs, ofTheTable);
        // The attached VPCs have the same CIDR, so a page can end between two routes to it.
        assertPages(action, "routeSet.item.transitGatewayAttachments.item.transitGatewayAttachmentId", attachments,
                "TransitGatewayRouteTableId", table, "Filter.1.Name", "type", "Filter.1.Value.1", "propagated");
        String more = action + "Response.additionalRoutesAvailable";
        assertEquals("false", ec2(account, action, ofTheTable).getString(more));
        assertEquals("true", ec2(account, action, with(ofTheTable, "MaxResults", "5")).getString(more));
        assertEquals("false", ec2(account, action, with(ofTheTable, "MaxResults", "6")).getString(more));

        for (String listing : List.of("GetTransitGatewayRouteTableAssociations",
                "GetTransitGatewayRouteTablePropagations", action)) {
            assertRefused(listing, "MaxResults=1001&Filter.1.Name=resource-type&Filter.1.Value.1=vpc"
                            + "&TransitGatewayRouteTableId=" + table, "InvalidParameterValue",
                    "Value (1001) for parameter MaxResults is invalid. ");
        }
    }

    @Test
    void theProfilesOfInstancesComeInPages() {
        String profile = "paged-" + account;
        QueryRequests.request(account, "iam", "CreateInstanceProfile").formParam("InstanceProfileName", profile)
                .post("/").then().statusCode(200);
        ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType", "t3.micro",
                "IamInstanceProfile.Name", profile, "MinCount", Integer.toString(MADE), "MaxCount",
                Integer.toString(MADE));
        String action = "DescribeIamInstanceProfileAssociations";
        String ids = "iamInstanceProfileAssociationSet.item.associationId";
        assertPages(action, ids, listed(ec2(account, action), action, ids));
    }

    /** DescribeInstanceStatus has no tag filter; the account's instances are the ones made here. */
    @Test
    void theStatusOfInstancesComesInPages() {
        String made = "RunInstancesResponse.instancesSet.item.instanceId";
        assertPages("DescribeInstanceStatus", "instanceStatusSet.item.instanceId",
                ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType", "t3.micro",
                        "MinCount", Integer.toString(MADE), "MaxCount", Integer.toString(MADE)).getList(made));
    }

    /** The answers AWS gives: Value (n), the name of the parameter and the wording differ per action. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeVpcs|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeVpcs|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 1000.",
            "DescribeSubnets|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 1000.",
            "DescribeInternetGateways|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeInternetGateways|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 1000.",
            "DescribeRouteTables|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeRouteTables|101|InvalidParameterValue|Value ( 101 ) for parameter MaxResults is invalid. "
                    + "Expecting a value smaller than or equal to 100.",
            "DescribeSecurityGroups|1001|InvalidParameterValue|Value ( 1001 ) for parameter maxResults is invalid. "
                    + "Expecting a value smaller than 1000.",
            "DescribeSecurityGroupRules|4|InvalidParameterValue|Value ( 4 ) for parameter maxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeNatGateways|1001|InvalidParameter|1 validation error detected: Value '1001' at 'maxResults' "
                    + "failed to satisfy constraint: Member must have value less than or equal to 1000",
            "DescribeLaunchTemplates|201|InvalidParameterValue|Maximum results allowed are between 1 and 200",
            "DescribeVpcPeeringConnections|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than or equal to 5.",
            "DescribeVpcPeeringConnections|1001|InvalidParameterValue|Value ( 1001 ) for parameter MaxResults is "
                    + "invalid. Expecting a value smaller than or equal to 1000.",
            "DescribeVolumesModifications|4|InvalidParameterValue|Value ( 4 ) for parameter MaxResults is invalid. "
                    + "Expecting a value greater than 5.",
            "DescribeAddressesAttribute|101|InvalidMaxResults|The specified maximum results (101) must be greater "
                    + "than 0 and less than or equal to 100.",
            "DescribeManagedPrefixLists|1000|InvalidMaxResults|The requested max results (1000) is larger than "
                    + "limit (100).",
            "DescribeTransitGatewayAttachments|1001|InvalidParameterValue|\"Value (1001) for parameter MaxResults is "
                    + "invalid. \"",
            "DescribeInstanceTypes|4|InvalidMaxResults|Value ( 4 ) for parameter maxResults is invalid. "
                    + "Expecting a value from ( 5 ) to  ( 100 ).",
            "DescribeInstanceTypes|101|InvalidMaxResults|Value ( 101 ) for parameter maxResults is invalid. "
                    + "Expecting a value from ( 5 ) to  ( 100 ).",
            "DescribeLaunchTemplateVersions|201|InvalidParameterValue|Maximum results allowed are between 1 and 200",
            "DescribeInstanceTypes|abc|InvalidParameterValue|Invalid integer value abc",
            "DescribeHosts|abc|InvalidParameterValue|Invalid integer value abc",
            "DescribeVpcs|abc|InvalidParameterValue|Invalid integer value abc"
    }, quoteCharacter = '"')
    void aPageSizeOutsideTheRangeIsRefused(String action, String size, String code, String message) {
        assertRefused(action, "MaxResults=" + size, code, message);
    }

    /** AWS documents these limits without the wording of the answer. */
    @ParameterizedTest
    @CsvSource({"DescribeInstanceStatus,4", "DescribeSnapshots,4", "DescribeNetworkAcls,4", "DescribeNetworkAcls,1001",
            "DescribeCapacityReservations,1001", "DescribeClientVpnEndpoints,4", "DescribeHosts,501",
            "DescribeSpotInstanceRequests,4", "DescribeTransitGatewayConnects,1001",
            "DescribeVpcEndpointConnections,4"})
    void aDocumentedLimitIsKept(String action, String size) {
        QueryRequests.request(account, "ec2", action).formParam("MaxResults", size).post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeIpamPools", "DescribeIpamScopes", "DescribeIpams"})
    void anIpamPageHasAtMostAThousandItems(String action) {
        assertRefused(action, "MaxResults=1001", "InvalidMaxResults",
                "The number of requested max results must be between 1 and 1000.");
    }

    @ParameterizedTest
    @CsvSource({"DescribeImages,1001", "DescribeInstanceStatus,1001", "DescribeSnapshots,1001",
            "DescribeVpcEndpoints,1001", "DescribeVpcEndpoints,1", "DescribeImages,0", "DescribeVpcEndpoints,0",
            "DescribeIamInstanceProfileAssociations,4", "DescribeIamInstanceProfileAssociations,1001",
            "DescribePrefixLists,1000", "DescribeTransitGatewayAttachments,4", "DescribeVolumesModifications,501",
            "DescribeVpcEndpointConnections,1001", "DescribeVpcEndpointServices,1", "DescribeVpcEndpointServices,1001"})
    void aPageSizeWithoutAKnownLimitIsTaken(String action, String size) {
        ec2(account, action, "MaxResults", size);
    }

    /** The refusal comes before the ID is looked up: none of these exists. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeFleets|FleetId.1=fleet-01234567-89ab-cdef-0123-456789abcdef|"
                    + "Parameter: FleetId and Parameter: MaxResults can not be specified together.",
            "DescribeInstanceStatus|InstanceId.1=i-12345678|"
                    + "The parameter instanceIdsSet cannot be used with the parameter maxResults",
            "DescribeNetworkInterfaces|NetworkInterfaceId.1=eni-0123456789abcdef0|"
                    + "The parameter NetworkInterfaceIds cannot be used with the parameter MaxResults",
            "DescribeRouteTables|RouteTableId.1=rtb-0123456789abcdef0|"
                    + "The parameter RouteTableIds cannot be used with the parameter MaxResults",
            "DescribeSecurityGroups|GroupId.1=sg-0123456789abcdef0|"
                    + "The parameter securityGroupIdSet cannot be used with the parameter maxResults",
            "DescribeSubnets|SubnetId.1=subnet-0123456789abcdef0|"
                    + "The parameter SubnetIds cannot be used with the parameter MaxResults",
            "DescribeVpcs|VpcId.1=vpc-0123456789abcdef0|"
                    + "The parameter VpcIds cannot be used with the parameter MaxResults"
    })
    void idsWithMaxResultsAreRefused(String action, String ids, String message) {
        assertRefused(action, ids + "&MaxResults=5", "InvalidParameterCombination", message);
    }

    /** AWS answers these for an ID with {@code MaxResults}. */
    @ParameterizedTest
    @CsvSource({"DescribeAddressesAttribute,addressSet.item.allocationId,AllocationId.1",
            "DescribeFlowLogs,flowLogSet.item.flowLogId,FlowLogId.1", "DescribeHosts,hostSet.item.hostId,HostId.1"})
    void anIdWithMaxResultsIsAnswered(String action, String ids, String parameter) {
        String id = make(action).getFirst();
        assertEquals(List.of(id), listed(ec2(account, action, parameter, id, "MaxResults", "5"), action, ids));
    }

    /** As those above; a full page that is the last one has no token. */
    @Test
    void aLaunchTemplateIsDescribedByItsIdWithMaxResults() {
        String id = make("DescribeLaunchTemplates").getFirst();
        XmlPath answer = ec2(account, "DescribeLaunchTemplates", "LaunchTemplateId.1", id, "MaxResults", "1");
        assertEquals(List.of(id), listed(answer, "DescribeLaunchTemplates", "launchTemplates.item.launchTemplateId"));
        assertEquals("", token(answer, "DescribeLaunchTemplates"));
    }

    /** AWS isn't known to refuse it. */
    @Test
    void aSnapshotIsDescribedByItsIdWithMaxResults() {
        String id = make("DescribeSnapshots").getFirst();
        assertEquals(List.of(id), listed(ec2(account, "DescribeSnapshots", "SnapshotId.1", id, "MaxResults", "5"),
                "DescribeSnapshots", "snapshotSet.item.snapshotId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeInternetGateways", "DescribeSecurityGroups", "DescribeSubnets", "DescribeVpcs"})
    void aTokenTheActionDidNotIssueIsRefused(String action) {
        String message = "Value ( %s ) for parameter NextToken is invalid. The token is invalid.";
        assertRefused(action, "MaxResults=5&NextToken=garbage", "InvalidParameterValue", message.formatted("garbage"));

        tag(make("DescribeNetworkAcls"));
        String other = ec2(account, "DescribeNetworkAcls", "MaxResults", "5")
                .getString("DescribeNetworkAclsResponse.nextToken");
        assertFalse(other.isEmpty());
        assertRefused(action, "MaxResults=5&NextToken=" + other, "InvalidParameterValue", message.formatted(other));
    }

    /** No connect is listed, so there is no second page either. */
    @Test
    void aTransitGatewayConnectTokenIsRefused() {
        assertRefused("DescribeTransitGatewayConnects", "NextToken=garbage", "InvalidParameterValue",
                "Value ( garbage ) for parameter NextToken is invalid. The token is invalid.");
    }

    @Test
    void aFlowLogTokenThatWasNotIssuedIsRefused() {
        assertRefused("DescribeFlowLogs", "NextToken=garbage-token", "InvalidParameter", "NextToken is not valid.");
    }

    @Test
    void aLaunchTemplateTokenThatWasNotIssuedIsRefused() {
        String message = "Invalid pagination token specified in the request.";
        assertRefused("DescribeLaunchTemplates", "MaxResults=2&NextToken=garbage", "InvalidPaginationToken", message);
        String template = make("DescribeLaunchTemplates").getFirst();
        assertRefused("DescribeLaunchTemplateVersions", "NextToken=garbage&LaunchTemplateId=" + template,
                "InvalidPaginationToken", message);
    }

    @Test
    void theEntriesOfAPrefixListAndTheGroupsForAVpcHaveTheirOwnLimits() {
        String list = make("DescribeManagedPrefixLists").getFirst();
        assertRefused("GetManagedPrefixListEntries", "MaxResults=1001&PrefixListId=" + list, "InvalidMaxResults",
                "The requested max results (1001) is larger than limit (1000).");
        String vpc = vpc();
        assertRefused("GetSecurityGroupsForVpc", "MaxResults=4&VpcId=" + vpc, "InvalidParameterValue",
                "Value ( 4 ) for parameter maxResults is invalid. Expecting a value greater than or equal to 5.");
        assertRefused("GetSecurityGroupsForVpc", "MaxResults=1001&VpcId=" + vpc, "InvalidParameterValue",
                "Value ( 1001 ) for parameter maxResults is invalid. Expecting a value less than or equal to 1000.");
    }

    /** A dry run is answered for a page size outside the range, not for one that isn't an integer. */
    @ParameterizedTest
    @ValueSource(strings = {"DescribeNatGateways", "DescribeRouteTables", "DescribeVpcs"})
    void aDryRunReadsMaxResultsFirst(String action) {
        Ec2QueryCalls.dryRun(account, action, "MaxResults=3").then().statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        Ec2QueryCalls.dryRun(account, action, "MaxResults=abc").then().statusCode(400)
                .body("Response.Errors.Error.Message", equalTo("Invalid integer value abc"));
    }

    /** What {@code action} lists under {@code ids} in pages of {@code size}. */
    private List<String> paged(String action, String ids, int size) {
        List<String> paged = new ArrayList<>();
        String token = "";
        do {
            XmlPath page = ec2(account, action, "MaxResults", Integer.toString(size), "NextToken", token);
            List<String> items = listed(page, action, ids);
            token = token(page, action);
            assertTrue(token.isEmpty() ? items.size() <= size : items.size() == size, "a page of " + items.size());
            paged.addAll(items);
        } while (!token.isEmpty());
        return paged;
    }

    private void assertPages(String action, String ids, List<String> made, String... filter) {
        List<String> inOrder = made.stream().sorted().toList();
        assertEquals(MADE, inOrder.size());

        XmlPath whole = ec2(account, action, filter);
        assertEquals(inOrder, listed(whole, action, ids).stream().sorted().toList());
        assertEquals("", token(whole, action));

        XmlPath first = ec2(account, action, with(filter, "MaxResults", "5"));
        assertEquals(inOrder.subList(0, 5), listed(first, action, ids));
        String token = token(first, action);
        assertFalse(token.isEmpty(), "a first page of 5 of 6 has a token");

        XmlPath last = ec2(account, action, with(filter, "MaxResults", "5", "NextToken", token));
        assertEquals(inOrder.subList(5, MADE), listed(last, action, ids));
        assertEquals("", token(last, action));

        XmlPath rest = ec2(account, action, with(filter, "NextToken", token));
        assertEquals(inOrder.subList(5, MADE), listed(rest, action, ids));

        XmlPath full = ec2(account, action, with(filter, "MaxResults", Integer.toString(MADE)));
        assertEquals(inOrder, listed(full, action, ids));
        assertEquals("", token(full, action));
    }

    private void assertRefused(String action, String query, String code, String message) {
        QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(code))
                .body("Response.Errors.Error.Message", equalTo(message));
    }

    private static List<String> listed(XmlPath answer, String action, String ids) {
        return answer.getList(action + "Response." + ids);
    }

    private static String token(XmlPath answer, String action) {
        return answer.getString(action + "Response.nextToken");
    }

    private static String[] with(String[] params, String... more) {
        return Stream.concat(Stream.of(params), Stream.of(more)).toArray(String[]::new);
    }

    private void tag(List<String> ids) {
        List<String> params = new ArrayList<>(List.of("Tag.1.Key", "paged", "Tag.1.Value", "yes"));
        for (int i = 0; i < ids.size(); i++) {
            params.addAll(List.of("ResourceId." + (i + 1), ids.get(i)));
        }
        ec2(account, "CreateTags", params.toArray(String[]::new));
    }

    /** Six of what {@code describe} lists. */
    private List<String> make(String describe) {
        return switch (describe) {
            case "DescribeAddressesAttribute" -> six("AllocateAddress", "allocationId",
                    i -> new String[] {"Domain", "vpc"});
            case "DescribeCapacityReservations" -> six("CreateCapacityReservation",
                    "capacityReservation.capacityReservationId", i -> new String[] {"InstanceType", "t3.micro",
                            "InstancePlatform", "Linux/UNIX", "AvailabilityZone", "us-east-1a", "InstanceCount", "1"});
            case "DescribeClientVpnEndpoints" -> six("CreateClientVpnEndpoint", "clientVpnEndpointId",
                    Ec2DescribePageIntegrationTest::clientVpn);
            case "DescribeFlowLogs" -> {
                String vpc = vpc();
                yield six("CreateFlowLogs", "flowLogIdSet.item", i -> new String[] {"ResourceType", "VPC",
                        "ResourceId.1", vpc, "TrafficType", "ALL", "LogDestinationType", "s3", "LogDestination",
                        "arn:aws:s3:::paged-flow-logs-" + i});
            }
            case "DescribeHosts" -> six("AllocateHosts", "hostIdSet.item", i -> new String[] {"InstanceType",
                    "m5.large", "AvailabilityZone", "us-east-1a", "Quantity", "1"});
            case "DescribeImages" -> {
                String instance = ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType",
                        "t3.micro", "MinCount", "1", "MaxCount", "1")
                        .getString("RunInstancesResponse.instancesSet.item.instanceId");
                yield six("CreateImage", "imageId", i -> new String[] {"InstanceId", instance, "Name", "paged-" + i});
            }
            case "DescribeInternetGateways" -> six("CreateInternetGateway", "internetGateway.internetGatewayId",
                    i -> new String[0]);
            case "DescribeIpamPools" -> {
                String scope = ec2(account, "CreateIpam").getString("CreateIpamResponse.ipam.privateDefaultScopeId");
                yield six("CreateIpamPool", "ipamPool.ipamPoolId",
                        i -> new String[] {"IpamScopeId", scope, "AddressFamily", "ipv4"});
            }
            case "DescribeIpams" -> six("CreateIpam", "ipam.ipamId", i -> new String[0]);
            case "DescribeLaunchTemplates" -> six("CreateLaunchTemplate", "launchTemplate.launchTemplateId",
                    i -> new String[] {"LaunchTemplateName", "paged-" + i, "LaunchTemplateData.InstanceType",
                            "t3.micro"});
            case "DescribeManagedPrefixLists" -> six("CreateManagedPrefixList", "prefixList.prefixListId",
                    i -> new String[] {"PrefixListName", "paged-" + i, "AddressFamily", "IPv4", "MaxEntries", "1"});
            case "DescribeNatGateways" -> {
                String subnet = ec2(account, "CreateSubnet", "VpcId", vpc(), "CidrBlock", "10.0.1.0/24")
                        .getString("CreateSubnetResponse.subnet.subnetId");
                yield six("CreateNatGateway", "natGateway.natGatewayId",
                        i -> new String[] {"SubnetId", subnet, "ConnectivityType", "private"});
            }
            case "DescribeNetworkAcls" -> inVpc("CreateNetworkAcl", "networkAcl.networkAclId", i -> new String[0]);
            case "DescribeRouteTables" -> inVpc("CreateRouteTable", "routeTable.routeTableId", i -> new String[0]);
            case "DescribeSecurityGroupRules" -> {
                String group = ec2(account, "CreateSecurityGroup", "GroupName", "paged", "GroupDescription", "paged",
                        "VpcId", vpc()).getString("CreateSecurityGroupResponse.groupId");
                yield six("AuthorizeSecurityGroupIngress", "securityGroupRuleSet.item.securityGroupRuleId",
                        i -> new String[] {"GroupId", group, "IpPermissions.1.IpProtocol", "tcp",
                                "IpPermissions.1.FromPort", "44" + i, "IpPermissions.1.ToPort", "44" + i,
                                "IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/16"});
            }
            case "DescribeSecurityGroups" -> inVpc("CreateSecurityGroup", "groupId",
                    i -> new String[] {"GroupName", "paged-" + i, "GroupDescription", "paged"});
            case "DescribeSnapshots" -> {
                String volume = volume();
                yield six("CreateSnapshot", "snapshotId", i -> new String[] {"VolumeId", volume});
            }
            case "DescribeSpotInstanceRequests" -> six("RequestSpotInstances",
                    "spotInstanceRequestSet.item.spotInstanceRequestId", i -> new String[] {"InstanceCount", "1",
                            "LaunchSpecification.ImageId", "ami-0abcdef1234567890",
                            "LaunchSpecification.InstanceType", "t2.micro"});
            case "DescribeSubnets" -> inVpc("CreateSubnet", "subnet.subnetId",
                    i -> new String[] {"CidrBlock", "10.0." + i + ".0/24"});
            case "DescribeTransitGatewayAttachments", "DescribeTransitGatewayVpcAttachments" ->
                    attachments(make("DescribeTransitGateways").getFirst());
            case "DescribeTransitGatewayPeeringAttachments" -> {
                List<String> peers = make("DescribeTransitGateways");
                String gateway = ec2(account, "CreateTransitGateway")
                        .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
                yield six("CreateTransitGatewayPeeringAttachment",
                        "transitGatewayPeeringAttachment.transitGatewayAttachmentId",
                        i -> new String[] {"TransitGatewayId", gateway, "PeerTransitGatewayId", peers.get(i),
                                "PeerAccountId", account, "PeerRegion", "us-east-1"});
            }
            case "DescribeTransitGatewayRouteTables" -> {
                String gateway = make("DescribeTransitGateways").getFirst();
                yield six("CreateTransitGatewayRouteTable", "transitGatewayRouteTable.transitGatewayRouteTableId",
                        i -> new String[] {"TransitGatewayId", gateway});
            }
            case "DescribeTransitGateways" -> six("CreateTransitGateway", "transitGateway.transitGatewayId",
                    i -> new String[0]);
            case "DescribeVolumesModifications" -> six("ModifyVolume", "volumeModification.volumeId",
                    i -> new String[] {"Size", "2", "VolumeId", volume()});
            case "DescribeVpcEndpoints" -> {
                List<String> services = List.of("sqs", "sns", "logs", "kms", "ssm", "sts");
                yield inVpc("CreateVpcEndpoint", "vpcEndpoint.vpcEndpointId", i -> new String[] {"ServiceName",
                        "com.amazonaws.us-east-1." + services.get(i), "VpcEndpointType", "Interface"});
            }
            case "DescribeVpcPeeringConnections" -> {
                List<String> peers = make("DescribeVpcs");
                String vpc = ec2(account, "CreateVpc", "CidrBlock", "10.99.0.0/16")
                        .getString("CreateVpcResponse.vpc.vpcId");
                yield six("CreateVpcPeeringConnection", "vpcPeeringConnection.vpcPeeringConnectionId",
                        i -> new String[] {"VpcId", vpc, "PeerVpcId", peers.get(i)});
            }
            case "DescribeVpcs" -> six("CreateVpc", "vpc.vpcId",
                    i -> new String[] {"CidrBlock", "10." + i + ".0.0/16"});
            default -> throw new IllegalArgumentException(describe);
        };
    }

    private List<String> attachments(String gateway) {
        return six("CreateTransitGatewayVpcAttachment", "transitGatewayVpcAttachment.transitGatewayAttachmentId", i -> {
            String vpc = vpc();
            String subnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.0.1.0/24")
                    .getString("CreateSubnetResponse.subnet.subnetId");
            return new String[] {"TransitGatewayId", gateway, "VpcId", vpc, "SubnetIds.1", subnet};
        });
    }

    /** Six networks beside each other. */
    private static List<String> cidrs(int prefixLength) {
        return IntStream.range(0, MADE).mapToObj(i -> prefixLength == 16 ? "10." + i + ".0.0/16"
                : "192.168." + i + ".0/24").toList();
    }

    private static List<String> numbers(Integer... numbers) {
        return Stream.of(numbers).map(String::valueOf).toList();
    }

    private static String[] clientVpn(int number) {
        String certificate = "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";
        return new String[] {"ClientCidrBlock", "172." + (16 + number) + ".0.0/20", "ServerCertificateArn", certificate,
                "Authentication.1.Type", "certificate-authentication",
                "Authentication.1.MutualAuthentication.ClientRootCertificateChainArn", certificate,
                "ConnectionLogOptions.Enabled", "false"};
    }

    private List<String> inVpc(String create, String id, IntFunction<String[]> params) {
        String vpc = vpc();
        return six(create, id, i -> with(params.apply(i), "VpcId", vpc));
    }

    private String volume() {
        return ec2(account, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "1", "VolumeType", "gp3")
                .getString("CreateVolumeResponse.volumeId");
    }

    private String vpc() {
        return ec2(account, "CreateVpc", "CidrBlock", "10.0.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
    }

    private List<String> six(String create, String id, IntFunction<String[]> params) {
        return IntStream.range(0, MADE)
                .mapToObj(i -> ec2(account, create, params.apply(i)).getString(create + "Response." + id)).toList();
    }
}
