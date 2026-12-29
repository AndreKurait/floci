package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The filters of the EC2 describe calls over the wire: a name the call does not take is refused, and one it takes
 * keeps what has the value and drops the rest. A filter without values keeps nothing.
 *
 * <p>Each test has an account of its own. A filter is written {@code name=value}, or {@code name} without values.
 */
@QuarkusTest
class Ec2DescribeFiltersIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(728300000000L);
    private static final String OTHER_ACCOUNT = "999999999999";
    private static final String S3_SERVICE = "com.amazonaws.us-east-1.s3";
    private static final String DYNAMODB_SERVICE = "com.amazonaws.us-east-1.dynamodb";
    private static final String IMAGE = "ami-0abcdef1234567890";
    private static final String OTHER_IMAGE = "ami-0abcdef1234567891";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @ParameterizedTest
    @CsvSource({
            "DescribeCapacityReservations, not-a-filter",
            "DescribeFlowLogs, not-a-filter",
            "DescribeHosts, not-a-filter",
            "DescribeIamInstanceProfileAssociations, association-id",
            "DescribeIamInstanceProfileAssociations, tag:env",
            "DescribeIamInstanceProfileAssociations, no-such-filter",
            "DescribeImages, not-a-filter",
            "DescribeInstanceStatus, instance-id",
            "DescribeInstanceStatus, tag:env",
            "DescribeInstanceStatus, no-such-filter",
            "DescribeInstanceTypeOfferings, current-generation",
            "DescribeInstanceTypes, family",
            "DescribeInternetGateways, not-a-filter",
            "DescribeManagedPrefixLists, not-a-filter",
            "DescribeNatGateways, not-a-filter",
            "DescribeNetworkAcls, not-a-filter",
            "DescribeNetworkInterfacePermissions, not-a-filter",
            "DescribeNetworkInterfaces, not-a-filter",
            "DescribePrefixLists, not-a-filter",
            "DescribeRouteTables, not-a-filter",
            "DescribeSecurityGroupRules, description",
            "DescribeSecurityGroups, not-a-filter",
            "DescribeSpotInstanceRequests, not-a-filter",
            "DescribeSubnets, not-a-filter",
            "DescribeTags, not-a-filter",
            "DescribeTransitGatewayAttachments, not-a-filter",
            "DescribeTransitGatewayPeeringAttachments, not-a-filter",
            "DescribeTransitGatewayRouteTables, not-a-filter",
            "DescribeTransitGatewayVpcAttachments, not-a-filter",
            "DescribeTransitGatewayVpcAttachments, association.state",
            "DescribeTransitGateways, not-a-filter",
            "DescribeVolumesModifications, not-a-filter",
            "DescribeVpcEndpoints, not-a-filter",
            "DescribeVpcPeeringConnections, not-a-filter"})
    void aFilterNameTheCallDoesNotTakeIsRefused(String action, String name) {
        assertRefused(action, name);
    }

    @Test
    void networkAclFilters() {
        String acl = create("CreateNetworkAcl", "networkAcl.networkAclId", "VpcId", vpc("10.94.0.0/16"));
        ec2(account, "CreateNetworkAclEntry", "NetworkAclId", acl, "RuleNumber", "100", "Protocol", "6",
                "RuleAction", "allow", "Egress", "false", "CidrBlock", "198.51.100.0/24",
                "PortRange.From", "8080", "PortRange.To", "8081");
        tag(acl, "Name", "edge");

        assertFilters("DescribeNetworkAcls", acl,
                List.of("entry.cidr=198.51.100.0/24", "entry.port-range.from=8080", "entry.protocol=tcp",
                        "tag:Name=edge"),
                List.of("entry.cidr=203.0.113.0/24", "entry.port-range.from=22", "entry.protocol=udp",
                        "tag:Name=core", "owner-id=" + OTHER_ACCOUNT));
    }

    @Test
    void vpcEndpointAndEndpointServiceFilters() {
        String endpoint = create("CreateVpcEndpoint", "vpcEndpoint.vpcEndpointId", "VpcId", vpc("10.95.0.0/16"),
                "ServiceName", S3_SERVICE);

        assertFilters("DescribeVpcEndpoints", endpoint, List.of("ip-address-type=ipv4"),
                List.of("ip-address-type=dualstack", "service-region=us-east-1"));
        assertFilters("DescribeVpcEndpointServices", S3_SERVICE, List.of("service-name=" + S3_SERVICE),
                List.of("service-name"));
    }

    @Test
    void vpcPeeringConnectionFilters() {
        String peering = create("CreateVpcPeeringConnection", "vpcPeeringConnection.vpcPeeringConnectionId",
                "VpcId", vpc("10.96.0.0/16"), "PeerVpcId", vpc("10.97.0.0/16"));

        assertFilters("DescribeVpcPeeringConnections", peering,
                List.of("requester-vpc-info.cidr-block=10.96.0.0/16", "accepter-vpc-info.cidr-block=10.97.0.0/16",
                        "status-message=Pending Acceptance by *"),
                List.of("requester-vpc-info.cidr-block=10.97.0.0/16", "accepter-vpc-info.cidr-block=10.96.0.0/16",
                        "status-message=Active"));
    }

    @Test
    void routeTableAndInternetGatewayFilters() {
        String vpc = vpc("10.93.0.0/16");
        String gateway = create("CreateInternetGateway", "internetGateway.internetGatewayId");
        ec2(account, "AttachInternetGateway", "InternetGatewayId", gateway, "VpcId", vpc);
        String table = create("CreateRouteTable", "routeTable.routeTableId", "VpcId", vpc);
        ec2(account, "CreateRoute", "RouteTableId", table, "DestinationCidrBlock", "198.51.100.0/24",
                "GatewayId", gateway);

        assertFilters("DescribeRouteTables", table,
                List.of("route.destination-cidr-block=198.51.100.0/24", "route.gateway-id=" + gateway,
                        "route.origin=CreateRoute"),
                List.of("route.destination-cidr-block=203.0.113.0/24", "route.gateway-id=igw-0123456789abcdef0",
                        "route.nat-gateway-id=nat-0123456789abcdef0", "owner-id=" + OTHER_ACCOUNT));
        assertFilters("DescribeInternetGateways", gateway, List.of("attachment.state=available"),
                List.of("attachment.state=attaching"));
    }

    @Test
    void subnetFilters() {
        assertFilters("DescribeSubnets", subnet(vpc("10.92.0.0/16"), "10.92.1.0/24"),
                List.of("availability-zone-id=use1-az1", "available-ip-address-count=251",
                        "map-public-ip-on-launch=false"),
                List.of("availability-zone-id=use1-az2", "available-ip-address-count=250",
                        "map-public-ip-on-launch=true", "owner-id=" + OTHER_ACCOUNT, "outpost-arn=*"));
    }

    @Test
    void networkInterfaceFilters() {
        String networkInterface = create("CreateNetworkInterface", "networkInterface.networkInterfaceId",
                "SubnetId", subnet(vpc("10.93.0.0/16"), "10.93.1.0/24"), "PrivateIpAddress", "10.93.1.10",
                "PrivateIpAddresses.1.PrivateIpAddress", "10.93.1.11");

        assertFilters("DescribeNetworkInterfaces", networkInterface,
                List.of("availability-zone=us-east-1a", "addresses.private-ip-address=10.93.1.11",
                        "source-dest-check=true"),
                List.of("availability-zone=us-east-1b", "addresses.private-ip-address=10.93.1.99",
                        "attachment.status=attached", "operator.managed=true"));
    }

    @Test
    void securityGroupFilters() {
        String vpc = vpc("10.95.0.0/16");
        String web = group(vpc, "web-tier");
        String db = group(vpc, "db-tier");
        allowIngress(web, "tcp", "4431", "10.95.0.0/16");
        allowIngress(db, "udp", "5300", "10.95.1.0/24");
        List<String> ofNone = List.of("ip-permission.to-port=9", "egress.ip-permission.from-port=4431",
                "owner-id=" + OTHER_ACCOUNT);
        List<String> ofWeb = List.of("ip-permission.from-port=4431");
        List<String> ofDb = List.of("ip-permission.protocol=udp", "ip-permission.cidr=10.95.1.0/24");

        assertFilters("DescribeSecurityGroups", web, ofWeb, ofDb);
        assertFilters("DescribeSecurityGroups", db, ofDb, ofWeb);
        assertFilters("DescribeSecurityGroups", web, List.of(), ofNone);
        assertFilters("DescribeSecurityGroups", db, List.of(), ofNone);

        assertRefused("GetSecurityGroupsForVpc", "not-a-filter", "VpcId", vpc);
        assertFilters("GetSecurityGroupsForVpc", web, List.of("primary-vpc-id=" + vpc),
                List.of("primary-vpc-id=vpc-0000000000000dead", "group-name=db-tier"), "VpcId", vpc);
        assertFilters("GetSecurityGroupsForVpc", db, List.of("primary-vpc-id=" + vpc, "group-name=db-tier"),
                List.of("primary-vpc-id=vpc-0000000000000dead"), "VpcId", vpc);
    }

    @Test
    void securityGroupRuleFilters() {
        String vpc = vpc("10.81.0.0/16");
        String sshGroup = group(vpc, "ssh");
        String httpsGroup = group(vpc, "https");
        String ssh = allowIngress(sshGroup, "tcp", "22", "10.0.0.0/8");
        String https = allowIngress(httpsGroup, "tcp", "443", "10.0.0.0/8");
        tag(ssh, "Name", "ssh-in");

        assertFilters("DescribeSecurityGroupRules", ssh,
                List.of("group-id=" + sshGroup, "security-group-rule-id=" + ssh, "tag:Name=ssh-in", "tag-key=Name"),
                List.of("group-id=" + httpsGroup, "security-group-rule-id=sgr-0000000000000000", "tag:Name=other",
                        "group-id"));
        assertFilters("DescribeSecurityGroupRules", https, List.of("group-id=" + httpsGroup),
                List.of("group-id=" + sshGroup, "tag:Name=ssh-in", "tag-key=Name"));
        // With a second filter and with an ID of the request's own.
        assertFilters("DescribeSecurityGroupRules", ssh, List.of("group-id=" + sshGroup),
                List.of("group-id=" + httpsGroup),
                "Filter.2.Name", "security-group-rule-id", "Filter.2.Value.1", ssh);
        assertFilters("DescribeSecurityGroupRules", https, List.of("group-id=" + httpsGroup),
                List.of("group-id=" + sshGroup), "SecurityGroupRuleId.1", https);
    }

    @Test
    void dhcpOptionsAndTagFilters() {
        String options = create("CreateDhcpOptions", "dhcpOptions.dhcpOptionsId", "DhcpConfiguration.1.Key",
                "domain-name", "DhcpConfiguration.1.Value.1", "filter-probe.example");
        tag(options, "Name", "probe");

        assertFilters("DescribeDhcpOptions", options, List.of("dhcp-options-id=" + options),
                List.of("dhcp-options-id"));
        assertFilters("DescribeTags", options, List.of("resource-id=" + options), List.of("resource-id"));
    }

    @Test
    void prefixListFilters() {
        String list = create("CreateManagedPrefixList", "prefixList.prefixListId",
                "PrefixListName", "filter-probe-list", "AddressFamily", "IPv4", "MaxEntries", "5",
                "Entry.1.Cidr", "203.0.113.0/24", "TagSpecification.1.ResourceType", "prefix-list",
                "TagSpecification.1.Tag.1.Key", "env", "TagSpecification.1.Tag.1.Value", "probe");

        assertFilters("DescribeManagedPrefixLists", list,
                List.of("tag:env=probe", "prefix-list-name=filter-probe-*"),
                List.of("tag:env=other", "owner-id=" + OTHER_ACCOUNT, "prefix-list-name"));
        assertFilters("DescribePrefixLists", S3_SERVICE, List.of("prefix-list-name=" + S3_SERVICE),
                List.of("prefix-list-name=com.amazonaws.us-east-1.no-such-service", "prefix-list-name"));
        assertFilters("DescribePrefixLists", DYNAMODB_SERVICE, List.of("prefix-list-name=" + DYNAMODB_SERVICE),
                List.of("prefix-list-name=" + S3_SERVICE));
    }

    @Test
    void transitGatewayFilters() {
        String gateway = create("CreateTransitGateway", "transitGateway.transitGatewayId", "Description", "host");
        String table = create("CreateTransitGatewayRouteTable", "transitGatewayRouteTable.transitGatewayRouteTableId",
                "TransitGatewayId", gateway);
        String vpc = vpc("10.98.0.0/16");
        String attachment = create("CreateTransitGatewayVpcAttachment",
                "transitGatewayVpcAttachment.transitGatewayAttachmentId", "TransitGatewayId", gateway,
                "VpcId", vpc, "SubnetIds.1", subnet(vpc, "10.98.1.0/24"));

        assertFilters("DescribeTransitGateways", gateway,
                List.of("options.default-route-table-association=enable",
                        "options.auto-accept-shared-attachments=disable"),
                List.of("options.default-route-table-association=disable",
                        "options.default-route-table-propagation=disable",
                        "options.auto-accept-shared-attachments=enable"));
        assertFilters("DescribeTransitGatewayRouteTables", table, List.of("default-association-route-table=false"),
                List.of("default-association-route-table=true", "default-propagation-route-table=true"));
        assertFilters("DescribeTransitGatewayAttachments", attachment,
                List.of("association.state=associated", "resource-owner-id=" + account),
                List.of("association.state=disassociated", "resource-owner-id=" + OTHER_ACCOUNT,
                        "association.transit-gateway-route-table-id=tgw-rtb-0000000000000000a",
                        "transit-gateway-owner-id=" + OTHER_ACCOUNT));
    }

    @Test
    void flowLogFilters() {
        String vpc = vpc("10.71.0.0/16");
        String log = create("CreateFlowLogs", "flowLogIdSet.item[0]", "ResourceType", "VPC", "ResourceId.1", vpc,
                "TrafficType", "REJECT", "LogDestinationType", "s3",
                "LogDestination", "arn:aws:s3:::flow-logs-filter-bucket");
        tag(log, "FilterProbe", "flows");

        assertFilters("DescribeFlowLogs", log,
                List.of("resource-id=" + vpc, "traffic-type=REJECT", "flow-log-id=" + log, "tag:FilterProbe=flows",
                        "tag-key=FilterProbe"),
                List.of("resource-id=vpc-0000000000000000", "traffic-type=ACCEPT",
                        "log-destination-type=cloud-watch-logs", "tag:FilterProbe=other", "resource-id"));
    }

    @Test
    void volumeModificationFilters() {
        String volume = create("CreateVolume", "volumeId", "AvailabilityZone", "us-east-1a", "Size", "8",
                "VolumeType", "gp3");
        ec2(account, "ModifyVolume", "VolumeId", volume, "Size", "16");

        assertFilters("DescribeVolumesModifications", volume,
                List.of("volume-id=" + volume, "target-size=16", "original-size=8"),
                List.of("target-size=99", "modification-state=failed", "target-volume-type=io2", "target-size"));
    }

    @Test
    void imageFilters() {
        String image = create("RegisterImage", "imageId", "Name", "filter-image", "Description", "filter test",
                "Architecture", "arm64");

        assertFilters("DescribeImages", image, List.of("description=filter test", "manifest-location=*/filter-image"),
                List.of("description=filter test-other", "manifest-location=*/filter-image-other",
                        "creation-date=1999-*", "block-device-mapping.volume-type=gp3", "kernel-id=aki-*"),
                "Owner.1", "self");
    }

    @Test
    void instanceTypeFilters() {
        assertFilters("DescribeInstanceTypes", "m8gd.large", List.of("instance-type=m8gd.large"),
                List.of("instance-type=t3.micro", "hypervisor=nitro", "bare-metal=false"));
        assertFilters("DescribeInstanceTypeOfferings", "m8gd.large", List.of("instance-type=m8gd.large"),
                List.of("instance-type=t3.micro", "location=eu-west-1"), "LocationType", "region");
        // The catalog holds no hypervisor, and a filter for it without values narrows nothing.
        assertEquals(ec2(account, "DescribeInstanceTypes").getList("**.findAll { it.name() == 'instanceType' }"),
                ec2(account, "DescribeInstanceTypes", "Filter.1.Name", "hypervisor")
                        .getList("**.findAll { it.name() == 'instanceType' }"));
    }

    @Test
    void instanceStatusAndProfileAssociationFilters() {
        String instance = create("RunInstances", "instancesSet.item[0].instanceId", "ImageId", OTHER_IMAGE,
                "InstanceType", "t3.micro", "MinCount", "1", "MaxCount", "1");
        QueryRequests.request(account, "iam", "CreateInstanceProfile")
                .formParam("InstanceProfileName", "status-filter").post("/").then().statusCode(200);
        ec2(account, "AssociateIamInstanceProfile", "InstanceId", instance, "IamInstanceProfile.Name",
                "status-filter");

        assertFilters("DescribeInstanceStatus", instance,
                List.of("instance-status.status=ok", "system-status.reachability=passed",
                        "instance-state-name=running"),
                List.of("instance-status.status=impaired", "event.code=instance-reboot",
                        "attached-ebs-status.status=ok", "instance-state-name"));
        assertFilters("DescribeIamInstanceProfileAssociations", instance,
                List.of("instance-id=" + instance, "state=associated", "state=assoc*"),
                List.of("instance-id=i-0000000000000000f", "state=associating", "state=disassociated", "state"));
    }

    @Test
    void launchTemplateVersionFilters() {
        String template = create("CreateLaunchTemplate", "launchTemplate.launchTemplateId", "LaunchTemplateName",
                "version-filter", "LaunchTemplateData.ImageId", OTHER_IMAGE, "LaunchTemplateData.InstanceType",
                "t3.micro");
        ec2(account, "CreateLaunchTemplateVersion", "LaunchTemplateId", template, "LaunchTemplateData.ImageId", IMAGE,
                "LaunchTemplateData.InstanceType", "m5.large");
        List<String> ofBoth = List.of("image-id=" + OTHER_IMAGE + "," + IMAGE);
        List<String> ofFirst = List.of("image-id=" + OTHER_IMAGE, "is-default-version=true");
        List<String> ofSecond = List.of("image-id=" + IMAGE, "instance-type=m5.*", "is-default-version=false");
        List<String> ofNone = List.of("http-protocol-ipv4=enabled", "license-configuration-arn=*",
                "kernel-id=aki-0123456789abcdef0", "image-id");

        for (String name : List.of("launch-template-id", "tag:env", "no-such-filter")) {
            assertRefused("DescribeLaunchTemplateVersions", name, "LaunchTemplateId", template);
        }
        assertVersions(template, "1", ofFirst, ofSecond);
        assertVersions(template, "2", ofSecond, ofFirst);
        assertVersions(template, "1", ofBoth, ofNone);
        assertVersions(template, "2", ofBoth, ofNone);
    }

    private void assertVersions(String template, String version, List<String> keeping, List<String> dropping) {
        assertFilters("DescribeLaunchTemplateVersions", "<versionNumber>" + version + "</versionNumber>", keeping,
                dropping, "LaunchTemplateId", template);
    }

    @Test
    void spotInstanceRequestFilters() {
        String request = create("RequestSpotInstances", "spotInstanceRequestSet.item[0].spotInstanceRequestId",
                "SpotPrice", "0.05", "InstanceCount", "1", "Type", "one-time", "LaunchSpecification.ImageId", IMAGE,
                "LaunchSpecification.InstanceType", "t2.micro");
        String instance = ec2(account, "DescribeSpotInstanceRequests")
                .getString("DescribeSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].instanceId");
        tag(request, "FilterProbe", "spot");

        assertFilters("DescribeSpotInstanceRequests", request,
                List.of("spot-price=0.05", "launch.instance-type=t2.micro", "instance-id=" + instance,
                        "tag:FilterProbe=spot"),
                List.of("spot-price=9.99", "launch.instance-type=m5.24xlarge", "tag:FilterProbe=other", "state",
                        "fault-code=*"));
    }

    @Test
    void capacityReservationFilters() {
        String reservation = create("CreateCapacityReservation", "capacityReservation.capacityReservationId",
                "InstanceType", "t3.micro", "InstancePlatform", "Linux/UNIX", "AvailabilityZone", "us-east-1a",
                "InstanceCount", "1", "TagSpecification.1.ResourceType", "capacity-reservation",
                "TagSpecification.1.Tag.1.Key", "FilterProbe", "TagSpecification.1.Tag.1.Value", "reservation");

        assertFilters("DescribeCapacityReservations", reservation,
                List.of("instance-type=t3.micro", "instance-match-criteria=open", "tag:FilterProbe=reservation"),
                List.of("instance-type=c5.large", "instance-match-criteria=targeted", "owner-id=" + OTHER_ACCOUNT,
                        "tag:FilterProbe=other", "state", "outpost-arn=*"));
    }

    @Test
    void hostFilters() {
        String host = create("AllocateHosts", "hostIdSet.item", "AvailabilityZone", "us-east-1a",
                "InstanceType", "m5.large", "Quantity", "1", "TagSpecification.1.ResourceType", "dedicated-host",
                "TagSpecification.1.Tag.1.Key", "FilterProbe", "TagSpecification.1.Tag.1.Value", "host");

        assertFilters("DescribeHosts", host,
                List.of("availability-zone=us-east-1a", "instance-type=m5.large", "tag:FilterProbe=host"),
                List.of("availability-zone=us-east-1b", "instance-type=c5.large", "tag:FilterProbe=other", "state",
                        "client-token=*"));
    }

    private void assertRefused(String action, String name, String... params) {
        QueryRequests.request(account, "ec2", action, params)
                .formParam("Filter.1.Name", name).formParam("Filter.1.Value.1", "anything")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", containsString(name));
    }

    /** Asserts that each filter of {@code keeping} leaves {@code found} in the answer and none of {@code dropping}. */
    private void assertFilters(String action, String found, List<String> keeping, List<String> dropping,
                               String... params) {
        List<String> asked = new ArrayList<>(keeping);
        asked.addAll(dropping);
        assertEquals(keeping, asked.stream().filter(filter -> answer(action, filter, params).contains(found)).toList(),
                action);
    }

    private String answer(String action, String filter, String... params) {
        String[] parts = filter.split("=", 2);
        List<String> all = new ArrayList<>(List.of(params));
        all.addAll(List.of("Filter.1.Name", parts[0]));
        if (parts.length == 2) {
            String[] values = parts[1].split(",");
            for (int i = 0; i < values.length; i++) {
                all.addAll(List.of("Filter.1.Value." + (i + 1), values[i]));
            }
        }
        return QueryRequests.request(account, "ec2", action, all.toArray(String[]::new)).post("/")
                .then().statusCode(200).extract().asString();
    }

    private String create(String action, String path, String... params) {
        return ec2(account, action, params).getString(action + "Response." + path);
    }

    private String vpc(String cidr) {
        return create("CreateVpc", "vpc.vpcId", "CidrBlock", cidr);
    }

    private String subnet(String vpc, String cidr) {
        return create("CreateSubnet", "subnet.subnetId", "VpcId", vpc, "CidrBlock", cidr,
                "AvailabilityZone", "us-east-1a");
    }

    private String group(String vpc, String name) {
        return create("CreateSecurityGroup", "groupId", "GroupName", name, "GroupDescription", name, "VpcId", vpc);
    }

    private String allowIngress(String group, String protocol, String port, String cidr) {
        return create("AuthorizeSecurityGroupIngress", "securityGroupRuleSet.item.securityGroupRuleId",
                "GroupId", group, "IpPermissions.1.IpProtocol", protocol, "IpPermissions.1.FromPort", port,
                "IpPermissions.1.ToPort", port, "IpPermissions.1.IpRanges.1.CidrIp", cidr);
    }

    private void tag(String resource, String key, String value) {
        ec2(account, "CreateTags", "ResourceId.1", resource, "Tag.1.Key", key, "Tag.1.Value", value);
    }
}
