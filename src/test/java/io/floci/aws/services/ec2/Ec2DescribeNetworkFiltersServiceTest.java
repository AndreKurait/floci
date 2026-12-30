package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.DhcpConfiguration;
import io.floci.aws.services.ec2.model.DhcpOptions;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.Ipv6Range;
import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclAssociation;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfacePermission;
import io.floci.aws.services.ec2.model.PrefixList;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.PrefixListId;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayOptions;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.testing.Ec2Ipv6Fixtures;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2FilteredCall.filters;
import static io.floci.aws.services.ec2.Ec2FilteredCall.within;
import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.attachNewVpc;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The filters of the describe calls for networks whose names the service accepts, each answered from what the resource
 * stores or, where Floci has only one possible value, from that value: a filter that does not match a resource must
 * leave it out, not return every one. The names are those of the Filter.N list on the page of each call in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_Operations.html">EC2 API reference</a>.
 *
 * <p>The account's default VPC shares the region, so many lookups are scoped with a filter to what the test made, which
 * also joins two filters.
 */
class Ec2DescribeNetworkFiltersServiceTest {

    private static final String REGION = "us-east-1";
    private static final String IMAGE = "ami-1234567890abcdef0";
    private static final String NO_SUCH_ACCOUNT = "999999999999";

    private final Ec2Service service = mockModeService();

    private String vpc(String cidr) {
        return service.createVpc(REGION, cidr, false).getVpcId();
    }

    private String subnet(String vpcId, String cidr, String zone) {
        return service.createSubnet(REGION, vpcId, cidr, zone).getSubnetId();
    }

    private String runInstance(String subnetId) {
        String instanceId = service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), subnetId, null,
                List.of(), null, null).getInstances().getFirst().getInstanceId();
        service.describeInstances(REGION, List.of(instanceId), Map.of());
        return instanceId;
    }

    private void tagName(String resourceId, String name) {
        service.createTags(REGION, List.of(resourceId), List.of(new Tag("Name", name)));
    }

    private static IpPermission rule(String protocol, Integer fromPort, Integer toPort) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol(protocol);
        permission.setFromPort(fromPort);
        permission.setToPort(toPort);
        return permission;
    }

    private static IpPermission cidrRule(String protocol, Integer fromPort, Integer toPort, String cidr) {
        IpPermission permission = rule(protocol, fromPort, toPort);
        permission.setIpRanges(List.of(new IpRange(cidr)));
        return permission;
    }

    @Nested
    class Addresses extends Ec2FilterContract {

        // One address on a standalone interface, tagged and in the Region's network border group, one on an instance
        // and one that is not associated.
        private NetworkInterface iface;
        private Address bound;
        private Address held;
        private Address loose;
        private String instanceId;

        private final Ec2FilteredCall<Address> addresses = call(withTag(Ec2Service.DESCRIBE_ADDRESSES_FILTER_NAMES),
                filters -> service.describeAddresses(REGION, List.of(), filters), Address::getAllocationId);

        @BeforeEach
        void createAddresses() {
            String subnetId = subnet(vpc("10.90.0.0/16"), "10.90.1.0/24", "us-east-1a");
            iface = service.createNetworkInterface(REGION, subnetId, "address interface", "10.90.1.10",
                    List.of(), List.of(), List.of());
            bound = service.associateAddress(REGION, service.allocateAddress(REGION, null, REGION).getAllocationId(),
                    null, iface.getNetworkInterfaceId(), null);
            tagName(bound.getAllocationId(), "bound");
            instanceId = runInstance(subnetId);
            held = service.associateAddress(REGION, service.allocateAddress(REGION).getAllocationId(), instanceId);
            loose = service.allocateAddress(REGION);
        }

        @Test
        void eachFilterFindsTheAddressesThatHaveTheValue() {
            List<Address> all = List.of(bound, held, loose);

            addresses.filter("allocation-id").finds(bound, bound.getAllocationId())
                    .findsNothing("eipalloc-0123456789abcdef0");
            addresses.filter("public-ip").finds(loose, loose.getPublicIp()).findsNothing("198.51.100.1");
            addresses.filter("association-id").finds(bound, bound.getAssociationId())
                    .findsNothing("eipassoc-0123456789abcdef0");
            addresses.filter("instance-id").finds(held, instanceId).findsNothing("i-0123456789abcdef0");
            addresses.filter("network-interface-id").finds(bound, iface.getNetworkInterfaceId())
                    .findsNothing("eni-0123456789abcdef0");
            addresses.filter("private-ip-address").finds(bound, "10.90.1.10").findsNothing("10.90.1.99");
            // Only the interface the test made is one of an owner, the instance's own is not.
            addresses.filter("network-interface-owner-id").finds(bound, iface.getOwnerId())
                    .findsNothing(NO_SUCH_ACCOUNT);
            addresses.filter("network-border-group").finds(all, REGION).findsNothing("us-east-1-wl1");
            addresses.filter("domain").finds(all, "vpc").findsNothing("standard");
            addresses.filter("tag:Name").finds(bound, "bound").findsNothing("other");
            addresses.filter("tag-key").finds(bound, "Name").findsNothing("Owner");
            addresses.filter("tag-value").finds(bound, "bound");
        }
    }

    @Nested
    class FlowLogs extends Ec2FilterContract {

        private final FlowLogService flowLogs = new FlowLogService(service, mock(FlowLogBucketAccess.class),
                new InMemoryStorage<>());

        private FlowLog vpcLog;
        private FlowLog subnetLog;

        private final Ec2FilteredCall<FlowLog> logs = call(withTag(FlowLogService.DESCRIBE_FLOW_LOGS_FILTER_NAMES),
                filters -> flowLogs.describeFlowLogs(REGION, List.of(), filters), FlowLog::getFlowLogId);

        @BeforeEach
        void createFlowLogs() {
            vpcLog = flowLogs.createFlowLog(REGION, "vpc-0aaa", "VPC", "ALL", "s3", "arn:aws:s3:::flow-bucket", null,
                    null, null, 600);
            subnetLog = flowLogs.createFlowLog(REGION, "subnet-0bbb", "Subnet", "REJECT", "cloud-watch-logs",
                    "arn:aws:logs:us-east-1:000000000000:log-group:flows-b", null,
                    "arn:aws:iam::000000000000:role/flow-logs-role", null, 600);
            tagName(vpcLog.getFlowLogId(), "vpc-log");
        }

        @Test
        void eachFilterFindsTheFlowLogsThatHaveTheValue() {
            logs.filter("traffic-type").finds(vpcLog, "ALL").finds(subnetLog, "REJECT");
            logs.filter("resource-id").finds(vpcLog, "vpc-0aaa").finds(subnetLog, "subnet-*");
            logs.filter("log-destination-type").finds(vpcLog, "s3").finds(subnetLog, "cloud-watch-logs");
            logs.filter("log-group-name").finds(subnetLog, "flows-b", "*");
            logs.filter("flow-log-id").finds(vpcLog, vpcLog.getFlowLogId());
            logs.filter("deliver-log-status").finds(List.of(vpcLog, subnetLog), "SUCCESS").findsNothing("FAILED");
            logs.filter("tag-key").finds(vpcLog, "Name");
            logs.filter("tag:Name").finds(vpcLog, "vpc-log").findsNothing("other");
        }

        @Test
        void filtersAreJoinedWithAndAndNarrowTheRequestedIds() {
            logs.assertFinds(List.of(), "traffic-type=ALL", "resource-id=subnet-0bbb");
            assertEquals(List.of(subnetLog), flowLogs.describeFlowLogs(REGION,
                    List.of(vpcLog.getFlowLogId(), subnetLog.getFlowLogId()), filters("traffic-type=REJECT")));
            assertEquals(List.of(), flowLogs.describeFlowLogs(REGION, List.of(vpcLog.getFlowLogId()),
                    filters("traffic-type=REJECT")));
        }
    }

    @Nested
    class Gateways extends Ec2FilterContract {

        private InternetGateway attached;
        private InternetGateway detached;
        private String attachedVpc;
        private NatGateway privateGateway;
        private NatGateway otherGateway;
        private String natVpc;
        private String natSubnet;

        // Scoped to the two gateways of the test: the default VPC has a gateway of its own.
        private final Ec2FilteredCall<InternetGateway> internetGateways = call(
                withTag(Ec2Service.DESCRIBE_INTERNET_GATEWAYS_FILTER_NAMES),
                filters -> service.describeInternetGateways(REGION, List.of(), within(filters, "internet-gateway-id",
                        attached.getInternetGatewayId(), detached.getInternetGatewayId())),
                InternetGateway::getInternetGatewayId);
        private final Ec2FilteredCall<NatGateway> natGateways = call(
                withTag(Ec2Service.DESCRIBE_NAT_GATEWAYS_FILTER_NAMES),
                filters -> service.describeNatGateways(REGION, List.of(), filters), NatGateway::getNatGatewayId);

        @BeforeEach
        void createGateways() {
            attachedVpc = vpc("10.65.0.0/16");
            attached = service.createInternetGateway(REGION);
            service.attachInternetGateway(REGION, attached.getInternetGatewayId(), attachedVpc);
            detached = service.createInternetGateway(REGION);

            natVpc = vpc("10.66.0.0/16");
            natSubnet = subnet(natVpc, "10.66.1.0/24", "us-east-1a");
            privateGateway = service.createNatGateway(REGION, natSubnet, null, "private", List.of());
            otherGateway = service.createNatGateway(REGION, subnet(natVpc, "10.66.2.0/24", "us-east-1b"), null,
                    "private", List.of());
        }

        @Test
        void eachFilterFindsTheGatewaysThatHaveTheValue() {
            List<NatGateway> both = List.of(privateGateway, otherGateway);

            internetGateways.filter("attachment.state").finds(attached, "available").findsNothing("attaching");
            internetGateways.filter("attachment.vpc-id").finds(attached, attachedVpc)
                    .findsNothing("vpc-0123456789abcdef0");
            internetGateways.filter("owner-id").finds(List.of(attached, detached), attached.getOwnerId())
                    .findsNothing(NO_SUCH_ACCOUNT);

            natGateways.filter("state").finds(both, "available").findsNothing("failed");
            natGateways.filter("subnet-id").finds(privateGateway, natSubnet);
            natGateways.filter("nat-gateway-id").finds(otherGateway, otherGateway.getNatGatewayId());
            natGateways.filter("vpc-id").finds(both, natVpc).findsNothing("vpc-0123456789abcdef0");
            natGateways.filter("connectivity-type").finds(both, "private").findsNothing("public");
        }
    }

    @Nested
    class NetworkAcls extends Ec2FilterContract {

        // The VPC's default ACL, a custom ACL with entries of its own and one with none.
        private String vpcId;
        private String subnetId;
        private NetworkAcl defaultAcl;
        private NetworkAcl web;
        private NetworkAcl bare;
        private String webAssociationId;

        private final Ec2FilteredCall<NetworkAcl> acls = call(
                withTag(Ec2Service.DESCRIBE_NETWORK_ACLS_FILTER_NAMES),
                filters -> service.describeNetworkAcls(REGION, List.of(), within(filters, "vpc-id", vpcId)),
                NetworkAcl::getNetworkAclId);

        @BeforeEach
        void createAcls() {
            vpcId = vpc("10.70.0.0/16");
            subnetId = subnet(vpcId, "10.70.1.0/24", "us-east-1a");
            defaultAcl = service.describeNetworkAcls(REGION, List.of(), filters("vpc-id=" + vpcId, "default=true"))
                    .getFirst();
            web = service.createNetworkAcl(REGION, vpcId);
            bare = service.createNetworkAcl(REGION, vpcId);
            service.createNetworkAclEntry(REGION, web.getNetworkAclId(), 100, "6", "allow", false, "10.71.0.0/16",
                    null, null, null, 80, 443, false);
            service.createNetworkAclEntry(REGION, web.getNetworkAclId(), 110, "1", "deny", true, "192.168.0.0/16",
                    null, 8, 0, null, null, false);
            service.createNetworkAclEntry(REGION, web.getNetworkAclId(), 120, "17", "allow", false, null,
                    "2001:db8::/32", null, null, 53, 53, false);
            String defaultAssociationId = defaultAcl.getAssociations().stream()
                    .filter(association -> subnetId.equals(association.getSubnetId()))
                    .map(NetworkAclAssociation::getNetworkAclAssociationId).findFirst().orElseThrow();
            webAssociationId = service.replaceNetworkAclAssociation(REGION, defaultAssociationId,
                    web.getNetworkAclId()).getNetworkAclAssociationId();
            tagName(web.getNetworkAclId(), "web");
        }

        @Test
        void eachFilterFindsTheAclsThatHaveTheValue() {
            List<NetworkAcl> all = List.of(defaultAcl, web, bare);

            acls.filter("default").finds(defaultAcl, "true").finds(List.of(web, bare), "false");
            acls.filter("association.subnet-id").finds(web, subnetId).findsNothing("subnet-0123456789abcdef0");
            acls.filter("association.association-id").finds(web, webAssociationId)
                    .findsNothing("aclassoc-0123456789abcdef0");
            acls.filter("association.network-acl-association-id").finds(web, webAssociationId);
            acls.filter("association.network-acl-id").finds(web, web.getNetworkAclId())
                    .findsNothing(bare.getNetworkAclId());
            acls.filter("owner-id").finds(all, web.getOwnerId()).findsNothing(NO_SUCH_ACCOUNT);
            acls.filter("tag:Name").finds(web, "web").findsNothing("other");
            acls.filter("tag-key").finds(web, "Name").findsNothing("Owner");
            acls.filter("tag-value").finds(web, "web");
        }

        @Test
        void anEntryFilterFindsTheAclsWithAnEntryThatHasTheValue() {
            List<NetworkAcl> all = List.of(defaultAcl, web, bare);
            List<NetworkAcl> defaultAndWeb = List.of(defaultAcl, web);

            acls.filter("entry.cidr").finds(web, "10.71.0.0/16", "192.168.0.0/16").finds(all, "0.0.0.0/0")
                    .findsNothing("10.99.0.0/16");
            acls.filter("entry.ipv6-cidr").finds(web, "2001:db8::/32").findsNothing("2001:db8:1::/48");
            acls.filter("entry.port-range.from").finds(web, "80", "53").findsNothing("22");
            acls.filter("entry.port-range.to").finds(web, "443").findsNothing("22");
            acls.filter("entry.icmp.type").finds(web, "8").findsNothing("3");
            acls.filter("entry.icmp.code").finds(web, "0").findsNothing("4");
            // By the name or the number of the protocol.
            acls.filter("entry.protocol").finds(web, "tcp", "6", "icmp", "1", "udp", "17").finds(all, "-1")
                    .findsNothing("icmpv6", "47");
            acls.filter("entry.rule-action").finds(defaultAndWeb, "allow").finds(all, "deny");
            acls.filter("entry.egress").finds(all, "true");
            acls.filter("entry.rule-number").finds(defaultAndWeb, "100").finds(web, "110").finds(all, "32767")
                    .findsNothing("200");
        }
    }

    @Nested
    class NetworkInterfaces extends Ec2FilterContract {

        // Four interfaces of one VPC the filters tell apart: a bare one in zone a, one in zone b with a secondary
        // address, a security group, a tag and two Elastic IPs, and the two an instance in zone c has.
        private String vpcId;
        private NetworkInterface plain;
        private NetworkInterface rich;
        private NetworkInterface primary;
        private NetworkInterface attached;
        private Address primaryAddress;
        private Address secondaryAddress;
        private String primaryAssociationId;
        private String instanceId;

        private final Ec2FilteredCall<NetworkInterface> interfaces = call(
                withTag(Ec2Service.DESCRIBE_NETWORK_INTERFACES_FILTER_NAMES),
                filters -> service.describeNetworkInterfaces(REGION, List.of(), within(filters, "vpc-id", vpcId), 0,
                        null).networkInterfaces(),
                NetworkInterface::getNetworkInterfaceId, "group-name", "attachment.nothing", "ipv6-addresses");

        @BeforeEach
        void createInterfaces() {
            vpcId = vpc("10.70.0.0/16");
            String zoneC = subnet(vpcId, "10.70.3.0/24", "us-east-1c");
            String groupId = service.createSecurityGroup(REGION, "ni-web", "web tier", vpcId).getGroupId();

            plain = service.createNetworkInterface(REGION, subnet(vpcId, "10.70.1.0/24", "us-east-1a"),
                    "plain interface", "10.70.1.10", List.of(), List.of(), List.of());
            rich = service.createNetworkInterface(REGION, subnet(vpcId, "10.70.2.0/24", "us-east-1b"),
                    "rich interface", "10.70.2.20", List.of("10.70.2.21"), List.of(groupId),
                    List.of(new Tag("Name", "rich")));
            primaryAddress = service.allocateAddress(REGION);
            secondaryAddress = service.allocateAddress(REGION);
            primaryAssociationId = service.associateAddress(REGION, primaryAddress.getAllocationId(), null,
                    rich.getNetworkInterfaceId(), null).getAssociationId();
            service.associateAddress(REGION, secondaryAddress.getAllocationId(), null, rich.getNetworkInterfaceId(),
                    "10.70.2.21");

            instanceId = runInstance(zoneC);
            String attachedId = service.createNetworkInterface(REGION, zoneC, "attached interface", null,
                    List.of(), List.of(), List.of()).getNetworkInterfaceId();
            service.attachNetworkInterface(REGION, attachedId, instanceId, 1);
            attached = service.describeNetworkInterfaces(REGION, List.of(attachedId), Map.of())
                    .networkInterfaces().getFirst();
            primary = service.describeNetworkInterfaces(REGION, List.of(), Map.of("attachment.instance-id",
                            List.of(instanceId), "attachment.device-index", List.of("0")))
                    .networkInterfaces().getFirst();
        }

        @Test
        void eachFilterFindsTheInterfacesThatHaveTheValue() {
            List<NetworkInterface> held = List.of(primary, attached);

            interfaces.filter("availability-zone").finds(plain, "us-east-1a").finds(rich, "us-east-1b")
                    .finds(held, "us-east-1c").findsNothing("us-east-1d");
            interfaces.filter("availability-zone-id").finds(plain, "use1-az1").finds(rich, "use1-az2")
                    .finds(held, "use1-az3");
            interfaces.filter("addresses.private-ip-address").finds(rich, "10.70.2.21", "10.70.2.20")
                    .finds(plain, "10.70.1.10").findsNothing("10.70.9.9");
            interfaces.filter("private-ip-address").finds(rich, "10.70.2.21");
            interfaces.filter("addresses.primary").finds(rich, "false")
                    .finds(List.of(plain, rich, primary, attached), "true");
            // No interface is managed by an operator.
            interfaces.filter("operator.managed").findsNothing("true", "false");
            interfaces.filter("operator.principal").findsNothing("*");
            interfaces.filter("requester-id").findsNothing("*");
        }

        @Test
        void anAssociationFilterLooksAtThePrimaryAddressAndAnAddressesOneAtEveryAddress() {
            interfaces.filter("association.allocation-id").finds(rich, primaryAddress.getAllocationId())
                    .findsNothing(secondaryAddress.getAllocationId(), "eipalloc-00000000000000000");
            interfaces.filter("association.association-id").finds(rich, primaryAssociationId);
            interfaces.filter("association.public-ip").finds(rich, primaryAddress.getPublicIp())
                    .findsNothing(secondaryAddress.getPublicIp());
            interfaces.filter("addresses.association.public-ip")
                    .finds(rich, primaryAddress.getPublicIp(), secondaryAddress.getPublicIp())
                    .findsNothing("198.51.100.1");
            interfaces.filter("addresses.association.owner-id").finds(rich, rich.getOwnerId())
                    .findsNothing(NO_SUCH_ACCOUNT);
        }

        @Test
        void anAttachmentFilterFindsOnlyTheInterfacesAnInstanceHolds() {
            String attachTime = attached.getAttachment().getAttachTime();

            interfaces.filter("attachment.attachment-id").finds(attached, attached.getAttachment().getAttachmentId())
                    .findsNothing("eni-attach-00000000000000000");
            interfaces.filter("attachment.device-index").finds(attached, "1").finds(primary, "0");
            interfaces.filter("attachment.status").finds(List.of(primary, attached), "attached")
                    .findsNothing("detached");
            interfaces.filter("attachment.instance-id").finds(List.of(primary, attached), instanceId);
            interfaces.filter("attachment.delete-on-termination").finds(attached, "false").finds(primary, "true");
            interfaces.filter("attachment.attach-time").findsNothing("1999-01-01T00:00:00.000Z");
            assertTrue(interfaces.found("attachment.attach-time", attachTime)
                    .contains(attached.getNetworkInterfaceId()));
            assertFalse(interfaces.found("attachment.attach-time", attachTime)
                    .contains(plain.getNetworkInterfaceId()));
        }

        @Test
        void sourceDestCheckFilterSeparatesTheInterfacesThatTurnedTheCheckOff() {
            service.modifyNetworkInterfaceAttribute(REGION, rich.getNetworkInterfaceId(),
                    new Ec2Service.NetworkInterfaceAttributeChange(List.of(), null, false, null, null), false);

            interfaces.filter("source-dest-check").finds(rich, "false")
                    .finds(List.of(plain, primary, attached), "true");
        }
    }

    @Nested
    class PrefixLists extends Ec2FilterContract {

        private static final String OFFICE = "office-ranges";
        private static final String S3_LIST = "com.amazonaws.us-east-1.s3";
        private static final String DYNAMODB_LIST = "com.amazonaws.us-east-1.dynamodb";

        private ManagedPrefixList office;

        private final Ec2FilteredCall<String> managed = call(
                withTag(Ec2Service.DESCRIBE_MANAGED_PREFIX_LISTS_FILTER_NAMES),
                filters -> service.describeManagedPrefixLists(REGION, List.of(), filters).stream()
                        .map(ManagedPrefixList::getPrefixListName).toList(), Function.identity());
        private final Ec2FilteredCall<String> legacy = call(Ec2Service.DESCRIBE_PREFIX_LISTS_FILTER_NAMES,
                filters -> service.describePrefixLists(REGION, List.of(), filters).stream()
                        .map(PrefixList::getPrefixListName).toList(), Function.identity(), "owner-id");

        @BeforeEach
        void createOffice() {
            office = service.createManagedPrefixList(REGION, OFFICE, "IPv4", 5,
                    List.of(new PrefixListEntry("203.0.113.0/24", "office")), List.of(new Tag("Name", "office")));
        }

        @Test
        void eachFilterFindsTheListsThatHaveTheValue() {
            managed.filter("prefix-list-name").finds(OFFICE, OFFICE).finds(S3_LIST, "com.amazonaws.*.s3");
            managed.filter("prefix-list-id").finds(OFFICE, office.getPrefixListId());
            managed.filter("owner-id").finds(OFFICE, office.getOwnerId()).findsNothing(NO_SUCH_ACCOUNT);
            managed.filter("tag:Name").finds(OFFICE, "office").findsNothing("other");
            managed.filter("tag-key").finds(OFFICE, "Name");
            managed.filter("tag-value").finds(OFFICE, "office");

            legacy.filter("prefix-list-name").finds(S3_LIST, S3_LIST, "com.amazonaws.*.s3");
            legacy.assertFinds(List.of(S3_LIST, DYNAMODB_LIST), "prefix-list-name=" + S3_LIST,
                    "prefix-list-name=" + DYNAMODB_LIST);
            legacy.filter("prefix-list-id").finds(S3_LIST, "pl-63a5400a").findsNothing("pl-00000000");
        }
    }

    @Nested
    class RouteTables extends Ec2FilterContract {

        private static final String PEERING_ID = "pcx-0123456789abcdef0";
        private static final String EGRESS_ONLY_GATEWAY_ID = "eigw-0123456789abcdef0";

        // The VPC's main table and two more the filters below tell apart.
        private String vpcId;
        private RouteTable main;
        private RouteTable viaGateway;
        private RouteTable viaOthers;
        private String gatewayId;
        private String natGatewayId;

        private final Ec2FilteredCall<RouteTable> tables = call(
                withTag(Ec2Service.DESCRIBE_ROUTE_TABLES_FILTER_NAMES),
                filters -> service.describeRouteTables(REGION, List.of(), within(filters, "vpc-id", vpcId)),
                RouteTable::getRouteTableId);

        @BeforeEach
        void createTables() {
            vpcId = vpc("10.60.0.0/16");
            main = service.describeRouteTables(REGION, List.of(), filters("vpc-id=" + vpcId)).getFirst();
            gatewayId = service.createInternetGateway(REGION).getInternetGatewayId();
            service.attachInternetGateway(REGION, gatewayId, vpcId);
            natGatewayId = service.createNatGateway(REGION, subnet(vpcId, "10.60.1.0/24", "us-east-1a"), null,
                    "private", List.of()).getNatGatewayId();
            viaGateway = service.createRouteTable(REGION, vpcId);
            viaOthers = service.createRouteTable(REGION, vpcId);
            route(viaGateway, "10.61.0.0/16", gatewayId, null, null, null);
            route(viaOthers, "10.62.0.0/16", null, natGatewayId, null, null);
            route(viaOthers, "10.63.0.0/16", null, null, null, PEERING_ID);
            route(viaOthers, "10.64.0.0/16", null, null, EGRESS_ONLY_GATEWAY_ID, null);
        }

        private void route(RouteTable table, String cidr, String gateway, String natGateway, String egressOnlyGateway,
                           String peering) {
            service.createRoute(REGION, table.getRouteTableId(), cidr, null, null, gateway, natGateway,
                    egressOnlyGateway, peering);
        }

        @Test
        void eachFilterFindsTheTablesThatHaveTheValue() {
            List<RouteTable> all = List.of(main, viaGateway, viaOthers);

            tables.filter("route.destination-cidr-block").finds(viaGateway, "10.61.0.0/16")
                    .finds(viaOthers, "10.62.0.0/16").finds(all, "10.60.0.0/16").findsNothing("10.99.0.0/16");
            tables.filter("route.gateway-id").finds(viaGateway, gatewayId).finds(all, "local")
                    .findsNothing("igw-0123456789abcdef0");
            tables.filter("route.nat-gateway-id").finds(viaOthers, natGatewayId)
                    .findsNothing("nat-0123456789abcdef0");
            tables.filter("route.vpc-peering-connection-id").finds(viaOthers, PEERING_ID)
                    .findsNothing("pcx-0fedcba9876543210");
            tables.filter("route.egress-only-internet-gateway-id").finds(viaOthers, EGRESS_ONLY_GATEWAY_ID)
                    .findsNothing("eigw-0fedcba9876543210");
            tables.filter("route.origin").finds(all, "CreateRouteTable")
                    .finds(List.of(viaGateway, viaOthers), "CreateRoute").findsNothing("EnableVgwRoutePropagation");
            tables.filter("owner-id").finds(all, main.getOwnerId()).findsNothing(NO_SUCH_ACCOUNT);
            tables.filter("association.route-table-id").finds(main, main.getRouteTableId())
                    .findsNothing(viaGateway.getRouteTableId());
        }

        @Test
        void routeStateFilterSeparatesActiveRoutesFromBlackholes() {
            tables.filter("route.state").finds(List.of(main, viaGateway, viaOthers), "active")
                    .findsNothing("blackhole");

            service.deleteNatGateway(REGION, natGatewayId);

            tables.filter("route.state").finds(viaOthers, "blackhole");
        }
    }

    @Nested
    class SecurityGroups extends Ec2FilterContract {

        // Three groups of one VPC the filters below tell apart. The VPC's default group shares it, so each lookup is
        // scoped to these three with a group-id filter.
        //   web:  in tcp 443 from 0.0.0.0/0 and ::/0, in tcp 22 from 10.60.0.0/16; out -1 to 0.0.0.0/0
        //   app:  in tcp 8080-8081 from web, in udp 53 from the prefix list;
        //         out tcp 5432 to 10.60.9.0/24, out tcp 443 to the prefix list, out tcp 6379 to web
        //   bare: no inbound rule; out -1 to 0.0.0.0/0
        private String vpcId;
        private SecurityGroup web;
        private SecurityGroup app;
        private SecurityGroup bare;
        private String prefixListId;

        private final Ec2FilteredCall<SecurityGroup> groups = call(
                withTag(Ec2Service.DESCRIBE_SECURITY_GROUPS_FILTER_NAMES),
                filters -> service.describeSecurityGroups(REGION, List.of(), List.of(), within(filters, "group-id",
                        web.getGroupId(), app.getGroupId(), bare.getGroupId())),
                SecurityGroup::getGroupId, "primary-vpc-id", "ip-permission.nothing",
                "egress.ip-permission.nothing");
        private final Ec2FilteredCall<SecurityGroup> forVpc = call(
                withTag(Ec2Service.GET_SECURITY_GROUPS_FOR_VPC_FILTER_NAMES),
                filters -> service.getSecurityGroupsForVpc(REGION, vpcId, filters), SecurityGroup::getGroupId,
                "ip-permission.cidr");

        @BeforeEach
        void createGroups() {
            vpcId = vpc("10.60.0.0/16");
            web = service.createSecurityGroup(REGION, "web", "web tier", vpcId);
            app = service.createSecurityGroup(REGION, "app", "app tier", vpcId);
            bare = service.createSecurityGroup(REGION, "bare", "no inbound rules", vpcId);
            prefixListId = service.createManagedPrefixList(REGION, "corp", "IPv4", 2,
                    List.of(new PrefixListEntry("10.9.0.0/16", null)), List.of()).getPrefixListId();

            IpPermission https = cidrRule("tcp", 443, 443, "0.0.0.0/0");
            https.setIpv6Ranges(List.of(new Ipv6Range("::/0")));
            service.authorizeSecurityGroupIngress(REGION, web.getGroupId(),
                    List.of(https, cidrRule("tcp", 22, 22, "10.60.0.0/16")));
            service.authorizeSecurityGroupIngress(REGION, app.getGroupId(),
                    List.of(webRule(8080, 8081), prefixRule("udp", 53)));
            service.revokeSecurityGroupEgress(REGION, app.getGroupId(),
                    List.of(cidrRule("-1", null, null, "0.0.0.0/0")));
            service.authorizeSecurityGroupEgress(REGION, app.getGroupId(), List.of(
                    cidrRule("tcp", 5432, 5432, "10.60.9.0/24"), prefixRule("tcp", 443), webRule(6379, 6379)));
        }

        private IpPermission webRule(int fromPort, int toPort) {
            UserIdGroupPair pair = new UserIdGroupPair();
            pair.setGroupId(web.getGroupId());
            pair.setGroupName(web.getGroupName());
            IpPermission permission = rule("tcp", fromPort, toPort);
            permission.setUserIdGroupPairs(List.of(pair));
            return permission;
        }

        private IpPermission prefixRule(String protocol, int port) {
            IpPermission permission = rule(protocol, port, port);
            permission.setPrefixListIds(List.of(new PrefixListId(prefixListId, null)));
            return permission;
        }

        @Test
        void ownerIdFilterFindsOnlyTheGroupsOfThatAccount() {
            groups.filter("owner-id").finds(List.of(web, app, bare), web.getOwnerId()).findsNothing(NO_SUCH_ACCOUNT);
        }

        @Test
        void anIpPermissionFilterLooksAtTheInboundRulesOnly() {
            groups.filter("ip-permission.protocol").finds(List.of(web, app), "tcp").finds(app, "udp")
                    .findsNothing("icmp");
            // 443 is an inbound port of web and an outbound port of app, 5432 and 6379 are only outbound.
            groups.filter("ip-permission.from-port").finds(web, "443").finds(app, "8080", "53")
                    .findsNothing("5432", "6379");
            groups.filter("ip-permission.to-port").finds(web, "22").finds(app, "8081");
            groups.filter("ip-permission.cidr").finds(web, "0.0.0.0/0", "10.60.*").findsNothing("10.60.9.0/24");
            groups.filter("ip-permission.ipv6-cidr").finds(web, "::/0");
            groups.filter("ip-permission.group-id").finds(app, web.getGroupId()).findsNothing(app.getGroupId());
            groups.filter("ip-permission.group-name").finds(app, "web");
            groups.filter("ip-permission.user-id").finds(app, app.getOwnerId());
            groups.filter("ip-permission.prefix-list-id").finds(app, prefixListId);
            for (String name : List.of("protocol", "from-port", "to-port", "cidr", "ipv6-cidr", "group-id",
                    "group-name", "user-id", "prefix-list-id")) {
                assertFalse(groups.found("ip-permission." + name, "*").contains(bare.getGroupId()), name);
            }
        }

        @Test
        void anEgressIpPermissionFilterLooksAtTheOutboundRulesOnly() {
            groups.filter("egress.ip-permission.protocol").finds(List.of(web, bare), "-1").finds(app, "tcp");
            groups.filter("egress.ip-permission.cidr").finds(List.of(web, bare), "0.0.0.0/0")
                    .finds(app, "10.60.9.0/24");
            // 22 and 8080 are only inbound.
            groups.filter("egress.ip-permission.from-port").finds(app, "5432", "443").findsNothing("22", "8080");
            groups.filter("egress.ip-permission.to-port").finds(app, "6379");
            groups.filter("egress.ip-permission.group-id").finds(app, web.getGroupId());
            groups.filter("egress.ip-permission.group-name").finds(app, "web");
            groups.filter("egress.ip-permission.user-id").finds(app, app.getOwnerId());
            groups.filter("egress.ip-permission.prefix-list-id").finds(app, prefixListId);
            groups.filter("egress.ip-permission.ipv6-cidr").findsNothing("::/0");
        }

        @Test
        void twoRuleFiltersAreEachMetByAnyRuleOfTheGroup() {
            // 443 is one inbound rule of web and 10.60.0.0/16 another, so web meets both filters.
            groups.assertFinds(List.of(web), "ip-permission.from-port=443", "ip-permission.cidr=10.60.0.0/16");
            groups.assertFinds(List.of(), "ip-permission.from-port=443", "ip-permission.protocol=udp");
        }

        @Test
        void getSecurityGroupsForVpcAnswersPrimaryVpcIdAndOwnerId() {
            List<String> all = List.of(web.getGroupId(), app.getGroupId(), bare.getGroupId());

            // The VPC's default group is returned with the three.
            assertTrue(forVpc.found("primary-vpc-id", vpcId).containsAll(all));
            assertTrue(forVpc.found("owner-id", web.getOwnerId()).containsAll(all));
            forVpc.filter("primary-vpc-id").findsNothing("vpc-0000000000000dead");
            forVpc.filter("owner-id").findsNothing(NO_SUCH_ACCOUNT);
            forVpc.filter("group-name").finds(web, "web");
            forVpc.filter("description").finds(app, "app tier");
        }
    }

    @Nested
    class SecurityGroupRules extends Ec2FilterContract {

        private String sshGroup;
        private String httpsGroup;
        private String sshRule;
        private String httpsRule;

        private final Ec2FilteredCall<String> rules = call(
                withTag(Ec2Service.DESCRIBE_SECURITY_GROUP_RULES_FILTER_NAMES), filters -> rules(List.of(), filters),
                Function.identity(), "tag-value", "description");

        @BeforeEach
        void createRules() {
            String vpcId = vpc("10.80.0.0/16");
            sshGroup = service.createSecurityGroup(REGION, "ssh", "ssh tier", vpcId).getGroupId();
            httpsGroup = service.createSecurityGroup(REGION, "https", "https tier", vpcId).getGroupId();
            sshRule = service.authorizeSecurityGroupIngress(REGION, sshGroup,
                    List.of(cidrRule("tcp", 22, 22, "10.80.0.0/16"))).getFirst().getSecurityGroupRuleId();
            httpsRule = service.authorizeSecurityGroupIngress(REGION, httpsGroup,
                    List.of(cidrRule("tcp", 443, 443, "0.0.0.0/0"))).getFirst().getSecurityGroupRuleId();
            tagName(sshRule, "ssh-in");
        }

        private List<String> rules(List<String> ids, List<Map.Entry<String, List<String>>> filters) {
            return service.describeSecurityGroupRulesMatching(REGION, ids, filters).stream()
                    .map(SecurityGroupRule::getSecurityGroupRuleId).toList();
        }

        // A new group also carries its default egress rule; the test asks for the ingress rule it authorized.
        private List<String> ingressRules(String groupId) {
            return rules.found("group-id", groupId).stream()
                    .filter(id -> service.describeSecurityGroupRules(REGION, List.of(), List.of(id)).stream()
                            .noneMatch(SecurityGroupRule::isEgress)).toList();
        }

        @Test
        void eachFilterFindsTheRulesThatHaveTheValue() {
            rules.filter("security-group-rule-id").finds(sshRule, sshRule).findsNothing("sgr-00000000000000000");
            rules.assertFinds(List.of(sshRule, httpsRule), "security-group-rule-id=" + sshRule,
                    "security-group-rule-id=" + httpsRule);
            assertTrue(rules.found("security-group-rule-id", "sgr-*").containsAll(Set.of(sshRule, httpsRule)));
            assertEquals(List.of(sshRule), ingressRules(sshGroup));
            assertEquals(List.of(httpsRule), ingressRules(httpsGroup));
            rules.filter("tag-key").finds(sshRule, "Name");
            rules.filter("tag:Name").finds(sshRule, "ssh-in").findsNothing("other");
            rules.filter("tag:Other").findsNothing("ssh-in");
        }

        @Test
        void filtersAreJoinedWithAndAndNarrowTheRequestedIds() {
            rules.assertFinds(List.of(), "group-id=" + sshGroup, "security-group-rule-id=" + httpsRule);
            assertEquals(List.of(sshRule), rules(List.of(sshRule, httpsRule), filters("group-id=" + sshGroup)));
            assertEquals(List.of(), rules(List.of(httpsRule), filters("group-id=" + sshGroup)));
        }
    }

    @Nested
    class PermissionsAndDhcpOptions extends Ec2FilterContract {

        private static final String PERMISSION = "network-interface-permission.";

        private NetworkInterface granted;
        private NetworkInterfacePermission permission;
        private DhcpOptions tagged;
        private DhcpOptions untagged;

        private final Ec2FilteredCall<NetworkInterfacePermission> permissions = call(
                Set.of(PERMISSION + "network-interface-permission-id", PERMISSION + "network-interface-id",
                        PERMISSION + "aws-account-id", PERMISSION + "aws-service", PERMISSION + "permission"),
                filters -> service.describeNetworkInterfacePermissions(REGION, List.of(), filters, null, null)
                        .permissions(), NetworkInterfacePermission::getNetworkInterfacePermissionId);
        private final Ec2FilteredCall<DhcpOptions> dhcp = call(
                Set.of("dhcp-options-id", "owner-id", "key", "value", "tag-key", "tag-value", "tag:Name"),
                filters -> service.describeDhcpOptions(REGION, List.of(), filters, 0, null).items(),
                DhcpOptions::getDhcpOptionsId);

        @BeforeEach
        void createPermissionAndOptions() {
            granted = service.createNetworkInterface(REGION,
                    subnet(vpc("10.80.0.0/16"), "10.80.1.0/24", "us-east-1a"), "granted", "10.80.1.10",
                    List.of(), List.of(), List.of());
            permission = service.createNetworkInterfacePermission(REGION, granted.getNetworkInterfaceId(),
                    "111111111111", null, Ec2Service.INSTANCE_ATTACH);
            tagged = service.createDhcpOptions(REGION,
                    List.of(new DhcpConfiguration("domain-name", List.of("a.example"))));
            untagged = service.createDhcpOptions(REGION,
                    List.of(new DhcpConfiguration("domain-name", List.of("b.example"))));
            tagName(tagged.getDhcpOptionsId(), "tagged");
        }

        @Test
        void eachFilterFindsThePermissionsAndTheOptionsThatHaveTheValue() {
            permissions.filter(PERMISSION + "network-interface-permission-id")
                    .finds(permission, permission.getNetworkInterfacePermissionId());
            permissions.filter(PERMISSION + "network-interface-id").finds(permission, granted.getNetworkInterfaceId());
            permissions.filter(PERMISSION + "aws-account-id").finds(permission, "111111111111");
            permissions.filter(PERMISSION + "permission").finds(permission, "INSTANCE-ATTACH")
                    .findsNothing("EIP-ASSOCIATE");
            permissions.filter(PERMISSION + "aws-service").findsNothing("*");

            dhcp.filter("dhcp-options-id").finds(tagged, tagged.getDhcpOptionsId());
            dhcp.filter("value").finds(untagged, "b.example");
            assertEquals(Set.of(tagged.getDhcpOptionsId(), untagged.getDhcpOptionsId()), Set.copyOf(
                    dhcp.found("key", "domain-name").stream().filter(id -> !"dopt-default".equals(id)).toList()));
            dhcp.filter("tag-key").finds(tagged, "Name");
            dhcp.filter("tag:Name").finds(tagged, "tagged").findsNothing("other");
        }
    }

    @Nested
    class Subnets extends Ec2FilterContract {

        // The three subnets of one VPC the filters below tell apart.
        private String vpcId;
        private Subnet inZoneA;
        private Subnet inZoneB;
        private Subnet small;

        private final Ec2FilteredCall<Subnet> subnets = call(withTag(Ec2Service.DESCRIBE_SUBNETS_FILTER_NAMES),
                filters -> service.describeSubnets(REGION, List.of(), within(filters, "vpc-id", vpcId)),
                Subnet::getSubnetId);

        @BeforeEach
        void createSubnets() throws UnknownHostException {
            Vpc vpc = service.createVpc(REGION, "10.50.0.0/16", false, true);
            vpcId = vpc.getVpcId();
            String vpcCidr = vpc.getIpv6CidrBlockAssociationSet().getFirst().getIpv6CidrBlock();
            inZoneA = service.createSubnet(REGION, vpcId, "10.50.1.0/24", "us-east-1a", null,
                    Ec2Ipv6Fixtures.subnetPrefix(vpcCidr) + "::/64");
            inZoneB = service.createSubnet(REGION, vpcId, "10.50.2.0/24", "us-east-1b");
            small = service.createSubnet(REGION, vpcId, "10.50.3.0/28", "us-east-1a");
        }

        @Test
        void eachFilterFindsTheSubnetsThatHaveTheValue() {
            List<Subnet> all = List.of(inZoneA, inZoneB, small);

            subnets.filter("availability-zone-id").finds(List.of(inZoneA, small), "use1-az1")
                    .finds(inZoneB, "use1-az2").findsNothing("use1-az3");
            subnets.filter("availabilityZoneId").finds(inZoneB, "use1-az2");
            subnets.filter("available-ip-address-count").finds(List.of(inZoneA, inZoneB), "251").finds(small, "11")
                    .findsNothing("12");
            subnets.filter("owner-id").finds(all, inZoneA.getOwnerId()).findsNothing(NO_SUCH_ACCOUNT);
            subnets.filter("subnet-arn").finds(inZoneB, inZoneB.getSubnetArn())
                    .findsNothing(inZoneB.getSubnetArn() + "0");
            subnets.filter("ipv6-native").finds(all, "false").findsNothing("true");
        }

        @Test
        void ipv6CidrBlockAssociationFiltersFindOnlySubnetsWithThatAssociation() {
            VpcIpv6CidrBlockAssociation association = inZoneA.getIpv6CidrBlockAssociationSet().getFirst();

            subnets.filter("ipv6-cidr-block-association.ipv6-cidr-block")
                    .finds(inZoneA, association.getIpv6CidrBlock()).findsNothing("2600:1f18:ffff:ffff::/64");
            subnets.filter("ipv6-cidr-block-association.association-id")
                    .finds(inZoneA, association.getAssociationId()).findsNothing("subnet-cidr-assoc-0");
            subnets.filter("ipv6-cidr-block-association.state")
                    .finds(inZoneA, association.getIpv6CidrBlockState()).findsNothing("disassociated");
        }

        @Test
        void availableIpAddressCountFilterCountsTheAddressesAnInstanceTook() {
            service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), inZoneB.getSubnetId(), null,
                    List.of(), null, null);

            subnets.filter("available-ip-address-count").finds(inZoneA, "251").finds(inZoneB, "250");
        }

        @Test
        void theFilterOfAnAttributeSeparatesTheSubnetsThatChangedItFromTheRest() {
            modify(inZoneA, "mapPublicIpOnLaunch", "true");
            modify(inZoneB, "enableDns64", "true");
            modify(small, "mapCustomerOwnedIpOnLaunch", "true");
            modify(inZoneB, "privateDnsHostnameTypeOnLaunch", "resource-name");
            modify(small, "enableResourceNameDnsARecordOnLaunch", "true");
            modify(inZoneA, "enableResourceNameDnsAAAARecordOnLaunch", "true");

            subnets.filter("map-public-ip-on-launch").finds(inZoneA, "true").finds(List.of(inZoneB, small), "false");
            subnets.filter("enable-dns64").finds(inZoneB, "true").finds(List.of(inZoneA, small), "false");
            subnets.filter("map-customer-owned-ip-on-launch").finds(small, "true")
                    .finds(List.of(inZoneA, inZoneB), "false");
            subnets.filter("private-dns-name-options-on-launch.hostname-type").finds(inZoneB, "resource-name")
                    .finds(List.of(inZoneA, small), "ip-name");
            subnets.filter("private-dns-name-options-on-launch.enable-resource-name-dns-a-record")
                    .finds(small, "true");
            subnets.filter("private-dns-name-options-on-launch.enable-resource-name-dns-aaaa-record")
                    .finds(inZoneA, "true");
        }

        private void modify(Subnet subnet, String attribute, String value) {
            service.modifySubnetAttribute(REGION, subnet.getSubnetId(), attribute, value);
        }

        @Test
        void filtersForWhatNoSubnetCarriesMatchNoSubnetOfTheAccount() {
            for (String name : List.of("customer-owned-ipv4-pool", "outpost-arn", "enable-lni-at-device-index")) {
                assertEquals(List.of(), service.describeSubnets(REGION, List.of(), filters(name + "=*")), name);
            }
        }
    }

    @Nested
    class Tags extends Ec2FilterContract {

        private String alpha;
        private String beta;

        private final Ec2FilteredCall<String> tags = call(withTag(Ec2Service.DESCRIBE_TAGS_FILTER_NAMES),
                filters -> service.describeTags(REGION, filters, null, null).items().stream()
                        .map(item -> entry(item.get("resourceId"), item.get("key"), item.get("value"))).toList(),
                Function.identity(), "tag-key", "tag-value");

        @BeforeEach
        void tagTwoVpcs() {
            alpha = vpc("10.60.0.0/16");
            beta = vpc("10.61.0.0/16");
            service.createTags(REGION, List.of(alpha), List.of(new Tag("Name", "alpha"), new Tag("Team", "core")));
            tagName(beta, "beta");
        }

        private static String entry(String resourceId, String key, String value) {
            return resourceId + " " + key + "=" + value;
        }

        @Test
        void eachFilterFindsTheTagsThatHaveTheValue() {
            String alphaName = entry(alpha, "Name", "alpha");
            String alphaTeam = entry(alpha, "Team", "core");
            String betaName = entry(beta, "Name", "beta");

            tags.filter("key").finds(List.of(alphaName, betaName), "Name");
            tags.filter("resource-id").finds(List.of(alphaName, alphaTeam), alpha);
            tags.filter("value").finds(betaName, "beta");
            tags.filter("resource-type").finds(List.of(alphaName, alphaTeam, betaName), "vpc").findsNothing("subnet");
            tags.filter("tag:Team").finds(alphaTeam, "core").findsNothing("other");
        }
    }

    @Nested
    class TransitGateways extends Ec2FilterContract {

        // The first gateway keeps the default route table for association and propagation, the second turns both off.
        private TransitGateway hub;
        private TransitGateway spoke;
        private TransitGatewayVpcAttachment hubAttachment;
        private TransitGatewayVpcAttachment spokeAttachment;
        private TransitGatewayRouteTable hubDefaultTable;
        private TransitGatewayRouteTable hubCustomTable;
        private TransitGatewayPeeringAttachment peering;

        private final Ec2FilteredCall<TransitGateway> gateways = call(
                withTag(Ec2Service.DESCRIBE_TRANSIT_GATEWAYS_FILTER_NAMES),
                filters -> service.describeTransitGateways(REGION, List.of(), filters),
                TransitGateway::getTransitGatewayId);
        private final Ec2FilteredCall<TransitGatewayVpcAttachment> attachments = call(
                withTag(Ec2Service.DESCRIBE_TRANSIT_GATEWAY_ATTACHMENTS_FILTER_NAMES),
                filters -> service.describeTransitGatewayAttachments(REGION, List.of(), filters),
                TransitGatewayVpcAttachment::getTransitGatewayAttachmentId);
        private final Ec2FilteredCall<TransitGatewayPeeringAttachment> peerings = call(
                withTag(Ec2Service.DESCRIBE_TRANSIT_GATEWAY_PEERING_ATTACHMENTS_FILTER_NAMES),
                filters -> service.describeTransitGatewayPeeringAttachments(REGION, List.of(), filters),
                TransitGatewayPeeringAttachment::getTransitGatewayAttachmentId);
        private final Ec2FilteredCall<TransitGatewayRouteTable> routeTables = call(
                withTag(Ec2Service.DESCRIBE_TRANSIT_GATEWAY_ROUTE_TABLES_FILTER_NAMES),
                filters -> service.describeTransitGatewayRouteTables(REGION, List.of(), filters),
                TransitGatewayRouteTable::getTransitGatewayRouteTableId);

        TransitGateways() {
            call(withTag(Ec2Service.DESCRIBE_TRANSIT_GATEWAY_VPC_ATTACHMENTS_FILTER_NAMES),
                    filters -> service.describeTransitGatewayVpcAttachments(REGION, List.of(), filters),
                    TransitGatewayVpcAttachment::getTransitGatewayAttachmentId, "association.state",
                    "association.transit-gateway-route-table-id", "resource-owner-id", "transit-gateway-owner-id");
        }

        @BeforeEach
        void createGateways() {
            hub = service.createTransitGateway(REGION, "hub", null, List.of(new Tag("Name", "hub")));
            TransitGatewayOptions unassociated = new TransitGatewayOptions();
            unassociated.setDefaultRouteTableAssociation("disable");
            unassociated.setDefaultRouteTablePropagation("disable");
            unassociated.setAutoAcceptSharedAttachments("enable");
            spoke = service.createTransitGateway(REGION, "spoke", unassociated, List.of());
            hubAttachment = attachNewVpc(service, REGION, hub.getTransitGatewayId(), "10.90.0.0/16",
                    List.of(new Tag("Name", "hub-attachment")));
            spokeAttachment = attachNewVpc(service, REGION, spoke.getTransitGatewayId(), "10.91.0.0/16");
            hubDefaultTable = service.describeTransitGatewayRouteTables(REGION,
                    List.of(hub.getOptions().getAssociationDefaultRouteTableId()), Map.of()).getFirst();
            hubCustomTable = service.createTransitGatewayRouteTable(REGION, hub.getTransitGatewayId(),
                    List.of(new Tag("Name", "custom")));
            peering = service.createTransitGatewayPeeringAttachment(REGION, hub.getTransitGatewayId(),
                    spoke.getTransitGatewayId(), ACCOUNT, REGION, null, List.of(new Tag("Name", "link")));
        }

        @Test
        void eachFilterFindsTheGatewaysThatHaveTheValue() {
            gateways.filter("options.default-route-table-association").finds(hub, "enable").finds(spoke, "disable");
            gateways.filter("options.default-route-table-propagation").finds(hub, "enable").finds(spoke, "disable");
            gateways.filter("options.auto-accept-shared-attachments").finds(spoke, "enable").finds(hub, "disable");
            gateways.filter("options.association-default-route-table-id")
                    .finds(hub, hub.getOptions().getAssociationDefaultRouteTableId());
            gateways.filter("options.dns-support").finds(List.of(hub, spoke), "enable");
            gateways.filter("tag:Name").finds(hub, "hub");
        }

        @Test
        void eachFilterFindsTheAttachmentsThatHaveTheValue() {
            List<TransitGatewayVpcAttachment> both = List.of(hubAttachment, spokeAttachment);

            // Only the hub's attachment has an association.
            attachments.filter("association.state").finds(hubAttachment, "associated").findsNothing("disassociated");
            attachments.filter("association.transit-gateway-route-table-id")
                    .finds(hubAttachment, hub.getOptions().getAssociationDefaultRouteTableId())
                    .findsNothing(hubCustomTable.getTransitGatewayRouteTableId());
            attachments.filter("transit-gateway-owner-id").finds(both, hubAttachment.getTransitGatewayOwnerId())
                    .findsNothing(NO_SUCH_ACCOUNT);
            attachments.filter("resource-owner-id").finds(both, hubAttachment.getVpcOwnerId())
                    .findsNothing(NO_SUCH_ACCOUNT);
            attachments.filter("vpc-owner-id").finds(both, hubAttachment.getVpcOwnerId());
            attachments.filter("transit-gateway-id").finds(spokeAttachment, spoke.getTransitGatewayId());
            attachments.filter("vpc-id").finds(hubAttachment, hubAttachment.getVpcId());
            attachments.filter("resource-id").finds(hubAttachment, hubAttachment.getVpcId());
            attachments.filter("resource-type").finds(both, "vpc");
            attachments.filter("tag:Name").finds(hubAttachment, "hub-attachment");

            peerings.filter("state").finds(peering, "pendingAcceptance").findsNothing("available");
            peerings.filter("local-owner-id").finds(peering, ACCOUNT);
            peerings.filter("remote-owner-id").finds(peering, ACCOUNT).findsNothing(NO_SUCH_ACCOUNT);
            peerings.filter("transit-gateway-id").finds(peering, hub.getTransitGatewayId(),
                    spoke.getTransitGatewayId());
            peerings.filter("tag:Name").finds(peering, "link");
        }

        @Test
        void eachFilterFindsTheRouteTablesThatHaveTheValue() {
            routeTables.filter("default-association-route-table").finds(hubDefaultTable, "true")
                    .finds(hubCustomTable, "false");
            routeTables.filter("default-propagation-route-table").finds(hubDefaultTable, "true")
                    .finds(hubCustomTable, "false");
            routeTables.filter("transit-gateway-route-table-id")
                    .finds(hubCustomTable, hubCustomTable.getTransitGatewayRouteTableId());
            routeTables.filter("transit-gateway-id").findsNothing(spoke.getTransitGatewayId());
            routeTables.filter("tag:Name").finds(hubCustomTable, "custom");
        }
    }

    @Nested
    class VpcEndpoints extends Ec2FilterContract {

        private static final String S3 = "com.amazonaws.us-east-1.s3";
        private static final String SQS = "com.amazonaws.us-east-1.sqs";

        // A Gateway endpoint on a route table and an Interface endpoint in a subnet, in a VPC of their own.
        private String vpcId;
        private String subnetId;
        private String routeTableId;
        private VpcEndpoint gateway;
        private VpcEndpoint iface;

        private final Ec2FilteredCall<VpcEndpoint> endpoints = call(
                withTag(Ec2Service.DESCRIBE_VPC_ENDPOINTS_FILTER_NAMES),
                filters -> service.describeVpcEndpoints(REGION, List.of(), within(filters, "vpc-id", vpcId)),
                VpcEndpoint::getVpcEndpointId);

        @BeforeEach
        void createEndpoints() {
            vpcId = vpc("10.80.0.0/16");
            subnetId = subnet(vpcId, "10.80.1.0/24", "us-east-1a");
            routeTableId = service.createRouteTable(REGION, vpcId).getRouteTableId();
            gateway = service.createVpcEndpoint(REGION, vpcId, S3, "Gateway", List.of(routeTableId), List.of(),
                    List.of(), null, null, List.of(new Tag("Name", "gw")));
            iface = service.createVpcEndpoint(REGION, vpcId, SQS, "Interface", List.of(), List.of(subnetId),
                    List.of(), null, null, List.of(), List.of(), "dualstack");
        }

        @Test
        void eachFilterFindsTheEndpointsThatHaveTheValue() {
            List<VpcEndpoint> both = List.of(gateway, iface);

            endpoints.filter("service-name").finds(gateway, S3).finds(iface, SQS)
                    .finds(both, "com.amazonaws.us-east-1.*").findsNothing("com.amazonaws.us-east-1.ec2");
            endpoints.filter("vpc-endpoint-type").finds(gateway, "Gateway").finds(iface, "Interface")
                    .findsNothing("GatewayLoadBalancer");
            endpoints.filter("vpc-endpoint-id").finds(iface, iface.getVpcEndpointId())
                    .findsNothing("vpce-0123456789abcdef0");
            endpoints.filter("ip-address-type").finds(gateway, "ipv4").finds(iface, "dualstack").findsNothing("ipv6");
            endpoints.filter("vpc-endpoint-state").finds(both, gateway.getState()).findsNothing("deleted");
            endpoints.filter("route-table-id").finds(gateway, routeTableId).findsNothing("rtb-0123456789abcdef0");
            endpoints.filter("subnet-id").finds(iface, subnetId).findsNothing("subnet-0123456789abcdef0");
            // No endpoint stores one.
            endpoints.filter("service-region").findsNothing(REGION);
            endpoints.filter("tag:Name").finds(gateway, "gw").findsNothing("other");
            endpoints.filter("tag-key").finds(gateway, "Name").findsNothing("Owner");
            endpoints.filter("tag-value").finds(gateway, "gw");
        }
    }

    @Nested
    class VpcPeeringConnections extends Ec2FilterContract {

        private static final String OTHER_ACCOUNT = "111122223333";

        // The first VPC asks the second to peer and the second asks the first, and the second request is accepted. The
        // third connection goes to a VPC of another account in another Region, which this store does not hold.
        private Vpc first;
        private Vpc second;
        private VpcPeeringConnection requested;
        private VpcPeeringConnection accepted;
        private VpcPeeringConnection remote;

        private final Ec2FilteredCall<VpcPeeringConnection> connections = call(
                withTag(Ec2Service.DESCRIBE_VPC_PEERING_CONNECTIONS_FILTER_NAMES),
                filters -> service.describeVpcPeeringConnections(REGION, List.of(), filters),
                VpcPeeringConnection::getVpcPeeringConnectionId);

        @BeforeEach
        void createConnections() {
            first = service.createVpc(REGION, "10.81.0.0/16", false);
            second = service.createVpc(REGION, "10.82.0.0/16", false);
            requested = service.createVpcPeeringConnection(REGION, first.getVpcId(), second.getVpcId(), null, null,
                    List.of(new Tag("Name", "requested")));
            accepted = service.createVpcPeeringConnection(REGION, second.getVpcId(), first.getVpcId(), null, null,
                    List.of());
            service.acceptVpcPeeringConnection(REGION, accepted.getVpcPeeringConnectionId());
            remote = service.createVpcPeeringConnection(REGION, first.getVpcId(), "vpc-0fedcba9876543210",
                    OTHER_ACCOUNT, "us-west-2", List.of());
        }

        @Test
        void eachFilterFindsTheConnectionsThatHaveTheValue() {
            List<VpcPeeringConnection> all = List.of(requested, accepted, remote);

            connections.filter("vpc-peering-connection-id").finds(requested, requested.getVpcPeeringConnectionId())
                    .findsNothing("pcx-0123456789abcdef0");
            connections.filter("status-code").finds(accepted, "active")
                    .finds(List.of(requested, remote), "pending-acceptance").findsNothing("rejected");
            connections.filter("status-message").finds(accepted, "Active")
                    .finds(remote, "Pending Acceptance by " + OTHER_ACCOUNT).findsNothing("Expired");
            connections.filter("requester-vpc-info.vpc-id").finds(List.of(requested, remote), first.getVpcId())
                    .finds(accepted, second.getVpcId());
            connections.filter("requester-vpc-info.cidr-block").finds(List.of(requested, remote), "10.81.0.0/16")
                    .finds(accepted, "10.82.0.0/16").findsNothing("10.99.0.0/16");
            connections.filter("requester-vpc-info.owner-id").finds(all, first.getOwnerId())
                    .findsNothing(OTHER_ACCOUNT);
            connections.filter("requester-vpc-info.region").finds(all, REGION).findsNothing("us-west-2");
            connections.filter("accepter-vpc-info.vpc-id").finds(requested, second.getVpcId())
                    .finds(accepted, first.getVpcId());
            connections.filter("accepter-vpc-info.cidr-block").finds(requested, "10.82.0.0/16")
                    .finds(accepted, "10.81.0.0/16").findsNothing("10.99.0.0/16");
            connections.filter("accepter-vpc-info.owner-id").finds(remote, OTHER_ACCOUNT);
            connections.filter("accepter-vpc-info.region").finds(remote, "us-west-2")
                    .finds(List.of(requested, accepted), REGION);
            // No connection stores one.
            connections.filter("expiration-time").findsNothing("2026-12-31T00:00:00.000Z");
            connections.filter("tag:Name").finds(requested, "requested").findsNothing("other");
            connections.filter("tag-key").finds(requested, "Name").findsNothing("Owner");
            connections.filter("tag-value").finds(requested, "requested");
        }
    }
}
