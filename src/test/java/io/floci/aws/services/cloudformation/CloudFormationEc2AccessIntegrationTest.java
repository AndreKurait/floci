package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.IamInstanceProfile;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import software.amazon.awssdk.services.ec2.model.VolumeState;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.Ec2Ipv6Fixtures.subnetPrefix;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** A stack does to EC2's resources only what whoever runs it may do to them directly. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2AccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String AUTHORIZE = "ec2:AuthorizeSecurityGroupIngress";
    private static final String REVOKE = "ec2:RevokeSecurityGroupIngress";
    private static final String CREATE_GROUP = allow("ec2:CreateSecurityGroup", "ec2:CreateTags");
    private static final String RULE = "{\"IpProtocol\":\"tcp\",\"FromPort\":443,\"ToPort\":443,\"CidrIp\":\"";
    private static final String OPEN = "[" + RULE + "%s\"}]";

    private Ec2Client ec2;

    @BeforeEach
    void client() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aGroupIsOpenedOnlyAsItsCallerMayOpenIt() {
        String open = group("SecurityGroupIngress", "10.0.0.0/8");
        String delete = "ec2:DeleteSecurityGroup";
        assertCreateRefused(caller(STACKS_ONLY), open, "ec2:CreateSecurityGroup", "");
        deleteStack(root);
        // Refused before the group is made, so nothing is left to delete.
        assertCreateRefused(caller(STACKS_ONLY, CREATE_GROUP), open, AUTHORIZE, "security-group/*");
        deleteStack(root);
        String closed = group("SecurityGroupEgress", "10.0.0.0/8");
        String revokeDefault = "ec2:RevokeSecurityGroupEgress";
        assertCreateRefused(caller(STACKS_ONLY, CREATE_GROUP, allow("ec2:AuthorizeSecurityGroupEgress", delete)),
                closed, revokeDefault, "security-group/sg-");
        deleteStack(root);
        assertCreateRefusedAndKept(caller(STACKS_ONLY, CREATE_GROUP, allow("ec2:AuthorizeSecurityGroupEgress")),
                closed, revokeDefault, delete);
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, CREATE_GROUP, tagged("Allow", AUTHORIZE, "aws:ResourceTag/team",
                "red")), open, "CREATE_COMPLETE");
        String id = ec2.describeSecurityGroups(request -> request.filters(filter("tag:team", "red")))
                .securityGroups().getFirst().groupId();

        String moved = group("SecurityGroupIngress", "172.16.0.0/12");
        assertUpdateRefused(moved, REVOKE, allow(AUTHORIZE));
        assertUpdateRefused(moved, AUTHORIZE, allow(REVOKE));
        assertUpdateRefused(moved, AUTHORIZE, allow(REVOKE, AUTHORIZE),
                tagged("Deny", AUTHORIZE, "ec2:ResourceTag/team", "red"));
        assertUpdateRefused(moved, AUTHORIZE, allow(REVOKE), tagged("Allow", AUTHORIZE, "ec2:ResourceTag/cost", "1"));
        assertEquals(Set.of("10.0.0.0/8"), sources(id, false));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(REVOKE, AUTHORIZE)), moved, "UPDATE_COMPLETE");
        assertEquals(Set.of("172.16.0.0/12"), sources(id, false));

        assertDeleteRefused(delete, tagged("Allow", delete, "aws:ResourceTag/cost", "1"));
        assertDeleteRefused(delete, allow(delete), statement("Deny", delete, arn("security-group/" + id)));
        deleteStack(caller(STACKS_ONLY, allow(delete)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ingress", "Egress"})
    void aRollbackOpensAndClosesAGroupOnlyAsItsCallerMay(String direction) {
        boolean egress = "Egress".equals(direction);
        String authorize = "ec2:AuthorizeSecurityGroup" + direction;
        String revoke = "ec2:RevokeSecurityGroup" + direction;
        String one = group("SecurityGroup" + direction, "10.0.0.0/8");
        String two = group("SecurityGroup" + direction, "10.0.0.0/8\"}," + RULE + "172.16.0.0/12");
        deploy("CreateStack", root, two, "CREATE_COMPLETE");
        String id = ec2.describeSecurityGroups(request -> request.filters(filter("tag:team", "red")))
                .securityGroups().getFirst().groupId();

        // An update that is refused itself changed nothing, so its rollback needs nothing.
        for (String allowed : List.of(revoke, authorize)) {
            deploy("UpdateStack", caller(STACKS_ONLY, allow(allowed)),
                    group("SecurityGroup" + direction, "192.168.0.0/16"), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Set.of("10.0.0.0/8", "172.16.0.0/12"), sources(id, egress));
        }

        assertUndoRefused(caller(STACKS_ONLY, allow(revoke)), one, authorize);
        assertEquals(Set.of("10.0.0.0/8"), sources(id, egress));
        continueRollback(caller(STACKS_ONLY, allow(authorize)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of("10.0.0.0/8", "172.16.0.0/12"), sources(id, egress));

        deploy("UpdateStack", root, one, "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, allow(authorize)), two, revoke);
        assertEquals(Set.of("10.0.0.0/8", "172.16.0.0/12"), sources(id, egress));
        continueRollback(caller(STACKS_ONLY, allow(revoke)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of("10.0.0.0/8"), sources(id, egress));
    }

    /** A rule lets traffic in or out of a group that another stack may have made: it is asked for on that group. */
    @ParameterizedTest
    @ValueSource(strings = {"Ingress", "Egress"})
    void aRuleIsMadeAndRevokedOnlyOnAGroupItsCallerMayChange(String direction) {
        boolean egress = "Egress".equals(direction);
        String authorize = "ec2:AuthorizeSecurityGroup" + direction;
        String revoke = "ec2:RevokeSecurityGroup" + direction;
        String id = ec2.createSecurityGroup(request -> request.groupName("shared-" + suffix).description("shared"))
                .groupId();
        String type = "AWS::EC2::SecurityGroup" + direction;
        String rule = "\"GroupId\":\"" + id + "\",\"IpProtocol\":\"tcp\",\"FromPort\":443,\"ToPort\":443,\"CidrIp\":";

        assertCreateRefused(caller(STACKS_ONLY, allow(authorize), statement("Deny", authorize,
                arn("security-group/" + id))), resource(type, rule + "\"10.1.0.0/16\""), authorize, id);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(authorize)), resource(type, rule + "\"10.1.0.0/16\""),
                "CREATE_COMPLETE");

        String moved = resource(type, rule + "\"10.2.0.0/16\"");
        assertUpdateRefused(moved, authorize, allow(revoke));
        assertEquals(Set.of("10.1.0.0/16"), sources(id, egress));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(authorize, revoke)), moved, "UPDATE_COMPLETE");
        assertEquals(Set.of("10.2.0.0/16"), sources(id, egress));

        assertDeleteRefused(revoke, statement("Allow", revoke, arn("security-group/sg-0123456789abcdef0")));
        deleteStack(caller(STACKS_ONLY, statement("Allow", revoke, arn("security-group/" + id))));
        assertEquals(Set.of(), sources(id, egress));
    }

    /**
     * The rule that an update replaces goes after it, and the one that a rolled back update made goes with the
     * rollback: either is asked for on its group and stays where it may not be revoked.
     */
    @ParameterizedTest
    @ValueSource(strings = {"Ingress", "Egress"})
    void aRuleThatAnUpdateLeavesStaysWhereItMayNotBeRevoked(String direction) {
        boolean egress = "Egress".equals(direction);
        String authorize = "ec2:AuthorizeSecurityGroup" + direction;
        String revoke = "ec2:RevokeSecurityGroup" + direction;
        String id = ec2.createSecurityGroup(request -> request.groupName("shared-" + suffix).description("shared"))
                .groupId();
        String rule = resource("AWS::EC2::SecurityGroup" + direction, "\"GroupId\":\"" + id
                + "\",\"IpProtocol\":\"tcp\",\"FromPort\":443,\"ToPort\":443,\"CidrIp\":\"10.%d.0.0/16\"");
        String notHere = statement("Deny", revoke, arn("security-group/" + id));
        deploy("CreateStack", caller(STACKS_ONLY, allow(authorize)), rule.formatted(1), "CREATE_COMPLETE");

        deploy("UpdateStack", deployer(allow(authorize)), rule.formatted(2), "UPDATE_COMPLETE");
        assertLeft(revoke);
        assertEquals(Set.of("10.1.0.0/16", "10.2.0.0/16"), sources(id, egress));
        deploy("UpdateStack", deployer(allow(authorize, revoke), notHere), rule.formatted(3), "UPDATE_COMPLETE");
        assertLeft(revoke);
        assertEquals(Set.of("10.1.0.0/16", "10.2.0.0/16", "10.3.0.0/16"), sources(id, egress));

        deploy("UpdateStack", deployer(allow(authorize, revoke), notHere), failingAfter("Resource", rule.formatted(4)),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of("10.1.0.0/16", "10.2.0.0/16", "10.3.0.0/16", "10.4.0.0/16"), sources(id, egress));
        deleteStack(caller(STACKS_ONLY, allow(revoke)));
        assertEquals(Set.of("10.1.0.0/16", "10.2.0.0/16"), sources(id, egress));
    }

    /** Each has the rule that the other one had, so none is left to revoke and no delete is reported. */
    @ParameterizedTest
    @ValueSource(strings = {"Ingress", "Egress"})
    void twoRulesThatChangePlacesTakeNoRightToRevoke(String direction) {
        boolean egress = "Egress".equals(direction);
        String id = ec2.createSecurityGroup(request -> request.groupName("shared-" + suffix).description("shared"))
                .groupId();
        String rule = """
                {"Type": "AWS::EC2::SecurityGroup%s", "Properties": {"GroupId": "%s", "IpProtocol": "tcp",
                  "FromPort": 443, "ToPort": 443, "CidrIp": "10.%%d.0.0/16"}}""".formatted(direction, id);
        String rules = "{\"Resources\": {\"First\": " + rule + ", \"Second\": " + rule + "}}";
        Map<String, String> caller = caller(STACKS_ONLY, allow("ec2:AuthorizeSecurityGroup" + direction));
        deploy("CreateStack", caller, rules.formatted(1, 2), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, rules.formatted(2, 1), "UPDATE_COMPLETE");
        assertThat(stackEvents(), not(containsString("DELETE_")));
        assertEquals(Set.of("10.1.0.0/16", "10.2.0.0/16"), sources(id, egress));
        deleteStack(root);
        assertEquals(Set.of(), sources(id, egress));
    }

    /** The last update left the resource's other rule behind, as its caller may not revoke it. */
    private void assertLeft(String revoke) {
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + revoke));
    }

    /** The group's first separate egress rule takes the place of the default one, which is revoked on the group too. */
    @Test
    void aSeparateEgressRuleIsMadeOnlyWhereItsCallerMayRevokeTheDefault() {
        String authorize = "ec2:AuthorizeSecurityGroupEgress";
        String revoke = "ec2:RevokeSecurityGroupEgress";
        String template = """
                {"Resources": {
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"GroupName": "apart-%s",
                    "GroupDescription": "apart"}},
                  "Rule": {"Type": "AWS::EC2::SecurityGroupEgress", "Properties": {"GroupId": {"Ref": "Group"},
                    "IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "10.3.0.0/16"}}}}""".formatted(suffix);

        // May delete the group too, so that the stack takes it away again when the rule is refused.
        assertCreateRefused(caller(STACKS_ONLY, CREATE_GROUP, allow(authorize, "ec2:DeleteSecurityGroup")), template,
                revoke, "security-group/sg-");
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, CREATE_GROUP, allow(authorize, revoke)), template, "CREATE_COMPLETE");
        String id = ec2.describeSecurityGroups(request -> request.filters(filter("group-name", "apart-" + suffix)))
                .securityGroups().getFirst().groupId();
        assertEquals(Set.of("10.3.0.0/16"), sources(id, true));
        deleteStack(root);
    }

    /** The first inline egress rule takes the place of the default one, which a rollback of the update leaves away. */
    @Test
    void theFirstInlineEgressRuleIsDeclaredOnlyByWhoMayRevokeTheDefault() {
        String authorize = "ec2:AuthorizeSecurityGroupEgress";
        String revoke = "ec2:RevokeSecurityGroupEgress";
        String group = "\"GroupName\":\"first-" + suffix + "\",\"GroupDescription\":\"first\"";
        String declared = resource("AWS::EC2::SecurityGroup", group + ",\"SecurityGroupEgress\":[{"
                + "\"IpProtocol\":\"tcp\",\"FromPort\":443,\"ToPort\":443,\"CidrIp\":\"10.4.0.0/16\"}]");
        deploy("CreateStack", root, resource("AWS::EC2::SecurityGroup", group), "CREATE_COMPLETE");
        String id = ec2.describeSecurityGroups(request -> request.filters(filter("group-name", "first-" + suffix)))
                .securityGroups().getFirst().groupId();

        assertUpdateRefused(declared, revoke, allow(authorize));
        assertEquals(Set.of("0.0.0.0/0"), egressSources(id));

        assertUpdateRefused(declared, authorize, allow(revoke));
        assertEquals(Set.of("0.0.0.0/0"), egressSources(id));

        deploy("UpdateStack", caller(STACKS_ONLY, allow(authorize), allow(revoke)), failingAfter("Resource", declared),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(), egressSources(id));
        deleteStack(root);
    }

    /** Of two sources that are groups, neither has a CIDR the rules could be told apart by. */
    @Test
    void aRuleTakesAnotherSourceGroupAndLosesTheOldOneOnlyWhereThatMayBeRevoked() {
        List<String> groups = Stream.of("shared-", "first-", "second-").map(name -> ec2.createSecurityGroup(
                request -> request.groupName(name + suffix).description("shared")).groupId()).toList();
        String rule = resource("AWS::EC2::SecurityGroupIngress", "\"GroupId\":\"" + groups.getFirst()
                + "\",\"IpProtocol\":\"tcp\",\"FromPort\":443,\"ToPort\":443,\"SourceSecurityGroupId\":\"%s\"");
        deploy("CreateStack", caller(STACKS_ONLY, allow(AUTHORIZE)), rule.formatted(groups.get(1)), "CREATE_COMPLETE");

        deploy("UpdateStack", deployer(allow(AUTHORIZE, REVOKE), statement("Deny", REVOKE,
                arn("security-group/" + groups.getFirst()))), rule.formatted(groups.get(2)), "UPDATE_COMPLETE");
        assertLeft(REVOKE);
        assertEquals(Set.of(groups.get(1), groups.get(2)), sourceGroups(groups.getFirst()));
        deploy("UpdateStack", deployer(allow(AUTHORIZE, REVOKE)), rule.formatted(groups.getFirst()), "UPDATE_COMPLETE");
        assertEquals(Set.of(groups.get(1), groups.getFirst()), sourceGroups(groups.getFirst()));
        deleteStack(root);
    }

    private Set<String> sourceGroups(String group) {
        return ec2.describeSecurityGroupRules(request -> request.filters(filter("group-id", group)))
                .securityGroupRules().stream().filter(made -> !made.isEgress())
                .map(made -> made.referencedGroupInfo().groupId()).collect(Collectors.toSet());
    }

    @Test
    void anAssociationIsTakenApartOnlyByWhoMayDoItToWhatItLinks() {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.8.0.0/16")).vpc().vpcId();
        String subnet = subnet(vpc, "10.8.1.0/24", "us-east-1a");
        String table = ec2.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        assertDeletedOnlyByWhoMay("ec2:DisassociateRouteTable", resource("AWS::EC2::SubnetRouteTableAssociation",
                "\"RouteTableId\":\"" + table + "\",\"SubnetId\":\"" + subnet + "\""), "route-table/" + table,
                "subnet/" + subnet);
        String gateway = internetGateway(vpc);
        assertDeletedOnlyByWhoMay("ec2:DisassociateRouteTable", resource("AWS::EC2::GatewayRouteTableAssociation",
                "\"RouteTableId\":\"" + table + "\",\"GatewayId\":\"" + gateway + "\""), "route-table/" + table,
                "internet-gateway/" + gateway);
        assertDeletedOnlyByWhoMay("ec2:DisassociateVpcCidrBlock", resource("AWS::EC2::VPCCidrBlock",
                "\"VpcId\":\"" + vpc + "\",\"CidrBlock\":\"10.9.0.0/16\""), "vpc/" + vpc);
        String block = ec2.associateVpcCidrBlock(request -> request.vpcId(vpc).amazonProvidedIpv6CidrBlock(true))
                .ipv6CidrBlockAssociation().ipv6CidrBlock();
        assertDeletedOnlyByWhoMay("ec2:DisassociateSubnetCidrBlock", resource("AWS::EC2::SubnetCidrBlock",
                "\"SubnetId\":\"" + subnet + "\",\"Ipv6CidrBlock\":\"" + block.replace("/56", "/64") + "\""),
                "subnet/" + subnet);
        String address = ec2.allocateAddress(request -> request.domain("vpc")).allocationId();
        String card = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        assertDeletedOnlyByWhoMay("ec2:DisassociateAddress", resource("AWS::EC2::EIPAssociation",
                "\"AllocationId\":\"" + address + "\",\"NetworkInterfaceId\":\"" + card + "\""),
                "elastic-ip/" + address, "network-interface/" + card);
    }

    @Test
    void anAddressOnAnInstanceIsReleasedOnlyByWhoMayTakeItOff() {
        String release = "ec2:ReleaseAddress";
        String disassociate = "ec2:DisassociateAddress";
        String instance = instance();
        deploy("CreateStack", root, resource("AWS::EC2::EIP", "\"InstanceId\":\"" + instance + "\""),
                "CREATE_COMPLETE");
        Address address = ec2.describeAddresses(request -> request.filters(filter("instance-id", instance)))
                .addresses().getFirst();

        assertDeleteRefused(disassociate, allow(release));
        for (String linked : List.of("elastic-ip/" + address.allocationId(),
                "network-interface/" + address.networkInterfaceId())) {
            assertDeleteRefused(disassociate, allow(release, disassociate),
                    statement("Deny", disassociate, arn(linked)));
            assertThat(stackEvents(), containsString("on resource: " + arn(linked)));
        }
        assertEquals(address, ec2.describeAddresses(request -> request.allocationIds(address.allocationId()))
                .addresses().getFirst());

        deleteStack(deployer(allow(release),
                statement("Allow", disassociate, arn("elastic-ip/" + address.allocationId())),
                statement("Allow", disassociate, arn("network-interface/" + address.networkInterfaceId()))));
        assertEquals(List.of(), ec2.describeAddresses(request -> request.filters(filter("instance-id", instance)))
                .addresses());
    }

    /** EC2 names an instance's profile by an association, so what the stack asks for says which instance it is on. */
    @Test
    void anInstancesProfileIsChangedOnlyByWhoMayChangeItThere() {
        Stream.of("first", "second").forEach(this::instanceProfile);
        deploy("CreateStack", root, instanceWith("first"), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();

        assertProfileChanged(id, "ec2:ReplaceIamInstanceProfileAssociation", "first", "second");
        assertProfileChanged(id, "ec2:DisassociateIamInstanceProfile", "second", null);
        assertProfileChanged(id, "ec2:AssociateIamInstanceProfile", null, "first");
    }

    /** Putting a dropped profile back is a request of its own, on the instance that has none by then. */
    @Test
    void aDroppedProfileIsPutBackOnlyByWhoMayAssociateItThere() {
        assertProfileUndone("ec2:DisassociateIamInstanceProfile", "ec2:AssociateIamInstanceProfile", "first", null);
    }

    /** Taking a first profile away again is a request of its own too. */
    @Test
    void aFirstProfileIsTakenAwayOnlyByWhoMayDisassociateItThere() {
        assertProfileUndone("ec2:AssociateIamInstanceProfile", "ec2:DisassociateIamInstanceProfile", null, "first");
    }

    /** Putting a replaced profile back names the profile from before, on the association that the update made. */
    @Test
    void aReplacedProfileIsPutBackOnlyByWhoMayGiveItAgain() {
        Stream.of("first", "second").forEach(this::instanceProfile);
        deploy("CreateStack", root, instanceWith("first"), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String replace = statement("Allow", "ec2:ReplaceIamInstanceProfileAssociation", arn("instance/" + id));
        String second = replace.substring(0, replace.length() - 1)
                + ",\"Condition\":{\"ArnLike\":{\"ec2:NewInstanceProfile\":"
                + "\"arn:aws:iam::*:instance-profile/second-*\"}}}";

        deploy("UpdateStack", deployer(second, allow("iam:PassRole")), thenFailing(instanceWith("second")),
                "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: "
                + "ec2:ReplaceIamInstanceProfileAssociation on resource: " + arn("instance/" + id)));
        assertEquals("second-" + suffix, profile(id));

        cfn("ContinueUpdateRollback", deployer(replace, allow("iam:PassRole"))).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals("first-" + suffix, profile(id));
    }

    /** What a termination does to a volume is an attribute of its instance, and so is putting it back. */
    @Test
    void aVolumeIsKeptOrDeletedWithItsInstanceOnlyByWhoMayModifyThat() {
        String template = resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"BlockDeviceMappings\":"
                + "[{\"DeviceName\":\"/dev/sdf\",\"Ebs\":{\"VolumeSize\":8,\"DeleteOnTermination\":%s}}]");
        String modify = "ec2:ModifyInstanceAttribute";
        deploy("CreateStack", root, template.formatted(true), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String on = arn("instance/" + id);

        assertUpdateRefused(template.formatted(false), modify, allow("ec2:*"), statement("Deny", modify, on));
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("on resource: " + on));
        assertTrue(deletedWith(id));
        deploy("UpdateStack", deployer(statement("Allow", modify, on)), thenFailing(template.formatted(false)),
                "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(deletedWith(id));
        deploy("UpdateStack", deployer(statement("Allow", modify, on)), template.formatted(false), "UPDATE_COMPLETE");
        assertFalse(deletedWith(id));
        deleteStack(root);
    }

    private boolean deletedWith(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId)).reservations().getFirst().instances()
                .getFirst().blockDeviceMappings().stream().filter(device -> "/dev/sdf".equals(device.deviceName()))
                .findFirst().orElseThrow().ebs().deleteOnTermination();
    }

    /** The template with a topic that nobody may make here, once its resource is there. */
    private static String thenFailing(String template) {
        return template.replace("\"Resources\":{", "\"Resources\":{\"Later\":{"
                + "\"Type\":\"AWS::SNS::Topic\",\"DependsOn\":\"Resource\"},");
    }

    /** The rollback of the update that {@code change} makes needs {@code undo} on the instance. */
    private void assertProfileUndone(String change, String undo, String from, String to) {
        instanceProfile("first");
        deploy("CreateStack", root, instanceWith(from), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String on = arn("instance/" + id);

        deploy("UpdateStack", deployer(statement("Allow", change, on), allow(undo, "iam:PassRole"),
                statement("Deny", undo, on)), thenFailing(instanceWith(to)), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + undo + " on resource: " + on));
        assertEquals(to == null ? null : to + "-" + suffix, profile(id));

        cfn("ContinueUpdateRollback", deployer(statement("Allow", undo, on), allow("iam:PassRole"))).when()
                .post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(from == null ? null : from + "-" + suffix, profile(id));
    }

    /** User data changes on a stopped instance only, so the update stops the instance and starts it again. */
    @Test
    void anInstanceIsRestartedForItsUserDataOnlyByWhoMayStopAndStartIt() {
        String template = resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"UserData\":\"%s\"");
        String first = "Zmlyc3Q=";
        String second = "c2Vjb25k";
        deploy("CreateStack", root, template.formatted(first), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String on = arn("instance/" + id);
        String modify = "ec2:ModifyInstanceAttribute";

        for (String asked : List.of("ec2:StopInstances", "ec2:StartInstances")) {
            assertUpdateRefused(template.formatted(second), asked,
                    allow(modify, "ec2:StopInstances", "ec2:StartInstances"), statement("Deny", asked, on));
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("on resource: " + on));
            assertEquals(first, userData(id));
        }
        deploy("UpdateStack", deployer(statement("Allow", modify, on), statement("Allow", "ec2:StopInstances", on),
                statement("Allow", "ec2:StartInstances", on)), template.formatted(second), "UPDATE_COMPLETE");
        assertEquals(second, userData(id));
        // One that is stopped already is neither stopped nor started.
        ec2.stopInstances(request -> request.instanceIds(id));
        deploy("UpdateStack", deployer(statement("Allow", modify, on)), template.formatted(first), "UPDATE_COMPLETE");
        assertEquals(first, userData(id));
        deleteStack(root);
    }

    @Test
    void anInstanceIsNamedOtherwiseAndNamedBackOnlyByWhoMayChangeAndRestartIt() {
        String template = resource("AWS::EC2::Instance",
                "\"ImageId\":\"ami-12345678\",\"PrivateDnsNameOptions\":{\"HostnameType\":\"%s\"}");
        String byId = template.formatted("resource-name");
        deploy("CreateStack", root, template.formatted("ip-name"), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String on = arn("instance/" + id);
        List<String> actions = List.of("ec2:ModifyPrivateDnsNameOptions", "ec2:StopInstances", "ec2:StartInstances");
        String[] onIt = actions.stream().map(action -> statement("Allow", action, on)).toArray(String[]::new);

        for (String asked : actions) {
            assertUpdateRefused(byId, asked, allow(actions.toArray(String[]::new)), statement("Deny", asked, on));
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("on resource: " + on));
            assertEquals("ip-name", hostnameType(id));
        }
        deploy("UpdateStack", deployer(onIt), failingAfter("Resource", byId), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("ip-name", hostnameType(id));
        deploy("UpdateStack", deployer(onIt), byId, "UPDATE_COMPLETE");
        assertEquals("resource-name", hostnameType(id));
        deleteStack(root);
    }

    @Test
    void anInstanceIsPlacedOtherwiseAndPutBackOnlyByWhoMayPlaceAndRestartIt() {
        String template = resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"Tenancy\":\"%s\"");
        String dedicated = template.formatted("dedicated");
        deploy("CreateStack", root, template.formatted("default"), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String on = arn("instance/" + id);
        List<String> actions = List.of("ec2:ModifyInstancePlacement", "ec2:StopInstances", "ec2:StartInstances");
        String[] onIt = actions.stream().map(action -> statement("Allow", action, on)).toArray(String[]::new);

        for (String asked : actions) {
            assertUpdateRefused(dedicated, asked, allow(actions.toArray(String[]::new)), statement("Deny", asked, on));
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("on resource: " + on));
            assertEquals("default", tenancy(id));
        }
        deploy("UpdateStack", deployer(onIt), failingAfter("Resource", dedicated), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("default", tenancy(id));
        deploy("UpdateStack", deployer(onIt), dedicated, "UPDATE_COMPLETE");
        assertEquals("dedicated", tenancy(id));
        deleteStack(root);
    }

    @Test
    void anInstanceGoesBackToItsHostOnlyByWhoMayPlaceItThere() {
        List<String> hosts = ec2.allocateHosts(request -> request.instanceType("m5.large")
                .availabilityZone("us-east-1a").quantity(2)).hostIds();
        cleanup.register(() -> ec2.releaseHosts(request -> request.hostIds(hosts)));
        String template = resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"InstanceType\":\"m5.large\","
                + "\"AvailabilityZone\":\"us-east-1a\",\"Tenancy\":\"host\",\"HostId\":\"%s\"");
        String place = "ec2:ModifyInstancePlacement";
        String former = arn("dedicated-host/" + hosts.getFirst());
        deploy("CreateStack", root, template.formatted(hosts.getFirst()), "CREATE_COMPLETE");
        String id = ec2.describeInstances().reservations().getFirst().instances().getFirst().instanceId();
        String mayMove = allow(place, "ec2:StopInstances", "ec2:StartInstances");

        deploy("UpdateStack", deployer(mayMove, statement("Deny", place, former)),
                failingAfter("Resource", template.formatted(hosts.getLast())), "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + place + " on resource: " + former));
        assertEquals(hosts.getLast(), hostOf(id));

        cfn("ContinueUpdateRollback", deployer(mayMove)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(hosts.getFirst(), hostOf(id));
        deleteStack(root);
    }

    /** A volume, and a document, may be another team's: each is joined to the instance only as its caller may. */
    @Test
    void anInstanceIsJoinedToAVolumeAndADocumentOnlyByWhoMayJoinThem() {
        String template = resource("AWS::EC2::Instance",
                "\"ImageId\":\"ami-12345678\",\"AvailabilityZone\":\"us-east-1a\"%s");
        String volume = ec2.createVolume(request -> request.availabilityZone("us-east-1a").size(1)).volumeId();
        String document = "joined-" + suffix;
        SsmClient ssm = AwsTestClients.create(SsmClient.builder(), account, Region.US_EAST_1, baseUri);
        cleanup.register(ssm::close);
        ssm.createDocument(request -> request.name(document).documentType("Command").content("""
                {"schemaVersion": "2.2", "description": "joined", "parameters": {"commands": {"type": "StringList"}},
                 "mainSteps": [{"action": "aws:runShellScript", "name": "run",
                   "inputs": {"runCommand": "{{ commands }}"}}]}
                """));
        cleanup.register(() -> ssm.deleteDocument(request -> request.name(document)));
        String withVolume = template.formatted(",\"Volumes\":[{\"VolumeId\":\"" + volume
                + "\",\"Device\":\"/dev/sdf\"}]");
        String withDocument = template.formatted(",\"SsmAssociations\":[{\"DocumentName\":\"" + document
                + "\",\"AssociationParameters\":[{\"Key\":\"commands\",\"Value\":[\"true\"]}]}]");
        String attach = "ec2:AttachVolume";
        String detach = "ec2:DetachVolume";
        String associate = "ssm:CreateAssociation";
        String launch = allow("ec2:RunInstances", "ec2:TerminateInstances", "ec2:CreateTags");

        assertCreateRefused(deployer(launch), withVolume, attach, "");
        deleteStack(root);
        // Asked before the launch, when the instance has no ID yet.
        assertCreateRefused(deployer(launch, statement("Allow", attach, arn("volume/" + volume))), withVolume, attach,
                "instance/*");
        deleteStack(root);
        assertCreateRefused(deployer(launch), withDocument, associate, "");
        deleteStack(root);
        assertEquals(VolumeState.AVAILABLE, volumeState(volume));

        deploy("CreateStack", root, template.formatted(""), "CREATE_COMPLETE");
        String id = ec2.describeInstances(request -> request.filters(filter("instance-state-name", "running")))
                .reservations().getFirst().instances().getFirst().instanceId();
        for (String on : List.of("instance/" + id, "volume/" + volume)) {
            assertUpdateRefused(withVolume, attach, allow(attach, detach), statement("Deny", attach, arn(on)));
        }
        assertUndoRefused(deployer(allow(attach)), withVolume, detach);
        continueRollback(deployer(allow(detach)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(VolumeState.AVAILABLE, volumeState(volume));
        deploy("UpdateStack", deployer(statement("Allow", attach, arn("instance/" + id)),
                statement("Allow", attach, arn("volume/" + volume))), withVolume, "UPDATE_COMPLETE");
        assertEquals(VolumeState.IN_USE, volumeState(volume));
        for (String on : List.of("instance/" + id, "volume/" + volume)) {
            assertUpdateRefused(template.formatted(""), detach, allow(attach, detach),
                    statement("Deny", detach, arn(on)));
        }

        String separate = "ssm:DeleteAssociation";
        deploy("UpdateStack", deployer(allow(detach)), withDocument, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + associate));
        assertEquals(VolumeState.IN_USE, volumeState(volume));
        deploy("UpdateStack", deployer(allow(detach, associate)), withDocument, "UPDATE_COMPLETE");
        assertEquals(VolumeState.AVAILABLE, volumeState(volume));
        deploy("UpdateStack", deployer(allow(detach, associate)), template.formatted(""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + separate));
        deploy("UpdateStack", deployer(allow(detach, separate)), template.formatted(""), "UPDATE_COMPLETE");
        deleteStack(root);
        ec2.deleteVolume(request -> request.volumeId(volume));
    }

    private VolumeState volumeState(String volume) {
        return ec2.describeVolumes(request -> request.volumeIds(volume)).volumes().getFirst().state();
    }

    private String hostnameType(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId)).reservations().getFirst().instances()
                .getFirst().privateDnsNameOptions().hostnameTypeAsString();
    }

    private String hostOf(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId)).reservations().getFirst().instances()
                .getFirst().placement().hostId();
    }

    private String tenancy(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId)).reservations().getFirst().instances()
                .getFirst().placement().tenancyAsString();
    }

    private String userData(String instanceId) {
        return ec2.describeInstanceAttribute(request -> request.instanceId(instanceId)
                .attribute(InstanceAttributeName.USER_DATA)).userData().value();
    }

    private String instanceWith(String profile) {
        return resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"InstanceType\":\"t3.micro\""
                + (profile == null ? "" : ",\"IamInstanceProfile\":\"" + profile + "-" + suffix + "\""));
    }

    /** The update takes the instance from one profile to the other with the action on that instance alone. */
    private void assertProfileChanged(String id, String action, String from, String to) {
        String template = instanceWith(to);
        String all = allow("ec2:AssociateIamInstanceProfile", "ec2:ReplaceIamInstanceProfileAssociation",
                "ec2:DisassociateIamInstanceProfile", "iam:PassRole");
        String on = arn("instance/" + id);
        assertUpdateRefused(template, action, all, statement("Deny", action, on));
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("on resource: " + on));
        assertEquals(from == null ? null : from + "-" + suffix, profile(id));
        deploy("UpdateStack", deployer(statement("Allow", action, on), allow("iam:PassRole")), template,
                "UPDATE_COMPLETE");
        assertEquals(to == null ? null : to + "-" + suffix, profile(id));
    }

    /** The gateway is named by the association it has, for the move back too, which is asked for on the former table. */
    @Test
    void aRangeOfASubnetIsReservedAndGivenBackOnlyByWhoMay() {
        String create = "ec2:CreateSubnetCidrReservation";
        String delete = "ec2:DeleteSubnetCidrReservation";
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.13.0.0/16")).vpc().vpcId();
        String subnet = subnet(vpc, "10.13.1.0/24", "us-east-1a");
        String on = arn("subnet/" + subnet);
        String template = resource("AWS::EC2::SubnetCidrReservation", "\"SubnetId\":\"" + subnet
                + "\",\"Cidr\":\"10.13.1.64/28\",\"ReservationType\":\"%s\"");
        String tagged = template.replace("%s\"", "explicit\",\"Tags\":[{\"Key\":\"use\",\"Value\":\"x\"}]");
        assertCreateRefused(deployer(allow(create), statement("Deny", create, on)), tagged, create, on);
        deleteStack(root);
        assertCreateRefused(deployer(allow(create)), tagged, "ec2:CreateTags", "");
        deleteStack(root);
        deploy("CreateStack", deployer(statement("Allow", create, on)), template.formatted("explicit"),
                "CREATE_COMPLETE");

        assertUpdateRefused(template.formatted("prefix"), create, allow(delete));
        assertUpdateRefused(tagged, "ec2:CreateTags", allow(create, delete));
        assertDeleteRefused(delete, allow(create));
        assertEquals("explicit", ec2.getSubnetCidrReservations(request -> request.subnetId(subnet))
                .subnetIpv4CidrReservations().getFirst().reservationTypeAsString());
        deleteStack(deployer(allow(delete)));
    }

    @Test
    void aGroupIsUsedInAnotherVpcOnlyByWhoMayLinkTheTwo() {
        String associate = "ec2:AssociateSecurityGroupVpc";
        String home = ec2.createVpc(request -> request.cidrBlock("10.14.0.0/16")).vpc().vpcId();
        String other = ec2.createVpc(request -> request.cidrBlock("10.15.0.0/16")).vpc().vpcId();
        String group = ec2.createSecurityGroup(request -> request.vpcId(home).groupName("shared-" + suffix)
                .description("shared")).groupId();
        String template = resource("AWS::EC2::SecurityGroupVpcAssociation", "\"GroupId\":\"" + group
                + "\",\"VpcId\":\"" + other + "\"");
        for (String linked : List.of(arn("security-group/" + group), arn("vpc/" + other))) {
            assertCreateRefused(deployer(allow(associate), statement("Deny", associate, linked)), template, associate,
                    linked);
            deleteStack(root);
        }
        deploy("CreateStack", deployer(statement("Allow", associate, arn("security-group/" + group)),
                statement("Allow", associate, arn("vpc/" + other))), template, "CREATE_COMPLETE");
        deleteStack(root);
        assertDeletedOnlyByWhoMay("ec2:DisassociateSecurityGroupVpc", template, "security-group/" + group,
                "vpc/" + other);
    }

    @Test
    void aGatewayGetsAnotherRouteTableOnlyByWhoMayGiveItThat() {
        String associate = "ec2:AssociateRouteTable";
        String replace = "ec2:ReplaceRouteTableAssociation";
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.12.0.0/16")).vpc().vpcId();
        String gateway = internetGateway(vpc);
        String on = arn("internet-gateway/" + gateway);
        String first = routeTable(vpc);
        String second = routeTable(vpc);
        String template = resource("AWS::EC2::GatewayRouteTableAssociation", "\"GatewayId\":\"" + gateway
                + "\",\"RouteTableId\":\"%s\"");
        for (String linked : List.of(on, arn("route-table/" + first))) {
            assertCreateRefused(deployer(allow(associate), statement("Deny", associate, linked)),
                    template.formatted(first), associate, linked);
            deleteStack(root);
        }
        deploy("CreateStack", deployer(statement("Allow", associate, on),
                statement("Allow", associate, arn("route-table/" + first))), template.formatted(first),
                "CREATE_COMPLETE");

        for (String linked : List.of(on, arn("route-table/" + second))) {
            assertUpdateRefused(template.formatted(second), replace, allow(replace),
                    statement("Deny", replace, linked));
            assertEquals(first, tableOf(gateway));
        }
        String gatewayMoved = statement("Allow", replace, on);
        String toSecond = statement("Allow", replace, arn("route-table/" + second));
        deploy("UpdateStack", deployer(gatewayMoved, toSecond), withRefusedTopic(template.formatted(second)),
                "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + replace + " on resource: "
                + arn("route-table/" + first)));
        assertEquals(second, tableOf(gateway));
        cfn("ContinueUpdateRollback", deployer(gatewayMoved, statement("Allow", replace,
                arn("route-table/" + first)))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(first, tableOf(gateway));

        deploy("UpdateStack", deployer(gatewayMoved, toSecond), template.formatted(second), "UPDATE_COMPLETE");
        assertEquals(second, tableOf(gateway));
    }

    /** To move the resource's own association is to delete it and make the new one, and another one's to replace it. */
    @Test
    void aSubnetGetsAnotherRouteTableOnlyByWhoMayTakeItFromTheOneItHas() {
        String associate = "ec2:AssociateRouteTable";
        String disassociate = "ec2:DisassociateRouteTable";
        String replace = "ec2:ReplaceRouteTableAssociation";
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.14.0.0/16")).vpc().vpcId();
        String subnet = subnet(vpc, "10.14.1.0/24", "us-east-1a");
        String on = arn("subnet/" + subnet);
        String first = routeTable(vpc);
        String second = routeTable(vpc);
        ec2.associateRouteTable(request -> request.subnetId(subnet).routeTableId(second));
        String template = resource("AWS::EC2::SubnetRouteTableAssociation", "\"SubnetId\":\"" + subnet
                + "\",\"RouteTableId\":\"%s\"");
        assertCreateRefused(deployer(allow(associate)), template.formatted(first), replace,
                arn("route-table/" + first));
        deleteStack(root);
        assertEquals(second, tableOfSubnet(subnet));
        // A create that is kept gives nothing back when it is deleted, so that takes the delete of its own one alone.
        cfn("CreateStack", deployer(allow(associate, replace))).formParam("DisableRollback", "true")
                .formParam("TemplateBody", withRefusedTopic(template.formatted(first))).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "CREATE_FAILED", root.get("Authorization"));
        assertEquals(first, tableOfSubnet(subnet));
        deleteStack(deployer(allow(disassociate)));
        assertEquals("", tableOfSubnet(subnet));
        ec2.associateRouteTable(request -> request.subnetId(subnet).routeTableId(second));

        deploy("CreateStack", deployer(allow(associate, replace)), template.formatted(first), "CREATE_COMPLETE");
        assertEquals(first, tableOfSubnet(subnet));

        assertUpdateRefused(template.formatted(second), disassociate, allow(associate, disassociate),
                statement("Deny", disassociate, arn("route-table/" + first)));
        assertEquals(first, tableOfSubnet(subnet));
        String onSubnet = statement("Allow", associate, on) + "," + statement("Allow", disassociate, on);
        String toSecond = statement("Allow", associate, arn("route-table/" + second));
        String fromFirst = statement("Allow", disassociate, arn("route-table/" + first));
        deploy("UpdateStack", deployer(onSubnet, toSecond, fromFirst), template.formatted(second), "UPDATE_COMPLETE");
        assertEquals(second, tableOfSubnet(subnet));
        assertThat(stackEvents(), not(containsString("DELETE_FAILED")));

        String toFirst = statement("Allow", associate, arn("route-table/" + first));
        String fromSecond = statement("Allow", disassociate, arn("route-table/" + second));
        String moved = withRefusedTopic(template.formatted(first));
        // By the resource, which moves its own association, and by one of another name, which takes that.
        for (String update : List.of(moved, moved.replace("\"Resource\"", "\"Renamed\""))) {
            deploy("UpdateStack", deployer(onSubnet, toFirst, fromSecond, fromFirst, allow(replace)), update,
                    "UPDATE_ROLLBACK_FAILED");
            assertThat(stackEvents(), containsString("is not authorized to perform: " + associate + " on resource: "
                    + arn("route-table/" + second)));
            assertEquals(first, tableOfSubnet(subnet));
            cfn("ContinueUpdateRollback", deployer(onSubnet, toSecond, fromFirst)).when().post("/").then()
                    .statusCode(200);
            CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
            assertEquals(second, tableOfSubnet(subnet));
        }

        // Somebody moves the subnet on before the rollback goes on, which leaves it there.
        deploy("UpdateStack", deployer(onSubnet, toFirst, fromSecond, fromFirst), moved, "UPDATE_ROLLBACK_FAILED");
        String third = routeTable(vpc);
        String made = ec2.describeRouteTables(request -> request.routeTableIds(first)).routeTables().getFirst()
                .associations().getFirst().routeTableAssociationId();
        ec2.replaceRouteTableAssociation(request -> request.associationId(made).routeTableId(third));
        cfn("ContinueUpdateRollback", deployer(onSubnet, toSecond, fromFirst)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(third, tableOfSubnet(subnet));
    }

    private String tableOfSubnet(String subnet) {
        return ec2.describeRouteTables(request -> request.filters(filter("association.subnet-id", subnet)))
                .routeTables().stream().map(RouteTable::routeTableId).collect(Collectors.joining(","));
    }

    /** The template names the subnet, and EC2 is asked to replace the association it has, which says whose it is. */
    @Test
    void aSubnetGetsAnotherNetworkAclOnlyByWhoMayGiveItThat() {
        String replace = "ec2:ReplaceNetworkAclAssociation";
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.13.0.0/16")).vpc().vpcId();
        String subnet = subnet(vpc, "10.13.1.0/24", "us-east-1a");
        String on = arn("subnet/" + subnet);
        String standard = aclOf(subnet);
        String first = networkAcl(vpc);
        String second = networkAcl(vpc);
        String template = resource("AWS::EC2::SubnetNetworkAclAssociation", "\"SubnetId\":\"" + subnet
                + "\",\"NetworkAclId\":\"%s\"");
        for (String linked : List.of(on, arn("network-acl/" + first))) {
            assertCreateRefused(deployer(allow(replace), statement("Deny", replace, linked)),
                    template.formatted(first), replace, linked);
            deleteStack(root);
            assertEquals(standard, aclOf(subnet));
        }
        String subnetMoved = statement("Allow", replace, on);
        String toFirst = statement("Allow", replace, arn("network-acl/" + first));
        String toSecond = statement("Allow", replace, arn("network-acl/" + second));
        deploy("CreateStack", deployer(subnetMoved, toFirst), template.formatted(first), "CREATE_COMPLETE");

        for (String linked : List.of(on, arn("network-acl/" + second))) {
            assertUpdateRefused(template.formatted(second), replace, allow(replace),
                    statement("Deny", replace, linked));
            assertEquals(first, aclOf(subnet));
        }
        deploy("UpdateStack", deployer(subnetMoved, toSecond), withRefusedTopic(template.formatted(second)),
                "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + replace + " on resource: "
                + arn("network-acl/" + first)));
        assertEquals(second, aclOf(subnet));
        cfn("ContinueUpdateRollback", deployer(subnetMoved, toFirst)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(first, aclOf(subnet));
    }

    private String aclOf(String subnet) {
        return ec2.describeNetworkAcls(request -> request.filters(filter("association.subnet-id", subnet)))
                .networkAcls().getFirst().networkAclId();
    }

    private String networkAcl(String vpc) {
        return ec2.createNetworkAcl(request -> request.vpcId(vpc)).networkAcl().networkAclId();
    }

    private String tableOf(String gateway) {
        return ec2.describeRouteTables(request -> request.filters(filter("association.gateway-id", gateway)))
                .routeTables().getFirst().routeTableId();
    }

    private String routeTable(String vpc) {
        return ec2.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
    }

    private String internetGateway(String vpc) {
        String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc));
        return gateway;
    }

    /** EC2 names a subnet's IPv6 block by an association, so what the stack asks for says which subnet's it is. */
    @Test
    void aSubnetsBlockIsExchangedOnlyByWhoMayTakeItAndGiveAnother() throws UnknownHostException {
        String associate = "ec2:AssociateSubnetCidrBlock";
        String disassociate = "ec2:DisassociateSubnetCidrBlock";
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.11.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        String first = subnetPrefix(ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock()) + "::/64";
        String second = first.replace("1::/64", "2::/64");
        String none = "\"VpcId\":\"" + vpc + "\",\"CidrBlock\":\"10.11.1.0/24\"";
        String with = none + ",\"Ipv6CidrBlock\":\"%s\"";
        String type = "AWS::EC2::Subnet";
        deploy("CreateStack", root, resource(type, with.formatted(first)), "CREATE_COMPLETE");
        String id = ec2.describeSubnets(request -> request.filters(filter("vpc-id", vpc))).subnets().getFirst()
                .subnetId();
        String on = arn("subnet/" + id);

        for (String action : List.of(associate, disassociate)) {
            assertUpdateRefused(resource(type, with.formatted(second)), action, allow(associate, disassociate),
                    statement("Deny", action, on));
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("on resource: " + on));
            assertEquals(first, blockOf(id));
        }
        deploy("UpdateStack", deployer(statement("Allow", associate, on), statement("Allow", disassociate, on)),
                resource(type, with.formatted(second)), "UPDATE_COMPLETE");
        assertEquals(second, blockOf(id));

        assertUpdateRefused(resource(type, none), disassociate, allow(disassociate),
                statement("Deny", disassociate, on));
        deploy("UpdateStack", deployer(statement("Allow", disassociate, on)), withRefusedTopic(resource(type, none)),
                "UPDATE_ROLLBACK_FAILED");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + associate + " on resource: " + on));
        assertNull(blockOf(id));
        cfn("ContinueUpdateRollback", deployer(statement("Allow", associate, on))).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(second, blockOf(id));

        deploy("UpdateStack", deployer(statement("Allow", disassociate, on)), resource(type, none),
                "UPDATE_COMPLETE");
        assertNull(blockOf(id));

        // Taking back what the update gave is asked for too.
        deploy("UpdateStack", deployer(statement("Allow", associate, on)),
                withRefusedTopic(resource(type, with.formatted(first))), "UPDATE_ROLLBACK_FAILED");
        assertEquals(first, blockOf(id));
        cfn("ContinueUpdateRollback", deployer(statement("Allow", disassociate, on))).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertNull(blockOf(id));
    }

    /** The template with a topic that is made after the resource and that no caller of these tests may make. */
    private static String withRefusedTopic(String template) {
        return template.replace("\"Resources\":{", "\"Resources\":{\"Later\":{"
                + "\"Type\":\"AWS::SNS::Topic\",\"DependsOn\":\"Resource\"},");
    }

    /** The subnet's IPv6 block, or null for none. */
    private String blockOf(String subnet) {
        return ec2.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .ipv6CidrBlockAssociationSet().stream().map(held -> held.ipv6CidrBlock()).findFirst().orElse(null);
    }

    /** The name of the profile the instance has, or null for none. */
    private String profile(String instance) {
        IamInstanceProfile held = ec2.describeInstances(request -> request.instanceIds(instance)).reservations()
                .getFirst().instances().getFirst().iamInstanceProfile();
        return held == null ? null : held.arn().substring(held.arn().lastIndexOf('/') + 1);
    }

    private void instanceProfile(String name) {
        String named = name + "-" + suffix;
        EnforcementFixtures.createRole(cleanup, port(), account, "/", named, TRUST_EC2, NOTHING);
        iam("CreateInstanceProfile", "InstanceProfileName", named).statusCode(200);
        iam("AddRoleToInstanceProfile", "InstanceProfileName", named, "RoleName", named).statusCode(200);
        cleanup.register(() -> {
            iam("RemoveRoleFromInstanceProfile", "InstanceProfileName", named, "RoleName", named);
            iam("DeleteInstanceProfile", "InstanceProfileName", named);
        });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "deploy" | deploy
            {"Fn::Sub": "${AWS::StackName}-key"} | %s-key
            """)
    void aKeyPairIsDeletedOnlyByWhoMayDoItToThatOne(String name, String named) {
        assertDeletedOnlyByWhoMay("ec2:DeleteKeyPair", resource("AWS::EC2::KeyPair", "\"KeyName\":" + name),
                "key-pair/" + named.formatted(stack));
    }

    /** A Deny on any one of the resources holds the stack's delete, and an Allow on them alone is enough for it. */
    private void assertDeletedOnlyByWhoMay(String action, String template, String... resources) {
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        for (String resource : resources) {
            assertDeleteRefused(action, allow(action), statement("Deny", action, arn(resource)));
            assertThat(stackEvents(), containsString("on resource: " + arn(resource)));
        }
        deleteStack(deployer(Stream.of(resources).map(resource -> statement("Allow", action, arn(resource)))
                .toArray(String[]::new)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS::EC2::TransitGatewayAttachment", "AWS::EC2::TransitGatewayVpcAttachment"})
    void aVpcIsAttachedAndExtendedOnlyByWhoMay(String type) {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.7.0.0/16")).vpc().vpcId();
        String first = subnet(vpc, "10.7.1.0/24", "us-east-1a");
        String second = subnet(vpc, "10.7.2.0/24", "us-east-1b");
        String gateway = ec2.createTransitGateway(request -> { }).transitGateway().transitGatewayId();
        String attached = "\"TransitGatewayId\":\"" + gateway + "\",\"VpcId\":\"" + vpc + "\",\"SubnetIds\":[\""
                + first;
        String plain = resource(type, attached + "\"]");
        String extended = resource(type, attached + (type.contains("Vpc") ? "\"],\"AddSubnetIds\":[\"" : "\",\"")
                + second + "\"]");
        String create = "ec2:CreateTransitGatewayVpcAttachment";
        String modify = "ec2:ModifyTransitGatewayVpcAttachment";
        String delete = "ec2:DeleteTransitGatewayVpcAttachment";

        assertCreateRefused(caller(STACKS_ONLY, allow(create), statement("Deny", create, arn("vpc/" + vpc))), plain,
                create, vpc);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create)), plain, "CREATE_COMPLETE");
        String id = ec2.describeTransitGatewayVpcAttachments(request -> request.filters(filter("vpc-id", vpc)))
                .transitGatewayVpcAttachments().getFirst().transitGatewayAttachmentId();

        assertUpdateRefused(extended, modify, allow(create, delete));
        assertUpdateRefused(extended, modify, allow(modify), statement("Deny", modify, arn("subnet/" + second)));
        assertUpdateRefused(extended, modify, tagged("Allow", modify, "aws:ResourceTag/team", "red"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(modify)), extended, "UPDATE_COMPLETE");

        assertDeleteRefused(delete, allow(delete), statement("Deny", delete, arn("transit-gateway-attachment/" + id)));
        deleteStack(caller(STACKS_ONLY, allow(delete)));
    }

    /** What opens a subnet or an interface that is there has one request of its own for it. */
    @Test
    void aSubnetAndAnInterfaceAreOpenedOnlyByWhoMayModifyThem() {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.6.0.0/16")).vpc().vpcId();
        String subnet = resource("AWS::EC2::Subnet", "\"VpcId\":\"" + vpc + "\",\"CidrBlock\":\"10.6.1.0/24\","
                + "\"MapPublicIpOnLaunch\":%s");
        String create = "ec2:CreateSubnet";
        String modify = "ec2:ModifySubnetAttribute";

        assertCreateRefused(caller(STACKS_ONLY, allow(create)), subnet.formatted(true), modify, "subnet/");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create)), subnet.formatted(false), "CREATE_COMPLETE");
        assertUpdateRefused(subnet.formatted(true), modify, allow(create, "ec2:CreateTags"));
        assertUpdateRefused(subnet.formatted(true), modify, allow(modify), statement("Deny", modify, arn("subnet/*")));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(modify)), subnet.formatted(true), "UPDATE_COMPLETE");
        deleteStack(root);

        String group = ec2.createSecurityGroup(request -> request.groupName("open-" + suffix).description("open")
                .vpcId(vpc)).groupId();
        String face = "\"SubnetId\":\"" + subnet(vpc, "10.6.2.0/24", "us-east-1a") + "\"";
        String opened = resource("AWS::EC2::NetworkInterface", face + ",\"GroupSet\":[\"" + group + "\"]");
        String change = "ec2:ModifyNetworkInterfaceAttribute";
        deploy("CreateStack", root, resource("AWS::EC2::NetworkInterface", face), "CREATE_COMPLETE");
        assertUpdateRefused(opened, change, allow("ec2:CreateTags", "ec2:AssignPrivateIpAddresses"));
        assertUpdateRefused(opened, change, allow(change), statement("Deny", change, arn("security-group/" + group)));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(change)), opened, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** A policy on the value an attribute gets holds for the one that an update of a stack gives it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Instance | ModifyInstanceMetadataOptions | HttpTokens | required | optional | "MetadataOptions":{"HttpTokens":"%s"}
            Instance | ModifyInstanceAttribute | DisableApiTermination | true | false | "DisableApiTermination":%s
            VPC | ModifyVpcAttribute | EnableDnsSupport | true | false | "EnableDnsSupport":%s
            Subnet | ModifySubnetAttribute | PrivateDnsHostnameTypeOnLaunch | ip-name | resource-name | "PrivateDnsNameOptionsOnLaunch":{"HostnameType":"%s"}
            NetworkInterface | ModifyPublicIpDnsNameOptions | HostnameType | public-ipv4-dns-name | public-dual-stack-dns-name | "PublicIpDnsHostnameTypeSpecification":"%s"
            """)
    void anAttributeGetsOnlyAValueItsCallerMayGiveIt(String type, String action, String attribute, String from,
                                                     String to, String property) {
        String made = switch (type) {
            case "Instance" -> "\"ImageId\":\"ami-12345678\",\"InstanceType\":\"t3.micro\",";
            case "VPC" -> "\"CidrBlock\":\"10.8.0.0/16\",";
            case "NetworkInterface" -> "\"SubnetId\":\"" + subnet(ec2.createVpc(request ->
                    request.cidrBlock("10.9.0.0/16")).vpc().vpcId(), "10.9.1.0/24", "us-east-1a") + "\",";
            default -> "\"CidrBlock\":\"10.9.1.0/24\",\"VpcId\":\"" + ec2.createVpc(request ->
                    request.cidrBlock("10.9.0.0/16")).vpc().vpcId() + "\",";
        };
        String template = resource("AWS::EC2::" + type, made + property);
        String modify = "ec2:" + action;
        deploy("CreateStack", root, template.formatted(from), "CREATE_COMPLETE");

        assertUpdateRefused(template.formatted(to), modify, allow("ec2:*"),
                tagged("Deny", modify, "ec2:Attribute/" + attribute, to));
        deploy("UpdateStack", deployer(allow("ec2:*"), tagged("Deny", modify, "ec2:Attribute/" + attribute, from)),
                template.formatted(to), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** A request takes one attribute, so who may give a subnet one may not give it another in the same update. */
    @Test
    void whoMayGiveOneAttributeMayNotGiveAnotherWithIt() {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId();
        String subnet = resource("AWS::EC2::Subnet", "\"VpcId\":\"" + vpc + "\",\"CidrBlock\":\"10.9.1.0/24\","
                + "\"MapPublicIpOnLaunch\":%s,\"PrivateDnsNameOptionsOnLaunch\":{\"HostnameType\":\"%s\"}");
        String modify = "ec2:ModifySubnetAttribute";
        String names = tagged("Allow", modify, "ec2:Attribute/PrivateDnsHostnameTypeOnLaunch", "resource-name");
        String opens = tagged("Allow", modify, "ec2:Attribute/MapPublicIpOnLaunch", "true");
        String updated = subnet.formatted(true, "resource-name");
        deploy("CreateStack", root, subnet.formatted(false, "ip-name"), "CREATE_COMPLETE");

        assertUpdateRefused(updated, modify, names);
        assertUpdateRefused(updated, modify, opens);
        deploy("UpdateStack", caller(STACKS_ONLY, names, opens), updated, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** What makes one has no member for these, so each is given by a request of its own, with the key of its value. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            VPC | ModifyVpcAttribute | EnableDnsHostnames | true | false | "EnableDnsHostnames":%s
            VPC | ModifyVpcAttribute | EnableDnsSupport | false | true | "EnableDnsSupport":%s
            Subnet | ModifySubnetAttribute | AssignIpv6AddressOnCreation | true | false | "AssignIpv6AddressOnCreation":%s
            Subnet | ModifySubnetAttribute | EnableDns64 | true | false | "EnableDns64":%s
            Subnet | ModifySubnetAttribute | EnableLniAtDeviceIndex | 1 | 2 | "EnableLniAtDeviceIndex":%s
            Subnet | ModifySubnetAttribute | PrivateDnsHostnameTypeOnLaunch | resource-name | ip-name | "PrivateDnsNameOptionsOnLaunch":{"HostnameType":"%s"}
            Subnet | ModifySubnetAttribute | EnableResourceNameDnsARecordOnLaunch | true | false | "PrivateDnsNameOptionsOnLaunch":{"EnableResourceNameDnsARecord":%s}
            Subnet | ModifySubnetAttribute | EnableResourceNameDnsAAAARecordOnLaunch | true | false | "PrivateDnsNameOptionsOnLaunch":{"EnableResourceNameDnsAAAARecord":%s}
            NetworkInterface | ModifyPublicIpDnsNameOptions | HostnameType | public-ipv4-dns-name | public-dual-stack-dns-name | "PublicIpDnsHostnameTypeSpecification":"%s"
            """)
    void anAttributeThatNoCreateTakesIsGivenOnlyByWhoMayGiveIt(String type, String action, String attribute,
                                                               String value, String other, String property) {
        String template = resource("AWS::EC2::" + type, inNetwork(type) + property.formatted(value));
        String modify = "ec2:" + action;
        String key = "ec2:Attribute/" + attribute;

        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:Create*", "ec2:Delete*")), template, modify, "arn:aws:ec2:");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"), tagged("Deny", modify, key, value)), template, modify,
                "arn:aws:ec2:");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"), tagged("Deny", modify, key, other)), template,
                "CREATE_COMPLETE");
        deleteStack(root);
    }

    /** "You can only modify one attribute at a time", so no request has the keys of two. */
    @Test
    void eachAttributeOfANewSubnetIsInARequestOfItsOwn() {
        String modify = "ec2:ModifySubnetAttribute";
        String both = "{\"Effect\":\"Deny\",\"Action\":\"" + modify + "\",\"Resource\":\"*\",\"Condition\":{\"Null\":{"
                + "\"ec2:Attribute/EnableDns64\":\"false\",\"ec2:Attribute/PrivateDnsHostnameTypeOnLaunch\":\"false\"}}}";

        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"), both), resource("AWS::EC2::Subnet",
                inNetwork("Subnet") + "\"EnableDns64\":true,\"PrivateDnsNameOptionsOnLaunch\":{\"HostnameType\":"
                        + "\"resource-name\"}"), "CREATE_COMPLETE");
        deleteStack(root);
    }

    /**
     * CreateVpc, CreateSubnet and CreateNetworkInterface take the tags of the template, so the request that sets an
     * attribute after one finds them, and a policy on {@code aws:ResourceTag} decides it by them.
     */
    @ParameterizedTest
    @MethodSource("newResourcesWithAnAttributeOfTheirOwn")
    void aNewResourceHasItsTagsWhenTheRequestThatSetsItsAttributeIsChecked(String type, String action,
                                                                          String property) {
        String modify = "ec2:" + action;
        String tag = "aws:ResourceTag/team";
        String made = inNetwork(type) + property;
        String red = resource("AWS::EC2::" + type, made + ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]");
        String blue = resource("AWS::EC2::" + type, made + ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]");
        String untagged = resource("AWS::EC2::" + type, made);
        String make = allow("ec2:Create*", "ec2:Delete*", "ec2:Describe*");

        deploy("CreateStack", caller(STACKS_ONLY, make, tagged("Allow", modify, tag, "red")), red, "CREATE_COMPLETE");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, make, tagged("Allow", modify, tag, "red")), blue, modify,
                "arn:aws:ec2:");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("ec2:*"), tagged("Deny", modify, tag, "red")), red, modify,
                "arn:aws:ec2:");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"), tagged("Deny", modify, tag, "red")), blue,
                "CREATE_COMPLETE");
        deleteStack(root);

        // A template without tags gives the resource none, so a policy that asks for one refuses it as before.
        assertCreateRefused(caller(STACKS_ONLY, make, tagged("Allow", modify, tag, "red")), untagged, modify,
                "arn:aws:ec2:");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"), tagged("Deny", modify, tag, "red")), untagged,
                "CREATE_COMPLETE");
        deleteStack(root);
    }

    /** Only another interface, instance or device is attached anew, so attaching one is no change of its settings. */
    @Test
    void anAttachmentIsChangedOnlyByWhoMayModifyItsInterface() {
        String zone = subnet(ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId(), "10.9.1.0/24",
                "us-east-1a");
        String server = ec2.runInstances(request -> request.imageId("ami-12345678").instanceType("t3.micro")
                .minCount(1).maxCount(1).subnetId(zone)).instances().getFirst().instanceId();
        ec2.waiter().waitUntilInstanceRunning(request -> request.instanceIds(server));
        String face = ec2.createNetworkInterface(request -> request.subnetId(zone)).networkInterface()
                .networkInterfaceId();
        String template = resource("AWS::EC2::NetworkInterfaceAttachment", "\"DeviceIndex\":\"1\",\"InstanceId\":\""
                + server + "\",\"NetworkInterfaceId\":\"" + face + "\",\"DeleteOnTermination\":%s");
        String modify = "ec2:ModifyNetworkInterfaceAttribute";
        deploy("CreateStack", root, template.formatted(false), "CREATE_COMPLETE");

        assertUpdateRefused(template.formatted(true), modify,
                allow("ec2:AttachNetworkInterface", "ec2:DetachNetworkInterface"));
        assertUpdateRefused(template.formatted(true), modify, allow("ec2:*"),
                statement("Deny", modify, arn("network-interface/" + face)));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(modify)), template.formatted(true), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private static Stream<Arguments> newResourcesWithAnAttributeOfTheirOwn() {
        return Stream.of(
                arguments("VPC", "ModifyVpcAttribute", "\"EnableDnsHostnames\":true"),
                arguments("VPC", "ModifyVpcAttribute", "\"EnableDnsSupport\":false"),
                arguments("Subnet", "ModifySubnetAttribute", "\"EnableDns64\":true"),
                arguments("NetworkInterface", "ModifyPublicIpDnsNameOptions",
                        "\"PublicIpDnsHostnameTypeSpecification\":\"public-ipv4-dns-name\""),
                arguments("NetworkInterface", "ModifyNetworkInterfaceAttribute", "\"SourceDestCheck\":false"));
    }

    /** What a VPC, or a subnet or interface in one, needs to be made. */
    private String inNetwork(String type) {
        if ("VPC".equals(type)) {
            return "\"CidrBlock\":\"10.8.0.0/16\",";
        }
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId();
        return "Subnet".equals(type) ? "\"CidrBlock\":\"10.9.1.0/24\",\"VpcId\":\"" + vpc + "\","
                : "\"SubnetId\":\"" + subnet(vpc, "10.9.1.0/24", "us-east-1a") + "\",";
    }

    /** What makes one has no member for the source/destination check, so a request of its own turns it off. */
    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', textBlock = """
            NetworkInterface, CreateNetworkInterface, DeleteNetworkInterface, network-interface/, ``
            Instance, RunInstances, TerminateInstances, instance/, `,"ImageId":"ami-12345678","InstanceType":"t3.micro"`
            """)
    void oneThatForwardsTrafficIsMadeOnlyByWhoMayModifyIt(String type, String create, String delete, String resource,
                                                          String properties) {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.5.0.0/16")).vpc().vpcId();
        String made = resource("AWS::EC2::" + type, "\"SubnetId\":\"" + subnet(vpc, "10.5.1.0/24", "us-east-1a")
                + "\",\"SourceDestCheck\":%s" + properties);
        String modify = "ec2:Modify" + type + "Attribute";
        String make = allow("ec2:" + create, "ec2:" + delete);

        assertCreateRefused(caller(STACKS_ONLY, make), made.formatted(false), modify, resource);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, make, allow(modify), statement("Deny", modify, arn(resource + "*"))),
                made.formatted(false), modify, resource);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, make), made.formatted(true), "CREATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void anEndpointIsMadeChangedAndDeletedOnlyByWhoMay() {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.8.0.0/16")).vpc().vpcId();
        String endpoint = "\"VpcId\":\"" + vpc + "\",\"ServiceName\":\"com.amazonaws.us-east-1.s3\"";
        String limited = resource("AWS::EC2::VPCEndpoint", endpoint + ",\"PolicyDocument\":{\"Statement\":[]}");
        String modify = "ec2:ModifyVpcEndpoint";
        String delete = "ec2:DeleteVpcEndpoints";

        assertCreateRefused(caller(STACKS_ONLY), resource("AWS::EC2::VPCEndpoint", endpoint),
                "ec2:CreateVpcEndpoint", vpc);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:CreateVpcEndpoint")),
                resource("AWS::EC2::VPCEndpoint", endpoint), "CREATE_COMPLETE");

        assertUpdateRefused(limited, modify, allow("ec2:CreateVpcEndpoint", delete));
        assertUpdateRefused(limited, modify, allow(modify), statement("Deny", modify, arn("vpc-endpoint/*")));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(modify)), limited, "UPDATE_COMPLETE");
        String table = ec2.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        String routed = resource("AWS::EC2::VPCEndpoint", endpoint + ",\"RouteTableIds\":[\"" + table + "\"]");
        assertUpdateRefused(routed, modify, allow(modify), statement("Deny", modify, arn("route-table/" + table)));
        deploy("UpdateStack", caller(STACKS_ONLY, allow(modify)), routed, "UPDATE_COMPLETE");

        assertDeleteRefused(delete, tagged("Allow", delete, "aws:ResourceTag/team", "red"));
        deleteStack(caller(STACKS_ONLY, allow(delete)));
    }

    /** The service, who pays for it and who may connect to it are each changed by a request of their own. */
    @Test
    void anEndpointServiceIsOpenedOnlyByWhoMayOpenIt() {
        String balancer = networkLoadBalancer();
        String template = """
                {"Resources": {
                  "Service": {"Type": "AWS::EC2::VPCEndpointService", "Properties": {
                    "NetworkLoadBalancerArns": ["%s"]%%s}},
                  "Permissions": {"Type": "AWS::EC2::VPCEndpointServicePermissions", "Properties": {
                    "ServiceId": {"Ref": "Service"}, "AllowedPrincipals": ["%%s"]}}}}""".formatted(balancer);
        String principal = "arn:aws:iam::111122223333:root";
        String plain = template.formatted("", principal);
        String unasked = template.formatted(",\"AcceptanceRequired\":false", principal);
        String paid = template.formatted(",\"PayerResponsibility\":\"ServiceOwner\"", principal);
        String create = "ec2:CreateVpcEndpointServiceConfiguration";
        String modify = "ec2:ModifyVpcEndpointServiceConfiguration";
        String pay = "ec2:ModifyVpcEndpointServicePayerResponsibility";
        String open = "ec2:ModifyVpcEndpointServicePermissions";
        String delete = "ec2:DeleteVpcEndpointServiceConfigurations";

        assertCreateRefused(caller(STACKS_ONLY, allow(open)), plain, create, "vpc-endpoint-service/");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(create, delete)), plain, open, "vpc-endpoint-service/vpce-svc-");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(create, open, delete)), paid, pay,
                "vpc-endpoint-service/vpce-svc-");
        assertEquals(List.of(), ec2.describeVpcEndpointServiceConfigurations().serviceConfigurations());
        deleteStack(root);
        assertCreateRefusedAndKept(caller(STACKS_ONLY, allow(create, open)), paid, pay, delete);
        assertEquals(1, ec2.describeVpcEndpointServiceConfigurations().serviceConfigurations().size());
        deleteStack(root);
        assertEquals(List.of(), ec2.describeVpcEndpointServiceConfigurations().serviceConfigurations());
        deploy("CreateStack", caller(STACKS_ONLY, allow(create, open)), plain, "CREATE_COMPLETE");
        String service = arn("vpc-endpoint-service/" + ec2.describeVpcEndpointServiceConfigurations()
                .serviceConfigurations().getFirst().serviceId());

        assertUpdateRefused(unasked, modify, allow(pay, open));
        assertUpdateRefused(unasked, modify, allow(modify), statement("Deny", modify, service));
        assertUpdateRefused(paid, pay, allow(modify, open));
        String everyone = template.formatted("", "*");
        assertUpdateRefused(everyone, open, allow(modify, pay));
        assertUpdateRefused(everyone, open, tagged("Allow", open, "aws:ResourceTag/team", "red"));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", open, service)), everyone, "UPDATE_COMPLETE");

        assertDeleteRefused(delete, allow(open));
        deleteStack(caller(STACKS_ONLY, statement("Allow", delete, service)));
    }

    @Test
    void theSettingsOfAnEndpointServiceAreTakenAwayAndPutBackOnlyByWhoMay() {
        String properties = "\"NetworkLoadBalancerArns\": [\"" + networkLoadBalancer() + "\"]";
        String type = "AWS::EC2::VPCEndpointService";
        String plain = resource(type, properties);
        String asks = resource(type, properties + ", \"AcceptanceRequired\": true");
        String named = resource(type, properties + ", \"PrivateDnsName\": \"a.example.com\"");
        String modify = "ec2:ModifyVpcEndpointServiceConfiguration";
        String all = statement("Allow", "*", "*");
        deploy("CreateStack", root, asks, "CREATE_COMPLETE");
        assertUpdateRefused(plain, modify, all, tagged("Deny", modify, "ec2:Attribute/AcceptanceRequired", "false"));
        deploy("UpdateStack", root, plain, "UPDATE_COMPLETE");

        assertUndoRefused(caller(all, statement("Deny", "sns:CreateTopic", "*"),
                tagged("Deny", modify, "ec2:Attribute/RemovePrivateDnsName", "true")), named, modify);
        continueRollback(caller(all, tagged("Deny", modify, "ec2:Attribute/PrivateDnsName", "a.example.com")),
                "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private String networkLoadBalancer() {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.9.0.0/16")).vpc().vpcId();
        try (ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account,
                Region.US_EAST_1, baseUri)) {
            return elb.createLoadBalancer(request -> request.name("svc-" + suffix)
                    .type(LoadBalancerTypeEnum.NETWORK).scheme(LoadBalancerSchemeEnum.INTERNAL)
                    .subnets(subnet(vpc, "10.9.1.0/24", "us-east-1a")))
                    .loadBalancers().getFirst().loadBalancerArn();
        }
    }

    private void assertUpdateRefused(String template, String action, String... statements) {
        deploy("UpdateStack", deployer(statements), template, "UPDATE_ROLLBACK_COMPLETE");
        String reason = CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
        assertThat(reason, containsString("is not authorized to perform: ec2:"));
        assertThat(reason, containsString(action));
    }

    private void assertDeleteRefused(String action, String... statements) {
        cfn("DeleteStack", deployer(statements)).when().post("/").then().statusCode(200);
        assertThat(CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization")).status(),
                containsString("DELETE_FAILED"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }

    private Map<String, String> deployer(String... statements) {
        return caller(STACKS_ONLY, String.join(",", statements));
    }

    private String group(String direction, String cidr) {
        return resource("AWS::EC2::SecurityGroup", "\"GroupDescription\":\"stack\",\"Tags\":[{\"Key\":\"team\","
                + "\"Value\":\"red\"}],\"" + direction + "\":" + OPEN.formatted(cidr));
    }

    private String instance() {
        return ec2.runInstances(request -> request.imageId("ami-12345678").instanceType("t3.micro").minCount(1)
                .maxCount(1)).instances().getFirst().instanceId();
    }

    private String subnet(String vpc, String cidr, String zone) {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr).availabilityZone(zone)).subnet()
                .subnetId();
    }

    /** The sources of the group's rules on port 443 in that direction. */
    private Set<String> sources(String group, boolean egress) {
        List<SecurityGroupRule> rules = ec2.describeSecurityGroupRules(request -> request.filters(
                filter("group-id", group))).securityGroupRules();
        return rules.stream().filter(rule -> rule.isEgress() == egress && Integer.valueOf(443).equals(rule.toPort()))
                .map(SecurityGroupRule::cidrIpv4).collect(Collectors.toSet());
    }

    /** Of every port, so with the default rule. */
    private Set<String> egressSources(String group) {
        return ec2.describeSecurityGroupRules(request -> request.filters(filter("group-id", group))).securityGroupRules()
                .stream().filter(SecurityGroupRule::isEgress).map(SecurityGroupRule::cidrIpv4).collect(Collectors.toSet());
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private String arn(String resource) {
        return "arn:aws:ec2:us-east-1:" + account + ":" + resource;
    }

    private static String tagged(String effect, String action, String key, String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":{"
                + "\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}}";
    }
}
