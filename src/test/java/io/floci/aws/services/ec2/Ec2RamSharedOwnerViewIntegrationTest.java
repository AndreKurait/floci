package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.model.DescribeNetworkInterfacesResponse;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupsResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the owner of a shared subnet sees of what a member made in it: the network interfaces in the shared subnets and
 * the security groups in the shared VPC, each with the member as owner and no tags, also once the share has ended.
 * Nothing else is the owner's to work with, and nothing of the member's outside the shared VPC shows.
 */
@QuarkusTest
class Ec2RamSharedOwnerViewIntegrationTest extends RamSharedSubnetFixture {

    private static final Tag HIDDEN = Tag.builder().key("members-own").value("secret").build();

    @Test
    void theOwnerListsTheInterfacesAndGroupsAMemberMadeInTheSharedSubnetsWithTheMemberAsOwnerAndNoTags() {
        Network network = network("10.94", false);
        share(network);
        Held held = memberHolds(network);
        NetworkInterface owners = ownerEc2.createNetworkInterface(request -> request.subnetId(network.shared()))
                .networkInterface();
        cleanup.register(() -> ownerEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(owners.networkInterfaceId())));
        assertEquals(Set.of(HIDDEN.key()), tagKeys(memberEc2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(held.standalone())).networkInterfaces().getFirst().tagSet()));

        List<NetworkInterface> listed = ownerEc2.describeNetworkInterfaces(request -> request
                .filters(Filter.builder().name("vpc-id").values(network.vpc()).build())).networkInterfaces();

        assertEquals(Set.of(owners.networkInterfaceId(), held.standalone(), held.ofInstance()),
                listed.stream().map(NetworkInterface::networkInterfaceId).collect(Collectors.toSet()));
        for (NetworkInterface ni : listed) {
            boolean members = !owners.networkInterfaceId().equals(ni.networkInterfaceId());
            assertEquals(members ? member : OWNER, ni.ownerId());
            assertEquals(network.shared(), ni.subnetId());
            assertEquals(network.vpc(), ni.vpcId());
            assertTrue(ni.tagSet().isEmpty(), ni.networkInterfaceId());
            if (members) {
                assertEquals(List.of(held.group()), ni.groups().stream().map(GroupIdentifier::groupId).toList());
            }
        }
        assertEquals(Set.of(held.standalone(), held.ofInstance()),
                ids(ownerEc2.describeNetworkInterfaces(request -> request
                        .filters(Filter.builder().name("owner-id").values(member).build(),
                                Filter.builder().name("subnet-id").values(network.shared()).build()))));
        assertEquals(Set.of(held.standalone()), ids(ownerEc2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(held.standalone()))));
        assertEquals(Set.of(), ids(ownerEc2.describeNetworkInterfaces(request -> request
                .filters(Filter.builder().name("tag-key").values(HIDDEN.key()).build()))));

        SecurityGroup group = ownerEc2.describeSecurityGroups(request -> request.groupIds(held.group()))
                .securityGroups().getFirst();
        assertEquals(member, group.ownerId());
        assertEquals(network.vpc(), group.vpcId());
        assertTrue(group.tags().isEmpty());
        assertTrue(groupIds(ownerEc2.describeSecurityGroups(request -> request
                .filters(Filter.builder().name("vpc-id").values(network.vpc()).build()))).contains(held.group()));
        assertEquals(Set.of(), groupIds(ownerEc2.describeSecurityGroups(request -> request
                .filters(Filter.builder().name("tag-key").values(HIDDEN.key()).build()))));
        assertEquals(Set.of(HIDDEN.key()), tagKeys(memberEc2.describeSecurityGroups(request -> request
                .groupIds(held.group())).securityGroups().getFirst().tags()));
    }

    @Test
    void theOwnerStillListsThemOnceTheShareHasEnded() {
        Network network = network("10.93", false);
        String share = share(network);
        Held held = memberHolds(network);

        unshare(share);

        assertEquals(Set.of(held.standalone(), held.ofInstance()),
                ids(ownerEc2.describeNetworkInterfaces(request -> request
                        .filters(Filter.builder().name("subnet-id").values(network.shared()).build()))));
        assertEquals(member, ownerEc2.describeSecurityGroups(request -> request.groupIds(held.group()))
                .securityGroups().getFirst().ownerId());
    }

    @Test
    void whatAMemberHoldsOutsideTheSharedVpcStaysTheMembers() {
        Network network = network("10.92", false);
        share(network);
        String vpc = memberEc2.createVpc(request -> request.cidrBlock("10.91.0.0/16")).vpc().vpcId();
        cleanup.register(() -> memberEc2.deleteVpc(request -> request.vpcId(vpc)));
        String subnet = memberEc2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.91.1.0/24")
                .availabilityZone("us-east-1a")).subnet().subnetId();
        cleanup.register(() -> memberEc2.deleteSubnet(request -> request.subnetId(subnet)));
        String group = group(memberEc2, vpc);
        NetworkInterface own = memberEc2.createNetworkInterface(request -> request.subnetId(subnet).groups(group))
                .networkInterface();
        cleanup.register(() -> memberEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(own.networkInterfaceId())));

        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> ownerEc2.describeNetworkInterfaces(
                request -> request.networkInterfaceIds(own.networkInterfaceId())));
        assertAwsError("InvalidGroup.NotFound", 400, () -> ownerEc2.describeSecurityGroups(
                request -> request.groupIds(group)));
        assertFalse(ids(ownerEc2.describeNetworkInterfaces()).contains(own.networkInterfaceId()));
        assertFalse(groupIds(ownerEc2.describeSecurityGroups()).contains(group));
    }

    @Test
    void aMemberDoesNotSeeTheOwnersInterfacesAndGroupsInTheSharedVpc() {
        Network network = network("10.90", false);
        share(network);
        String ownersGroup = group(ownerEc2, network.vpc());
        NetworkInterface owners = ownerEc2.createNetworkInterface(request -> request.subnetId(network.shared())
                .groups(ownersGroup)).networkInterface();
        cleanup.register(() -> ownerEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(owners.networkInterfaceId())));

        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> memberEc2.describeNetworkInterfaces(
                request -> request.networkInterfaceIds(owners.networkInterfaceId())));
        assertAwsError("InvalidGroup.NotFound", 400, () -> memberEc2.describeSecurityGroups(
                request -> request.groupIds(ownersGroup)));
    }

    @Test
    void theOwnerCannotChangeOrDeleteWhatAMemberMadeAndItStaysAsItWas() {
        Network network = network("10.89", false);
        share(network);
        Held held = memberHolds(network);

        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> ownerEc2.deleteNetworkInterface(
                request -> request.networkInterfaceId(held.standalone())));
        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> ownerEc2.modifyNetworkInterfaceAttribute(
                request -> request.networkInterfaceId(held.standalone()).description(value -> value.value("taken"))));
        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> ownerEc2.createTags(request -> request
                .resources(held.standalone()).tags(Tag.builder().key("owners").value("x").build())));
        assertAwsError("InvalidGroup.NotFound", 400, () -> ownerEc2.createTags(request -> request
                .resources(held.group()).tags(Tag.builder().key("owners").value("x").build())));
        assertAwsError("InvalidGroup.NotFound", 400, () -> ownerEc2.authorizeSecurityGroupIngress(request -> request
                .groupId(held.group()).ipPermissions(IpPermission.builder().ipProtocol("tcp").fromPort(22).toPort(22)
                        .ipRanges(IpRange.builder().cidrIp("10.0.0.0/8").build()).build())));
        assertAwsError("InvalidGroup.NotFound", 400, () -> ownerEc2.deleteSecurityGroup(request -> request
                .groupId(held.group())));

        NetworkInterface standalone = memberEc2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(held.standalone())).networkInterfaces().getFirst();
        assertEquals(Set.of(HIDDEN.key()), tagKeys(standalone.tagSet()));
        assertEquals("members", standalone.description());
        SecurityGroup group = memberEc2.describeSecurityGroups(request -> request.groupIds(held.group()))
                .securityGroups().getFirst();
        assertEquals(Set.of(HIDDEN.key()), tagKeys(group.tags()));
        assertTrue(group.ipPermissions().isEmpty());
    }

    /**
     * A security group of the member's in the shared VPC, a standalone interface and an instance in the shared subnet,
     * each tagged with a key the owner has no part in.
     */
    private Held memberHolds(Network network) {
        String group = group(memberEc2, network.vpc());
        NetworkInterface standalone = memberEc2.createNetworkInterface(request -> request.subnetId(network.shared())
                .groups(group).description("members")).networkInterface();
        cleanup.register(() -> memberEc2.deleteNetworkInterface(request -> request
                .networkInterfaceId(standalone.networkInterfaceId())));
        Instance instance = memberEc2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t2.micro").minCount(1).maxCount(1).subnetId(network.shared())
                .securityGroupIds(group)).instances().getFirst();
        cleanup.register(() -> memberEc2.terminateInstances(request -> request.instanceIds(instance.instanceId())));
        String ofInstance = instance.networkInterfaces().getFirst().networkInterfaceId();
        memberEc2.createTags(request -> request.resources(group, standalone.networkInterfaceId(), ofInstance)
                .tags(HIDDEN));
        return new Held(group, standalone.networkInterfaceId(), ofInstance);
    }

    private static Set<String> ids(DescribeNetworkInterfacesResponse response) {
        return response.networkInterfaces().stream().map(NetworkInterface::networkInterfaceId)
                .collect(Collectors.toSet());
    }

    private static Set<String> groupIds(DescribeSecurityGroupsResponse response) {
        return response.securityGroups().stream().map(SecurityGroup::groupId).collect(Collectors.toSet());
    }

    private static Set<String> tagKeys(List<Tag> tags) {
        return tags.stream().map(Tag::key).collect(Collectors.toSet());
    }

    /** What the member holds in the shared network: its group, a standalone interface and an instance's interface. */
    private record Held(String group, String standalone, String ofInstance) {
    }
}
