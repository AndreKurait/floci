package io.floci.aws.services.ec2;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupVpcAssociationsResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.SecurityGroupForVpc;
import software.amazon.awssdk.services.ec2.model.SecurityGroupVpcAssociation;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Security groups used in other VPCs than their own, through the AWS SDK. */
@QuarkusTest
class Ec2SecurityGroupVpcAssociationIntegrationTest {

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final Ec2Client ec2 = account.client(Ec2Client.builder(), Region.US_WEST_2);
    private String home;
    private String other;
    private String group;

    @BeforeEach
    void aGroupAndTwoVpcs() {
        home = vpc("10.96.0.0/16");
        other = vpc("10.97.0.0/16");
        group = group(home, "shared");
    }

    @Test
    void anAssociatedGroupIsUsedInTheOtherVpcUntilItIsDisassociated() {
        String subnet = subnet(other, "10.97.1.0/24");
        String local = group(other, "local");
        assertError("InvalidGroup.NotFound", () -> network(subnet, group));
        assertError("InvalidParameter", () -> launch(subnet, group));
        assertError("InvalidGroup.NotFound", () -> letIn(local, group));
        assertFalse(usableIn(other).contains(group));

        assertEquals("associating", ec2.associateSecurityGroupVpc(request -> request.groupId(group).vpcId(other))
                .stateAsString());
        SecurityGroupVpcAssociation made = associations().getFirst();
        assertEquals(SecurityGroupVpcAssociation.builder().groupId(group).groupOwnerId(account.id()).vpcId(other)
                .vpcOwnerId(account.id()).state("associated").build(), made);
        assertTrue(usableIn(other).contains(group));
        assertEquals(home, ec2.describeSecurityGroups(request -> request.groupIds(group)).securityGroups()
                .getFirst().vpcId());
        letIn(local, group);
        letIn(group, local);

        String network = network(subnet, group);
        assertInUse();
        ec2.modifyNetworkInterfaceAttribute(request -> request.networkInterfaceId(network).groups(local));
        String instance = launch(subnet, group);
        assertInUse();
        ec2.modifyInstanceAttribute(request -> request.instanceId(instance).groups(local));
        assertEquals(List.of(local), ec2.describeInstances(request -> request.instanceIds(instance)).reservations()
                .getFirst().instances().getFirst().securityGroups().stream().map(GroupIdentifier::groupId).toList());
        assertError("DependencyViolation", () -> ec2.deleteSecurityGroup(request -> request.groupId(group)));

        assertEquals("disassociating", ec2.disassociateSecurityGroupVpc(request -> request.groupId(group)
                .vpcId(other)).stateAsString());
        assertEquals(List.of(), associations());
        assertError("InvalidGroup.NotFound", () -> ec2.modifyInstanceAttribute(request -> request
                .instanceId(instance).groups(group)));
        assertError("InvalidGroup.NotFound", () -> ec2.modifyNetworkInterfaceAttribute(request -> request
                .networkInterfaceId(network).groups(group)));
        assertError("InvalidAssociationID.NotFound", () -> ec2.disassociateSecurityGroupVpc(request -> request
                .groupId(group).vpcId(other)));
    }

    /** What the group is used for in its own VPC does not keep the association. */
    @Test
    void theUseInTheGroupsOwnVpcDoesNotCount() {
        network(subnet(home, "10.96.1.0/24"), group);
        ec2.associateSecurityGroupVpc(request -> request.groupId(group).vpcId(other));
        assertError("DependencyViolation", () -> ec2.deleteVpc(request -> request.vpcId(other)));
        ec2.disassociateSecurityGroupVpc(request -> request.groupId(group).vpcId(other));
    }

    @Test
    void whatCannotBeAssociatedIsRefused() {
        String reserved = ec2.describeSecurityGroups(request -> request.filters(filter("vpc-id", home),
                filter("group-name", "default"))).securityGroups().getFirst().groupId();
        String defaultVpc = ec2.describeVpcs(request -> request.filters(filter("is-default", "true"))).vpcs()
                .getFirst().vpcId();
        assertRefused("InvalidParameterValue", reserved, other);
        assertRefused("InvalidParameterValue", group, defaultVpc);
        assertRefused("Resource.AlreadyAssociated", group, home);
        assertRefused("InvalidGroup.NotFound", "sg-0123456789abcdef0", other);
        assertRefused("InvalidVpcID.NotFound", group, "vpc-0123456789abcdef0");
        assertRefused("MissingParameter", null, other);
        assertRefused("MissingParameter", group, null);
        assertError("DryRunOperation", () -> ec2.associateSecurityGroupVpc(request -> request.groupId(group)
                .vpcId(other).dryRun(true)));
        assertEquals(List.of(), associations());

        ec2.associateSecurityGroupVpc(request -> request.groupId(group).vpcId(other));
        assertRefused("Resource.AlreadyAssociated", group, other);
        assertError("DryRunOperation", () -> ec2.disassociateSecurityGroupVpc(request -> request.groupId(group)
                .vpcId(other).dryRun(true)));
        assertEquals(1, associations().size());
        ec2.disassociateSecurityGroupVpc(request -> request.groupId(group).vpcId(other));
    }

    @Test
    void theAssociationsAreListedByFilterAndInPages() {
        List<String> groups = Stream.of("first", "second", "third").map(name -> group(home, name)).toList();
        List<String> vpcs = List.of(other, vpc("10.98.0.0/16"));
        for (String each : groups) {
            for (String vpc : vpcs) {
                ec2.associateSecurityGroupVpc(request -> request.groupId(each).vpcId(vpc));
            }
        }
        assertEquals(6, associations(filter("group-owner-id", account.id()), filter("state", "associated")).size());
        assertEquals(2, associations(filter("group-id", groups.getFirst())).size());
        assertEquals(3, associations(filter("vpc-id", other), filter("vpc-owner-id", account.id())).size());
        assertEquals(List.of(), associations(filter("state", "disassociated")));
        assertError("InvalidParameterValue", () -> associations(filter("owner", account.id())));

        DescribeSecurityGroupVpcAssociationsResponse first = ec2.describeSecurityGroupVpcAssociations(request ->
                request.maxResults(5));
        DescribeSecurityGroupVpcAssociationsResponse second = ec2.describeSecurityGroupVpcAssociations(request ->
                request.maxResults(5).nextToken(first.nextToken()));
        assertEquals(associations(), Stream.of(first, second).flatMap(page -> page.securityGroupVpcAssociations()
                .stream()).toList());
        assertEquals(1, second.securityGroupVpcAssociations().size());
        assertNull(second.nextToken());
        assertError("InvalidParameterValue", () -> ec2.describeSecurityGroupVpcAssociations(request ->
                request.maxResults(4)));
        assertError("InvalidParameterValue", () -> ec2.describeSecurityGroupVpcAssociations(request ->
                request.nextToken("none")));
    }

    private void assertInUse() {
        assertError("DependencyViolation", () -> ec2.disassociateSecurityGroupVpc(request -> request.groupId(group)
                .vpcId(other)));
    }

    private void assertRefused(String code, String groupId, String vpcId) {
        assertError(code, () -> ec2.associateSecurityGroupVpc(request -> request.groupId(groupId).vpcId(vpcId)));
    }

    private String vpc(String cidrBlock) {
        return ec2.createVpc(request -> request.cidrBlock(cidrBlock)).vpc().vpcId();
    }

    private String subnet(String vpc, String cidrBlock) {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidrBlock)).subnet().subnetId();
    }

    private String group(String vpc, String name) {
        return ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name).description(name))
                .groupId();
    }

    private void letIn(String to, String from) {
        ec2.authorizeSecurityGroupIngress(request -> request.groupId(to).ipPermissions(permission -> permission
                .ipProtocol("tcp").fromPort(443).toPort(443).userIdGroupPairs(pair -> pair.groupId(from))));
    }

    private String network(String subnet, String groupId) {
        return ec2.createNetworkInterface(request -> request.subnetId(subnet).groups(groupId))
                .networkInterface().networkInterfaceId();
    }

    private String launch(String subnet, String groupId) {
        return ec2.runInstances(request -> request.imageId("ami-12345678").minCount(1).maxCount(1)
                .subnetId(subnet).securityGroupIds(groupId)).instances().getFirst().instanceId();
    }

    private List<String> usableIn(String vpc) {
        return ec2.getSecurityGroupsForVpc(request -> request.vpcId(vpc)).securityGroupForVpcs().stream()
                .map(SecurityGroupForVpc::groupId).toList();
    }

    private List<SecurityGroupVpcAssociation> associations(Filter... filters) {
        return ec2.describeSecurityGroupVpcAssociations(request -> request.filters(filters))
                .securityGroupVpcAssociations();
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private static void assertError(String code, Runnable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode());
    }
}
