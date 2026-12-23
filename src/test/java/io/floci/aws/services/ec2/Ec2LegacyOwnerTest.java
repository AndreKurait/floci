package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.AsnAssociation;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.ClientVpnEndpoint;
import io.floci.aws.services.ec2.model.DhcpOptions;
import io.floci.aws.services.ec2.model.Ec2PlacementGroup;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceConnectEndpoint;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.ReplaceRootVolumeTask;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RunInstancesReplayJournal;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.SpotInstanceRequest;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.TransitGatewayPeeringAttachment;
import io.floci.aws.services.ec2.model.TransitGatewayRoute;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTable;
import io.floci.aws.services.ec2.model.TransitGatewayRouteTablePropagation;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.model.VolumeModification;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.model.VpcPeeringConnectionVpcInfo;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * What EC2 and its smaller services (flow logs, placement groups, endpoint services, IPAM, Client VPN endpoints, the
 * RunInstances journal) saved before stores kept accounts apart sits under bare keys. A record that names its owner (by
 * its owner id, the creating account or the ARN of its creator) goes to that account; one that only refers to another
 * (an address to its instance, a volume to what it is attached to, a tag to what it tags) goes with the record it
 * refers to; one that names no usable account, or refers to none, is the default account's.
 */
class Ec2LegacyOwnerTest extends LegacyOwnerContract {

    private static final String VPCS = "ec2-vpcs.json";
    private static final String SUBNETS = "ec2-subnets.json";
    private static final String INSTANCES = "ec2-instances.json";
    private static final String INTERFACES = "ec2-network-interfaces.json";
    private static final String NAT_GATEWAYS = "ec2-nat-gateways.json";
    private static final String ADDRESSES = "ec2-addresses.json";
    private static final String VOLUMES = "ec2-volumes.json";
    private static final String MODIFICATIONS = "ec2-volume-modifications.json";
    private static final String SPOT_REQUESTS = "ec2-spot-instance-requests.json";
    private static final String EGRESS_ONLY_GATEWAYS = "ec2-egress-only-internet-gateways.json";
    private static final String TAGS = "ec2-tags.json";
    private static final String PEERING_CONNECTIONS = "ec2-vpc-peering-connections.json";
    private static final String FLOW_LOGS = "ec2-flow-logs.json";
    private static final String ENDPOINT_SERVICES = "ec2-vpc-endpoint-services.json";
    private static final String IPAMS = "ec2-ipams.json";
    private static final String IPAM_POOLS = "ec2-ipam-pools.json";
    private static final String ASN_ASSOCIATIONS = "ec2-ipam-asn-associations.json";
    private static final String CLIENT_VPN_ENDPOINTS = "ec2-client-vpn-endpoints.json";
    private static final String REPLAYS = "ec2-run-instances-replays.json";

    private static String key(String id) {
        return REGION + "::" + id;
    }

    private static <V> Saved leader(String file, String id, Supplier<V> create, BiConsumer<V, String> setOwner) {
        return Saved.byAccountId(file, key(id), account -> {
            V value = create.get();
            setOwner.accept(value, account);
            return value;
        });
    }

    @Override
    protected List<Saved> saved() {
        return List.of(
                leader(VPCS, "vpc-legacy", Vpc::new, Vpc::setOwnerId),
                leader("ec2-dhcp-options.json", "dopt-legacy", DhcpOptions::new, DhcpOptions::setOwnerId),
                leader(SUBNETS, "subnet-legacy", Subnet::new, Subnet::setOwnerId),
                leader("ec2-security-groups.json", "sg-legacy", SecurityGroup::new, SecurityGroup::setOwnerId),
                leader("ec2-security-group-rules.json", "sgr-legacy", SecurityGroupRule::new,
                        SecurityGroupRule::setGroupOwnerId),
                leader("ec2-internet-gateways.json", "igw-legacy", InternetGateway::new, InternetGateway::setOwnerId),
                leader("ec2-route-tables.json", "rtb-legacy", RouteTable::new, RouteTable::setOwnerId),
                leader(INSTANCES, "i-legacy", Instance::new, Instance::setOwnerId),
                leader("ec2-registered-images.json", "ami-legacy", Image::new, Image::setOwnerId),
                leader("ec2-snapshots.json", "snap-legacy", Snapshot::new, Snapshot::setOwnerId),
                leader("ec2-network-acls.json", "acl-legacy", NetworkAcl::new, NetworkAcl::setOwnerId),
                leader("ec2-managed-prefix-lists.json", "pl-legacy", ManagedPrefixList::new,
                        ManagedPrefixList::setOwnerId),
                leader("ec2-transit-gateways.json", "tgw-legacy", TransitGateway::new, TransitGateway::setOwnerId),
                leader("ec2-transit-gateway-vpc-attachments.json", "tgw-attach-vpc-legacy",
                        TransitGatewayVpcAttachment::new, TransitGatewayVpcAttachment::setVpcOwnerId),
                leader(INTERFACES, "eni-legacy", NetworkInterface::new, NetworkInterface::setOwnerId),
                leader("ec2-capacity-reservations.json", "cr-legacy", CapacityReservation::new,
                        CapacityReservation::setOwnerId),
                leader("ec2-hosts.json", "h-legacy", Host::new, Host::setOwnerId),
                leader("ec2-instance-connect-endpoints.json", "eice-legacy", InstanceConnectEndpoint::new,
                        InstanceConnectEndpoint::setOwnerId),
                Saved.byArn("ec2-launch-templates.json", key("lt-legacy"), "iam", "root",
                        Ec2LegacyOwnerTest::launchTemplate),
                Saved.byAccountId(PEERING_CONNECTIONS, "pcx-legacy", Ec2LegacyOwnerTest::peeringConnection),
                Saved.byAccountId("ec2-transit-gateway-peering-attachments.json", "tgw-attach-legacy",
                        Ec2LegacyOwnerTest::peeringAttachment),
                leader(FLOW_LOGS, "fl-legacy", FlowLog::new, FlowLog::setAccountId),
                leader(ENDPOINT_SERVICES, "vpce-svc-legacy", VpcEndpointServiceConfiguration::new,
                        VpcEndpointServiceConfiguration::setOwnerId),
                Saved.byAccountId("ec2-placement-groups.json", key("legacy-group"),
                        account -> placementGroup(account, "legacy-group")),
                Saved.byAccountId(IPAMS, REGION + "|ipam-legacy", account -> ipam(account, "ipam-legacy")),
                Saved.byAccountId(IPAM_POOLS, REGION + "|ipam-pool-legacy", Ec2LegacyOwnerTest::ipamPool),
                new Saved(REPLAYS, account -> account, List.of("", "12345", "abcdefghijkl"),
                        Ec2LegacyOwnerTest::journalKey, account -> new RunInstancesReplayJournal(null, Map.of())));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(
                new Follower("ec2-vpc-endpoints.json", key("vpce-legacy"), endpoint("vpc-legacy")),
                new Follower(EGRESS_ONLY_GATEWAYS, key("eigw-legacy"), egressOnlyGateway("vpc-legacy")),
                new Follower(NAT_GATEWAYS, key("nat-legacy"), natGateway(null, "subnet-legacy")),
                new Follower(ADDRESSES, key("eipalloc-legacy"), address("i-legacy", null)),
                new Follower(VOLUMES, key("vol-legacy"), volume("i-legacy")),
                new Follower(MODIFICATIONS, key("vol-legacy"), modification("vol-legacy")),
                new Follower(SPOT_REQUESTS, key("sir-legacy"), spotRequest("i-legacy")),
                new Follower("ec2-replace-root-volume-tasks.json", key("replacevol-legacy"), rootVolumeTask("i-legacy")),
                new Follower("ec2-transit-gateway-route-tables.json", key("tgw-rtb-legacy"),
                        transitGatewayRouteTable("tgw-legacy")),
                new Follower("ec2-transit-gateway-propagations.json", key("tgw-rtb-legacy") + "::tgw-attach-legacy",
                        propagation("tgw-rtb-legacy")),
                new Follower("ec2-transit-gateway-routes.json", key("tgw-rtb-legacy") + "::10.0.0.0/8",
                        route("tgw-rtb-legacy")),
                new Follower(TAGS, key("vpc-legacy"), someTags()),
                new Follower(CLIENT_VPN_ENDPOINTS, key("cvpn-endpoint-legacy"), clientVpnEndpoint("vpc-legacy")),
                new Follower(ASN_ASSOCIATIONS, REGION + "|64512|10.0.0.0/8", association("ipam-legacy")));
    }

    @Override
    protected Set<String> ownerless() {
        return Set.of("ec2-key-pairs.json", "ec2-ipam-settings.json");
    }

    @Override
    protected void start(StorageFactory stores) {
        Ec2Service ec2 = Ec2ServiceFixtures.mockModeService((InMemoryStorageFactory) stores);
        new Ec2ClientVpnService(stores, ec2, mock(AcmService.class));
        new Ec2IpamService(Ec2ServiceFixtures.mockModeConfig(), stores, ec2, null);
        new Ec2PlacementGroupService(stores, regions, new Ec2PlacementGroupRequest());
        new Ec2PrivateLinkService(stores, ec2, regions, null, null, null);
        new FlowLogService(ec2, mock(S3Service.class), stores);
    }

    @Test
    void aNatGatewayThatNamesItsCreatorGoesToItBeforeTheOwnerOfItsSubnet() {
        raw(SUBNETS).put(key("subnet-legacy"), subnet(OWNER));
        raw(NAT_GATEWAYS).put(key("nat-creator"), natGateway(OTHER, "subnet-legacy"));
        raw(NAT_GATEWAYS).put(key("nat-subnet"), natGateway(null, "subnet-legacy"));

        start();

        assertEquals(Set.of(OTHER + "/" + key("nat-creator"), OWNER + "/" + key("nat-subnet")),
                raw(NAT_GATEWAYS).keys());
    }

    @Test
    void anAddressGoesWithItsInstanceBeforeItsNetworkInterfaceAndWithTheInterfaceWhenTheInstanceIsNotHeld() {
        raw(INSTANCES).put(key("i-legacy"), instance(OWNER));
        raw(INTERFACES).put(key("eni-legacy"), networkInterface(OTHER));
        raw(ADDRESSES).put(key("eipalloc-both"), address("i-legacy", "eni-legacy"));
        raw(ADDRESSES).put(key("eipalloc-unknown-instance"), address("i-gone", "eni-legacy"));
        raw(ADDRESSES).put(key("eipalloc-free"), address(null, null));

        start();

        assertEquals(Set.of(OWNER + "/" + key("eipalloc-both"), OTHER + "/" + key("eipalloc-unknown-instance"),
                key("eipalloc-free")), raw(ADDRESSES).keys());
    }

    @Test
    void aVolumeNotAttachedToAHeldInstanceIsTheDefaultAccountsAndAModificationFollowsItsVolume() {
        raw(INSTANCES).put(key("i-legacy"), instance(OWNER));
        raw(VOLUMES).put(key("vol-attached"), volume("i-legacy"));
        raw(VOLUMES).put(key("vol-gone"), volume("i-gone"));
        raw(VOLUMES).put(key("vol-free"), new Volume());
        raw(MODIFICATIONS).put(key("vol-attached"), modification("vol-attached"));
        raw(MODIFICATIONS).put(key("vol-free"), modification("vol-free"));

        start();

        assertEquals(Set.of(OWNER + "/" + key("vol-attached"), key("vol-gone"), key("vol-free")),
                raw(VOLUMES).keys());
        assertEquals(Set.of(OWNER + "/" + key("vol-attached"), key("vol-free")), raw(MODIFICATIONS).keys());
    }

    @Test
    void aRecordThatRefersToNothingStaysTheDefaultAccounts() {
        raw(EGRESS_ONLY_GATEWAYS).put(key("eigw-none"), new EgressOnlyInternetGateway());
        raw(EGRESS_ONLY_GATEWAYS).put(key("eigw-gone"), egressOnlyGateway("vpc-gone"));
        raw(SPOT_REQUESTS).put(key("sir-none"), new SpotInstanceRequest());
        raw(NAT_GATEWAYS).put(key("nat-none"), new NatGateway());
        raw(CLIENT_VPN_ENDPOINTS).put(key("cvpn-none"), clientVpnEndpoint(null));
        raw(CLIENT_VPN_ENDPOINTS).put(key("cvpn-gone"), clientVpnEndpoint("vpc-gone"));
        raw(ASN_ASSOCIATIONS).put(REGION + "|64513|10.1.0.0/16", association(null));

        start();

        assertEquals(Set.of(key("eigw-none"), key("eigw-gone")), raw(EGRESS_ONLY_GATEWAYS).keys());
        assertEquals(Set.of(key("sir-none")), raw(SPOT_REQUESTS).keys());
        assertEquals(Set.of(key("nat-none")), raw(NAT_GATEWAYS).keys());
        assertEquals(Set.of(key("cvpn-none"), key("cvpn-gone")), raw(CLIENT_VPN_ENDPOINTS).keys());
        assertEquals(Set.of(REGION + "|64513|10.1.0.0/16"), raw(ASN_ASSOCIATIONS).keys());
    }

    @Test
    void aClientVpnEndpointGoesToTheOwnerOfItsVpc() {
        raw(VPCS).put(key("vpc-legacy"), vpc(OWNER));
        raw(CLIENT_VPN_ENDPOINTS).put(key("cvpn-held"), clientVpnEndpoint("vpc-legacy"));

        start();

        assertEquals(Set.of(OWNER + "/" + key("cvpn-held")), raw(CLIENT_VPN_ENDPOINTS).keys());
    }

    @Test
    void anIpamAndItsPoolsGoToTheirOwnersAndAnAssociationToTheOwnerOfItsIpam() {
        raw(IPAMS).put(REGION + "|ipam-legacy", ipam(OWNER, "ipam-legacy"));
        raw(IPAM_POOLS).put(REGION + "|ipam-pool-legacy", ipamPool(OTHER));
        raw(ASN_ASSOCIATIONS).put(REGION + "|64512|10.0.0.0/8", association("ipam-legacy"));

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "|ipam-legacy"), raw(IPAMS).keys());
        assertEquals(Set.of(OTHER + "/" + REGION + "|ipam-pool-legacy"), raw(IPAM_POOLS).keys());
        assertEquals(Set.of(OWNER + "/" + REGION + "|64512|10.0.0.0/8"), raw(ASN_ASSOCIATIONS).keys());
    }

    @Test
    void theTagsOfEveryKindOfRecordGoWithTheRecordTheyTag() {
        raw(INSTANCES).put(key("i-legacy"), instance(OWNER));
        raw(SUBNETS).put(key("subnet-legacy"), subnet(OTHER));
        raw(PEERING_CONNECTIONS).put("pcx-legacy", peeringConnection(OWNER));
        raw(FLOW_LOGS).put("fl-legacy", flowLog(OTHER));
        raw(ENDPOINT_SERVICES).put(key("vpce-svc-legacy"), endpointService(OWNER));
        raw(IPAMS).put(REGION + "|ipam-legacy", ipam(OTHER, "ipam-legacy"));
        raw(IPAM_POOLS).put(REGION + "|ipam-pool-legacy", ipamPool(OWNER));
        raw(VPCS).put(key("vpc-legacy"), vpc(OWNER));
        raw(CLIENT_VPN_ENDPOINTS).put(key("cvpn-held"), clientVpnEndpoint("vpc-legacy"));
        List<String> tagged = List.of("i-legacy", "subnet-legacy", "pcx-legacy", "fl-legacy", "vpce-svc-legacy",
                "ipam-legacy", "ipam-pool-legacy", "cvpn-held");
        tagged.forEach(id -> raw(TAGS).put(key(id), someTags()));

        start();

        assertEquals(Set.of(OWNER + "/" + key("i-legacy"), OTHER + "/" + key("subnet-legacy"),
                OWNER + "/" + key("pcx-legacy"), OTHER + "/" + key("fl-legacy"),
                OWNER + "/" + key("vpce-svc-legacy"), OTHER + "/" + key("ipam-legacy"),
                OWNER + "/" + key("ipam-pool-legacy"), OWNER + "/" + key("cvpn-held")), raw(TAGS).keys());
    }

    @Test
    void aRecordThatRefersToOneThatTwoAccountsHoldNamesNoOwnerAndStaysTheDefaultAccounts() {
        raw(INSTANCES).put(OWNER + "/" + key("i-legacy"), instance(OWNER));
        raw(INSTANCES).put(OTHER + "/" + key("i-legacy"), instance(OTHER));
        raw(SPOT_REQUESTS).put(key("sir-legacy"), spotRequest("i-legacy"));
        raw(TAGS).put(key("i-legacy"), someTags());

        start();

        assertEquals(Set.of(key("sir-legacy")), raw(SPOT_REQUESTS).keys());
        assertEquals(Set.of(key("i-legacy")), raw(TAGS).keys());
    }

    @Test
    void tagsOfAResourceNobodyHoldsAndOfOneTheDefaultAccountHoldsStayTheDefaultAccounts() {
        raw(VPCS).put(key("vpc-default"), vpc(DEFAULT_ACCOUNT));
        raw(TAGS).put(key("vpc-default"), someTags());
        raw(TAGS).put(key("vpc-gone"), someTags());

        start();

        assertEquals(Set.of(key("vpc-default"), key("vpc-gone")), raw(TAGS).keys());
    }

    @Test
    void aRunInstancesJournalWhoseKeyNamesNoAccountIsTheDefaultAccounts() {
        String owned = journalKey(OWNER);
        String malformed = "x:" + OWNER + "9:us-east-1" + "5:token";
        String truncated = "40:" + OWNER;
        RunInstancesReplayJournal journal = new RunInstancesReplayJournal(null, Map.of());
        raw(REPLAYS).put(owned, journal);
        raw(REPLAYS).put(malformed, journal);
        raw(REPLAYS).put(truncated, journal);

        start();

        assertEquals(Set.of(OWNER + "/" + owned, DEFAULT_ACCOUNT + "/" + malformed, DEFAULT_ACCOUNT + "/" + truncated),
                raw(REPLAYS).keys());
    }

    private static String journalKey(String account) {
        return component(account) + component(REGION) + component("token");
    }

    private static String component(String value) {
        return value.length() + ":" + value;
    }

    private static Vpc vpc(String owner) {
        Vpc vpc = new Vpc();
        vpc.setOwnerId(owner);
        return vpc;
    }

    private static Subnet subnet(String owner) {
        Subnet subnet = new Subnet();
        subnet.setOwnerId(owner);
        return subnet;
    }

    private static Instance instance(String owner) {
        Instance instance = new Instance();
        instance.setOwnerId(owner);
        return instance;
    }

    private static NetworkInterface networkInterface(String owner) {
        NetworkInterface networkInterface = new NetworkInterface();
        networkInterface.setOwnerId(owner);
        return networkInterface;
    }

    private static FlowLog flowLog(String account) {
        FlowLog flowLog = new FlowLog();
        flowLog.setAccountId(account);
        return flowLog;
    }

    private static VpcEndpointServiceConfiguration endpointService(String owner) {
        VpcEndpointServiceConfiguration service = new VpcEndpointServiceConfiguration();
        service.setOwnerId(owner);
        return service;
    }

    private static List<Tag> someTags() {
        return List.of(new Tag("Name", "legacy"));
    }

    private static LaunchTemplate launchTemplate(String createdBy) {
        LaunchTemplate template = new LaunchTemplate();
        template.setCreatedBy(createdBy);
        return template;
    }

    private static VpcPeeringConnection peeringConnection(String requesterAccount) {
        VpcPeeringConnectionVpcInfo requester = new VpcPeeringConnectionVpcInfo();
        requester.setOwnerId(requesterAccount);
        VpcPeeringConnection connection = new VpcPeeringConnection();
        connection.setRequesterVpcInfo(requester);
        return connection;
    }

    private static TransitGatewayPeeringAttachment peeringAttachment(String requesterAccount) {
        TransitGatewayPeeringAttachment attachment = new TransitGatewayPeeringAttachment();
        attachment.setRequesterTgwInfo(
                new TransitGatewayPeeringAttachment.TgwInfo("tgw-legacy", requesterAccount, REGION));
        return attachment;
    }

    private static Ec2PlacementGroup placementGroup(String account, String name) {
        return new Ec2PlacementGroup(account, REGION, "aws", name, "pg-" + name, "1", "cluster", null, null, Map.of());
    }

    private static Ipam ipam(String owner, String id) {
        Ipam ipam = new Ipam();
        ipam.setIpamId(id);
        ipam.setOwnerId(owner);
        return ipam;
    }

    private static IpamPool ipamPool(String owner) {
        IpamPool pool = new IpamPool();
        pool.setIpamId("ipam-legacy");
        pool.setOwnerId(owner);
        return pool;
    }

    private static AsnAssociation association(String ipamId) {
        AsnAssociation association = new AsnAssociation();
        association.setIpamId(ipamId);
        return association;
    }

    private static ClientVpnEndpoint clientVpnEndpoint(String vpcId) {
        ClientVpnEndpoint endpoint = new ClientVpnEndpoint();
        endpoint.setVpcId(vpcId);
        return endpoint;
    }

    private static VpcEndpoint endpoint(String vpcId) {
        VpcEndpoint endpoint = new VpcEndpoint();
        endpoint.setVpcId(vpcId);
        return endpoint;
    }

    private static EgressOnlyInternetGateway egressOnlyGateway(String vpcId) {
        EgressOnlyInternetGateway gateway = new EgressOnlyInternetGateway();
        gateway.setAttachments(List.of(new InternetGatewayAttachment(vpcId, "attached")));
        return gateway;
    }

    private static NatGateway natGateway(String creationAccount, String subnetId) {
        NatGateway gateway = new NatGateway();
        gateway.setSubnetId(subnetId);
        gateway.setCreationAccountId(creationAccount);
        return gateway;
    }

    private static Address address(String instanceId, String networkInterfaceId) {
        Address address = new Address();
        address.setInstanceId(instanceId);
        address.setNetworkInterfaceId(networkInterfaceId);
        return address;
    }

    private static Volume volume(String instanceId) {
        Volume volume = new Volume();
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setInstanceId(instanceId);
        volume.setAttachments(List.of(attachment));
        return volume;
    }

    private static VolumeModification modification(String volumeId) {
        VolumeModification modification = new VolumeModification();
        modification.setVolumeId(volumeId);
        return modification;
    }

    private static SpotInstanceRequest spotRequest(String instanceId) {
        SpotInstanceRequest request = new SpotInstanceRequest();
        request.setInstanceId(instanceId);
        return request;
    }

    private static ReplaceRootVolumeTask rootVolumeTask(String instanceId) {
        ReplaceRootVolumeTask task = new ReplaceRootVolumeTask();
        task.setInstanceId(instanceId);
        return task;
    }

    private static TransitGatewayRouteTable transitGatewayRouteTable(String gatewayId) {
        TransitGatewayRouteTable routeTable = new TransitGatewayRouteTable();
        routeTable.setTransitGatewayId(gatewayId);
        return routeTable;
    }

    private static TransitGatewayRouteTablePropagation propagation(String routeTableId) {
        TransitGatewayRouteTablePropagation propagation = new TransitGatewayRouteTablePropagation();
        propagation.setTransitGatewayRouteTableId(routeTableId);
        return propagation;
    }

    private static TransitGatewayRoute route(String routeTableId) {
        TransitGatewayRoute route = new TransitGatewayRoute();
        route.setTransitGatewayRouteTableId(routeTableId);
        return route;
    }
}
