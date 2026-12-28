package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatcher;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::EC2::SecurityGroup} in isolation: the attributes Ref and Fn::GetAtt read, the
 * generated name, reuse of the prior group on update, and the duplicate check that keeps an update
 * from stacking another copy of every inline rule.
 */
class Ec2SecurityGroupCfnProvisionerTest {

    private static final String TYPE = "AWS::EC2::SecurityGroup";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2SecurityGroupCfnProvisioner provisioner = new Ec2SecurityGroupCfnProvisioner(ec2);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void createPublishesGroupIdIdAndVpcId() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));
        StackResource r = resource("WebSg");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1"}
                """), ctx(null));

        assertEquals("sg-1", r.getPhysicalId());
        assertEquals(Set.of("GroupId", "Id", "VpcId", Ec2SecurityGroupCfnProvisioner.TAG_KEYS_ATTR),
                r.getAttributes().keySet());
        assertEquals("sg-1", r.getAttributes().get("GroupId"));
        assertEquals("sg-1", r.getAttributes().get("Id"));
        assertEquals("vpc-1", r.getAttributes().get("VpcId"));
    }

    @Test
    void initialDescribedIpv4AllowAllAvoidsTwoFirewallRefreshes() throws Exception {
        SecurityGroup group = group("sg-1", "worker", "worker tier", "vpc-1");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("-1");
        IpRange range = new IpRange("0.0.0.0/0");
        range.setDescription("outbound");
        permission.getIpRanges().add(range);
        group.getIpPermissionsEgress().add(permission);
        when(ec2.createSecurityGroupWithIpv4AllowAllEgress("us-east-1", "worker", "worker tier", "vpc-1",
                "outbound")).thenReturn(group);

        provisioner.provision(resource("WorkerSg"), props("""
                {"GroupName":"worker","GroupDescription":"worker tier","VpcId":"vpc-1",
                 "SecurityGroupEgress":[{"IpProtocol":"-1","CidrIp":"0.0.0.0/0","Description":"outbound"}]}
                """), ctx(null));
        verify(ec2, never()).revokeSecurityGroupEgress(anyString(), anyString(), any());
        verify(ec2, never()).authorizeSecurityGroupEgress(anyString(), anyString(), any());
    }

    /**
     * YAML's plain {@code IpProtocol: -1} is a number, not the string {@code "-1"}. IpProtocol is a String property
     * that the ordinary rule path already reads as "-1" for either form, so the allow-all fast path treats both alike.
     */
    @Test
    void numericIpv4AllowAllProtocolTakesTheSameFastPathAsItsStringForm() throws Exception {
        SecurityGroup group = group("sg-1", "worker", "worker tier", "vpc-1");
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("-1");
        IpRange range = new IpRange("0.0.0.0/0");
        range.setDescription("outbound");
        permission.getIpRanges().add(range);
        group.getIpPermissionsEgress().add(permission);
        when(ec2.createSecurityGroupWithIpv4AllowAllEgress("us-east-1", "worker", "worker tier", "vpc-1",
                "outbound")).thenReturn(group);

        provisioner.provision(resource("WorkerSg"), props("""
                {"GroupName":"worker","GroupDescription":"worker tier","VpcId":"vpc-1",
                 "SecurityGroupEgress":[{"IpProtocol":-1,"CidrIp":"0.0.0.0/0","Description":"outbound"}]}
                """), ctx(null));
        verify(ec2).createSecurityGroupWithIpv4AllowAllEgress("us-east-1", "worker", "worker tier", "vpc-1",
                "outbound");
        verify(ec2, never()).createSecurityGroup(anyString(), anyString(), anyString(), any());
        verify(ec2, never()).revokeSecurityGroupEgress(anyString(), anyString(), any());
        verify(ec2, never()).authorizeSecurityGroupEgress(anyString(), anyString(), any());
    }

    @Test
    void absentGroupNameIsGeneratedFromStackAndLogicalId() throws Exception {
        when(ec2.createSecurityGroup(eq("us-east-1"), anyString(), anyString(), any()))
                .thenReturn(group("sg-2", "generated", "Managed by CloudFormation", "vpc-default"));
        StackResource r = resource("WebSg");

        provisioner.provision(r, props("{}"), ctx(null));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(ec2).createSecurityGroup(eq("us-east-1"), name.capture(), eq("Managed by CloudFormation"), any());
        assertTrue(name.getValue().matches("my-stack-WebSg-[0-9a-f]{12}"), name.getValue());
    }

    @Test
    void updateReusesThePriorGroupInsteadOfCreatingAnother() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-1", "web", "web tier", "vpc-1")));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1"}
                """), ctx("sg-1"));

        assertEquals("sg-1", r.getPhysicalId());
        verify(ec2, never()).createSecurityGroup(anyString(), anyString(), anyString(), any());
    }

    @Test
    void updateWithoutGroupNameKeepsTheGeneratedGroupAndAddsItsRule() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-1", "my-stack-WebSg-0123456789ab", "web tier", "vpc-1")));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        provisioner.provision(r, props("""
                {"GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "192.0.2.1/32"}
                 ]}
                """), ctx("sg-1", props("""
                {"GroupDescription": "web tier", "VpcId": "vpc-1"}
                """)));

        assertEquals("sg-1", r.getPhysicalId());
        assertEquals("sg-1", r.getAttributes().get("GroupId"));
        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), anyList());
        verify(ec2, never()).createSecurityGroup(anyString(), anyString(), anyString(), any());
    }

    @Test
    void removingAnExplicitGroupNameStillCreatesAReplacement() throws Exception {
        when(ec2.createSecurityGroup(eq("us-east-1"), anyString(), eq("web tier"), eq("vpc-1")))
                .thenReturn(group("sg-new", "generated", "web tier", "vpc-1"));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-old");

        provisioner.provision(r, props("""
                {"GroupDescription": "web tier", "VpcId": "vpc-1"}
                """), ctx("sg-old", props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1"}
                """)));

        assertEquals("sg-new", r.getPhysicalId());
        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(ec2).createSecurityGroup(eq("us-east-1"), name.capture(), eq("web tier"), eq("vpc-1"));
        assertTrue(name.getValue().matches("my-stack-WebSg-[0-9a-f]{12}"), name.getValue());
    }

    @Test
    void changingAnUnnamedGroupsDescriptionStillCreatesAReplacement() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-old"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-old", "my-stack-WebSg-0123456789ab", "old tier", "vpc-1")));
        when(ec2.createSecurityGroup(eq("us-east-1"), anyString(), eq("new tier"), eq("vpc-1")))
                .thenReturn(group("sg-new", "generated", "new tier", "vpc-1"));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-old");

        provisioner.provision(r, props("""
                {"GroupDescription": "new tier", "VpcId": "vpc-1"}
                """), ctx("sg-old"));

        assertEquals("sg-new", r.getPhysicalId());
    }

    @Test
    void reservedUpdateTagsFailBeforeChangingRulesOrDeletingExistingTags() throws Exception {
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        r.getAttributes().put("GroupId", "sg-1");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [{"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443,
                                           "CidrIp": "10.0.0.0/24"}],
                 "Tags": [{"Key": "aWs:reserved", "Value": "invalid"}]}
                """), ctx("sg-1")));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        assertEquals("sg-1", r.getPhysicalId());
        assertEquals(Map.of("GroupId", "sg-1"), r.getAttributes());
        verifyNoInteractions(ec2);
    }

    @Test
    void reservedCreateTagsFailBeforeAllocatingASecurityGroup() throws Exception {
        assertThrows(AwsException.class, () -> provisioner.provision(resource("WebSg"), props("""
                {"GroupDescription": "web tier", "Tags": [{"Key": "aws:reserved", "Value": "invalid"}]}
                """), ctx(null)));

        verifyNoInteractions(ec2);
    }

    @Test
    void failedRuleAuthorizationRetiresTheGroupAllocatedByThisCreate() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-new", "web", "web tier", "vpc-1"));
        AwsException failure = new AwsException("InvalidPermission.Malformed", "invalid rule", 400);
        doThrow(failure).when(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-new"), anyList());
        StackResource r = resource("WebSg");

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(r, inlineIngress(), ctx(null))));

        verify(ec2).deleteSecurityGroup("us-east-1", "sg-new");
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void aReplacementThatCannotBeDeletedEitherIsLeftToTheCleanup() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-old"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-old", "old", "web tier", "vpc-1")));
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-new", "web", "web tier", "vpc-1"));
        AwsException failure = new AwsException("InvalidPermission.Malformed", "invalid rule", 400);
        AwsException cleanupFailure = new AwsException("DependencyViolation", "still in use", 400);
        doThrow(failure).when(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-new"), anyList());
        doThrow(cleanupFailure).when(ec2).deleteSecurityGroup("us-east-1", "sg-new");
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-old");

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(r, inlineIngress(), ctx("sg-old"))));

        assertEquals(List.of(cleanupFailure), List.of(failure.getSuppressed()));
        ProvisionContexts.assertLeftToTheCleanup(r, "sg-new");
        verify(ec2, never()).deleteSecurityGroup("us-east-1", "sg-old");
    }

    @Test
    void failedInPlaceRuleAuthorizationNeverDeletesTheExistingGroup() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-old"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-old", "web", "web tier", "vpc-1")));
        AwsException failure = new AwsException("InvalidPermission.Malformed", "invalid rule", 400);
        doThrow(failure).when(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-old"), anyList());

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(resource("WebSg"), inlineIngress(), ctx("sg-old"))));

        verify(ec2, never()).deleteSecurityGroup(anyString(), anyString());
        verify(ec2, never()).createSecurityGroup(anyString(), anyString(), anyString(), any());
    }

    @Test
    void anInlinePortThatIsNoIntegerFailsBeforeAllocatingASecurityGroup() throws Exception {
        StackResource r = resource("WebSg");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": "https", "ToPort": 443, "CidrIp": "10.0.0.0/16"}
                 ]}
                """), ctx(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("Value of property FromPort must be an integer.", failure.getMessage());
        verifyNoInteractions(ec2);
    }

    @Test
    void anInlinePortThatIsNoIntegerFailsAReplacementBeforeItMakesTheNewGroup() throws Exception {
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "new description", "VpcId": "vpc-1",
                 "SecurityGroupEgress": [
                   {"IpProtocol": "tcp", "FromPort": 443, "ToPort": "https", "CidrIp": "10.0.0.0/16"}
                 ]}
                """), ctx("sg-1")));

        assertEquals("Value of property ToPort must be an integer.", failure.getMessage());
        assertEquals("sg-1", r.getPhysicalId());
        verify(ec2, never()).createSecurityGroup(anyString(), anyString(), anyString(), any());
    }

    @Test
    void anUpdateThatLeavesARuleDoesNotReadItsPorts() throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        existing.setMaxRules(10);
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        String template = """
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1", "MaxRules": 10,
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": "https", "ToPort": 443, "CidrIp": "10.0.0.0/16"}
                 ]}
                """;

        provisioner.provision(resource("WebSg"), props(template.replace("10,", "20,")), ctx("sg-1", props(template)));

        verify(ec2).setSecurityGroupMaxRules("us-east-1", "sg-1", 20);
        verify(ec2, never()).authorizeSecurityGroupIngress(anyString(), anyString(), anyList());
    }

    @Test
    void anUpdateReplacesOnlyItsOwnRuleStoredWithPortZero() throws Exception {
        // A port given as a Ref used to be stored, and recorded as this resource's, with port 0.
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));
        String template = """
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": 0, "ToPort": 0, "CidrIp": "10.1.0.0/16"}
                 ]}
                """;
        StackResource r = resource("WebSg");
        provisioner.provision(r, props(template), ctx(null));
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        existing.getIpPermissions().add(tcp(0, "10.1.0.0/16"));
        existing.getIpPermissions().add(tcp(0, "10.9.0.0/16"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));

        ProvisionContext update = ctx("sg-1");
        JsonNode portRef = props("{\"Ref\": \"Port\"}");
        when(update.engine().resolve(portRef)).thenReturn("8000");

        provisioner.provision(r, props(template.replace("Port\": 0", "Port\": {\"Ref\": \"Port\"}")), update);

        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(8000)));
        verify(ec2, times(1)).revokeSecurityGroupIngress(anyString(), anyString(), anyList());
        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"),
                argThat(perms -> "10.1.0.0/16".equals(perms.getFirst().getIpRanges().getFirst().getCidrIp())));
    }

    @Test
    void inlineRuleTheGroupAlreadyCarriesIsNotAuthorizedAgain() throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        existing.getIpPermissions().add(tcp(80, "0.0.0.0/0"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
                   {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0"}
                 ]}
                """), ctx("sg-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IpPermission>> authorized = ArgumentCaptor.forClass(List.class);
        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), authorized.capture());
        assertEquals(1, authorized.getAllValues().size());
        assertEquals(443, authorized.getValue().get(0).getFromPort());
        verify(ec2, never()).authorizeSecurityGroupEgress(anyString(), anyString(), anyList());
    }

    /**
     * A peer named by SourceSecurityGroupName is looked up in the Region's default VPC, as EC2 resolves it on
     * authorize ("For security groups in a nondefault VPC, you must specify the group ID"). A same-named group in the
     * nondefault VPC of the group being authorized is not that peer, so a rule naming it is not taken for the id rule
     * the group carries: it goes to authorize, which refuses it, where AWS does too.
     */
    @Test
    void aPeerNameIsResolvedInTheDefaultVpcNotTheGroupsOwn() throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        existing.getIpPermissions().add(fromPeer(80, "sg-peer"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        // The lookup the provisioner used to make: the same-named peer in the group's own VPC.
        when(ec2.describeSecurityGroups("us-east-1", List.of(), List.of("peer"), Map.of()))
                .thenReturn(List.of(group("sg-peer", "peer", "peer tier", "vpc-1")));
        when(ec2.defaultVpcGroupIdByName("us-east-1", "peer")).thenReturn(Optional.empty());
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        provisioner.provision(r, props(PEER_BY_NAME), ctx("sg-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IpPermission>> authorized = ArgumentCaptor.forClass(List.class);
        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), authorized.capture());
        assertEquals("peer", authorized.getValue().getFirst().getUserIdGroupPairs().getFirst().getGroupName());
    }

    /** The default VPC holds the named peer: the rule is the id rule the group carries, so nothing is authorized. */
    @Test
    void aPeerNameTheDefaultVpcHoldsIsTheIdRuleTheGroupCarries() throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-default");
        existing.getIpPermissions().add(fromPeer(80, "sg-peer"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        when(ec2.defaultVpcGroupIdByName("us-east-1", "peer")).thenReturn(Optional.of("sg-peer"));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        provisioner.provision(r, props(PEER_BY_NAME.replace("vpc-1", "vpc-default")), ctx("sg-1"));

        verify(ec2, never()).authorizeSecurityGroupIngress(anyString(), anyString(), anyList());
    }

    private static final String PEER_BY_NAME = """
            {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
             "SecurityGroupIngress": [
               {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "SourceSecurityGroupName": "peer"}
             ]}
            """;

    private static IpPermission fromPeer(int port, String peerGroupId) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(port);
        permission.setToPort(port);
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(peerGroupId);
        permission.setUserIdGroupPairs(new ArrayList<>(List.of(pair)));
        return permission;
    }

    @Test
    void deleteDeletesTheGroup() {
        provisioner.delete(TYPE, "sg-1", "us-east-1");

        verify(ec2).deleteSecurityGroup("us-east-1", "sg-1");
    }

    @Test
    void deleteToleratesAGroupAlreadyGone() {
        doThrow(new AwsException("InvalidGroup.NotFound", "gone", 400))
                .when(ec2).deleteSecurityGroup("us-east-1", "sg-1");

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "sg-1", "us-east-1"));
    }

    @Test
    void deletePropagatesAnUnexpectedError() {
        doThrow(new AwsException("DependencyViolation", "in use", 400))
                .when(ec2).deleteSecurityGroup("us-east-1", "sg-1");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(TYPE, "sg-1", "us-east-1"));
        assertEquals("DependencyViolation", failure.getErrorCode());
    }

    @Test
    void createTagsTheGroup() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));
        StackResource r = resource("WebSg");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "Tags": [{"Key": "env", "Value": "prod"}, {"Key": "team", "Value": "web"}]}
                """), ctx(null));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> created = ArgumentCaptor.forClass(List.class);
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("sg-1")), created.capture());
        Map<String, String> tags = new HashMap<>();
        for (Tag t : created.getValue()) {
            tags.put(t.getKey(), t.getValue());
        }
        assertEquals(Map.of("env", "prod", "team", "web"), tags);
        verify(ec2, never()).deleteTags(anyString(), anyList(), anyList());
    }

    @Test
    void updateRemovesOnlyTheTagKeysItOwns() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-1", "web", "web tier", "vpc-1")));
        // team was added through EC2, outside the stack, so AWS keeps it.
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(List.of(
                tagEntry("sg-1", "env", "prod"), tagEntry("sg-1", "old", "stale"), tagEntry("sg-1", "team", "core")));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        r.getAttributes().put(Ec2SecurityGroupCfnProvisioner.TAG_KEYS_ATTR, "[\"env\",\"old\"]");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "Tags": [{"Key": "env", "Value": "prod"}]}
                """), ctx("sg-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Tag>> removed = ArgumentCaptor.forClass(List.class);
        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("sg-1")), removed.capture());
        assertEquals(1, removed.getValue().size());
        assertEquals("old", removed.getValue().get(0).getKey());
        assertEquals("[\"env\"]", r.getAttributes().get(Ec2SecurityGroupCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void aDeploymentWithoutTagsOwnsNoKeysEvenIfThePreviousTemplateNowResolvesSome() throws Exception {
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-1", "web", "web tier", "vpc-1")));
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(List.of(tagEntry("sg-1", "external", "x")));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        String untagged = """
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1"}
                """;
        provisioner.provision(r, props(untagged), ctx("sg-1"));
        assertEquals("[]", r.getAttributes().get(Ec2SecurityGroupCfnProvisioner.TAG_KEYS_ATTR));

        // The recorded empty set wins over whatever the previous Tags resolve to now, so a key that
        // deployment never wrote is not removed.
        provisioner.provision(r, props(untagged), ctx("sg-1", props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "Tags": [{"Key": "external", "Value": "x"}]}
                """)));

        verify(ec2, never()).deleteTags(anyString(), anyList(), anyList());
    }

    @Test
    void updateRevokesOnlyRulesThisResourceAuthorized() throws Exception {
        // First provision authorizes ports 80 and 443 and records them on the resource.
        SecurityGroup created = group("sg-1", "web", "web tier", "vpc-1");
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1")).thenReturn(created);
        StackResource r = resource("WebSg");
        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
                   {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0"}
                 ]}
                """), ctx(null));

        // The group now carries 80, 443, and a rule a standalone resource added (port 22) that
        // this provisioner never authorized.
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        existing.getIpPermissions().add(tcp(80, "0.0.0.0/0"));
        existing.getIpPermissions().add(tcp(443, "0.0.0.0/0"));
        existing.getIpPermissions().add(tcp(22, "10.0.0.0/8"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        r.setPhysicalId("sg-1");

        // Second provision drops 443 from the template.
        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"}
                 ]}
                """), ctx("sg-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IpPermission>> revoked = ArgumentCaptor.forClass(List.class);
        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), revoked.capture());
        assertEquals(1, revoked.getAllValues().size());
        assertEquals(443, revoked.getValue().get(0).getFromPort());
    }

    @Test
    void aRuleRecordedBeforeCidrsWereCanonicalisedIsRevokedWhenTheTemplateDropsIt() throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        existing.getIpPermissions().add(tcp(80, "0.0.0.0/0"));
        existing.getIpPermissions().add(tcp(443, "10.0.5.5/16"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        // Ownership as an earlier Floci recorded it: the CIDR spelled as the template had it.
        r.getAttributes().put(Ec2SecurityGroupCfnProvisioner.INGRESS_RULES_ATTR,
                "tcp|80|80|0.0.0.0/0|||\ntcp|443|443|10.0.5.5/16|||");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupIngress": [
                   {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"}
                 ]}
                """), ctx("sg-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IpPermission>> revoked = ArgumentCaptor.forClass(List.class);
        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), revoked.capture());
        assertEquals(443, revoked.getValue().get(0).getFromPort());
    }

    /** An earlier Floci recorded the protocol as the template spells it, with ports also where it has none. */
    @ParameterizedTest
    @CsvSource({"50|50|50, 50, ", "all|null|null, all, ", "-1|0|0, -1, ", "TCP|443|443, TCP, 443",
            "icmpv6|null|null, icmpv6, -1"})
    void aRuleRecordedAsTheTemplateSpellsItIsRevokedWhenTheTemplateDropsIt(String recorded, String protocol,
                                                                           Integer port) throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        IpPermission stored = tcp(443, "10.0.0.0/16");
        stored.setIpProtocol(protocol);
        stored.setFromPort(port);
        stored.setToPort(port);
        existing.getIpPermissions().add(stored);
        existing.getIpPermissions().add(tcp(22, "10.0.0.0/16"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        r.getAttributes().put(Ec2SecurityGroupCfnProvisioner.INGRESS_RULES_ATTR, recorded + "|10.0.0.0/16|||");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1"}
                """), ctx("sg-1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<IpPermission>> revoked = ArgumentCaptor.forClass(List.class);
        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), revoked.capture());
        assertEquals(List.of(protocol), revoked.getValue().stream().map(IpPermission::getIpProtocol).toList());
    }

    @Test
    void anExplicitAllTrafficEgressRuleMatchesTheDefaultOneStoredWithoutPorts() throws Exception {
        SecurityGroup existing = group("sg-1", "web", "web tier", "vpc-1");
        IpPermission allTraffic = new IpPermission();
        allTraffic.setIpProtocol("-1");
        allTraffic.setIpRanges(new ArrayList<>(List.of(new IpRange("0.0.0.0/0"))));
        existing.getIpPermissionsEgress().add(allTraffic);
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(existing));
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
                 "SecurityGroupEgress": [
                   {"IpProtocol": "-1", "FromPort": 0, "ToPort": 0, "CidrIp": "0.0.0.0/0"}
                 ]}
                """), ctx("sg-1"));

        verify(ec2, never()).authorizeSecurityGroupEgress(anyString(), anyString(), anyList());
    }

    private static final String WEB_80_443 = """
            {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
             "SecurityGroupIngress": [
               {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
               {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0"}
             ],
             "Tags": [{"Key": "team", "Value": "core"}]}
            """;

    private static final String WEB_80_MAX_RULES_20 = """
            {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1", "MaxRules": 20,
             "SecurityGroupIngress": [
               {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"}
             ]}
            """;

    private static final String WEB_80_443_MAX_RULES_20 = """
            {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1", "MaxRules": 20,
             "SecurityGroupIngress": [
               {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
               {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0"}
             ],
             "Tags": [{"Key": "team", "Value": "core"}]}
            """;

    private static final String WEB_80_8080 = """
            {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1",
             "SecurityGroupIngress": [
               {"IpProtocol": "tcp", "FromPort": 80, "ToPort": 80, "CidrIp": "0.0.0.0/0"},
               {"IpProtocol": "tcp", "FromPort": 8080, "ToPort": 8080, "CidrIp": "0.0.0.0/0"}
             ],
             "Tags": [{"Key": "owner", "Value": "platform"}]}
            """;

    /** A group the first deployment created from {@link #WEB_80_443}, its rule and tag records in place. */
    private StackResource createdWeb() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));
        StackResource r = resource("WebSg");
        provisioner.provision(r, props(WEB_80_443), ctx(null));
        r.setPhysicalId("sg-1");
        return r;
    }

    @Test
    void maxRulesIsSetOnTheNewGroupBeforeItsRulesAreAuthorized() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));
        StackResource r = resource("WebSg");

        provisioner.provision(r, props(WEB_80_MAX_RULES_20), ctx(null));

        InOrder order = inOrder(ec2);
        order.verify(ec2).setSecurityGroupMaxRules("us-east-1", "sg-1", 20);
        order.verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(80)));
    }

    @Test
    void aTemplateWithoutMaxRulesLeavesTheGroupsLimitAlone() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));

        provisioner.provision(resource("WebSg"), props(WEB_80_443), ctx(null));

        verify(ec2, never()).setSecurityGroupMaxRules(anyString(), anyString(), any());
    }

    @Test
    void aMaxRulesThatIsNotAnIntegerIsRefusedBeforeAnythingIsCreated() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource("WebSg"),
                props("""
                        {"GroupName": "web", "GroupDescription": "web tier", "VpcId": "vpc-1", "MaxRules": "many"}
                        """), ctx(null)));

        assertEquals("ValidationError", e.getErrorCode());
        verify(ec2, never()).createSecurityGroup(anyString(), anyString(), anyString(), any());
    }

    @Test
    void anUpdateThatChangesTheLimitSetsItAndARollbackPutsThePriorOneBack() throws Exception {
        StackResource r = createdWeb();
        SecurityGroup before = webBeforeUpdate();
        before.setMaxRules(10);
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(before));

        provisioner.provision(r, props(WEB_80_443_MAX_RULES_20), ctx("sg-1"));
        verify(ec2).setSecurityGroupMaxRules("us-east-1", "sg-1", 20);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2).setSecurityGroupMaxRules("us-east-1", "sg-1", 10);
    }

    @Test
    void anUpdateThatKeepsTheLimitDoesNotTouchIt() throws Exception {
        StackResource r = createdWeb();
        SecurityGroup before = webBeforeUpdate();
        before.setMaxRules(20);
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(before));

        provisioner.provision(r, props(WEB_80_443_MAX_RULES_20), ctx("sg-1"));

        verify(ec2, never()).setSecurityGroupMaxRules(anyString(), anyString(), any());
    }

    @Test
    void anUpdateThatDropsMaxRulesGivesTheGroupBackTheAccountQuota() throws Exception {
        StackResource r = createdWeb();
        SecurityGroup before = webBeforeUpdate();
        before.setMaxRules(20);
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(before));

        provisioner.provision(r, props(WEB_80_443), ctx("sg-1"));

        verify(ec2).setSecurityGroupMaxRules("us-east-1", "sg-1", null);
    }

    /** The group as the first deployment left it, with a port 22 rule a standalone resource added. */
    private static SecurityGroup webBeforeUpdate() {
        SecurityGroup group = group("sg-1", "web", "web tier", "vpc-1");
        group.getIpPermissions().add(tcp(80, "0.0.0.0/0"));
        group.getIpPermissions().add(tcp(443, "0.0.0.0/0"));
        group.getIpPermissions().add(tcp(22, "10.0.0.0/8"));
        return group;
    }

    @Test
    void aRolledBackUpdatePutsTheRulesTheTagsAndTheRecordsBack() throws Exception {
        StackResource r = createdWeb();
        Map<String, String> recordsBefore = new HashMap<>(r.getAttributes());
        SecurityGroup afterUpdate = group("sg-1", "web", "web tier", "vpc-1");
        afterUpdate.getIpPermissions().add(tcp(80, "0.0.0.0/0"));
        afterUpdate.getIpPermissions().add(tcp(8080, "0.0.0.0/0"));
        afterUpdate.getIpPermissions().add(tcp(22, "10.0.0.0/8"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(webBeforeUpdate()), List.of(afterUpdate));
        // external was added through EC2, outside the stack, so neither the update nor its rollback touches it.
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(
                List.of(tagEntry("sg-1", "team", "core"), tagEntry("sg-1", "external", "x")),
                List.of(tagEntry("sg-1", "team", "core"), tagEntry("sg-1", "external", "x")),
                List.of(tagEntry("sg-1", "owner", "platform"), tagEntry("sg-1", "external", "x")));

        provisioner.provision(r, props(WEB_80_8080), ctx("sg-1"));
        verify(ec2).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(8080)));
        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(443)));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(8080)));
        // 443 the first time, from the create, and again from the rollback.
        verify(ec2, times(2)).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(443)));
        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("sg-1")), argThat(tags("owner")));
        verify(ec2, times(2)).createTags(eq("us-east-1"), eq(List.of("sg-1")), argThat(tags("team")));
        verify(ec2, never()).deleteTags(anyString(), anyList(), argThat(tags("external")));
        assertEquals(recordsBefore, r.getAttributes(), "the rule and tag records are the first deployment's again");
    }

    /** An earlier Floci took rules that EC2 refuses now. */
    @Test
    void aRollbackLeavesOutARuleThatEc2Refuses() throws Exception {
        StackResource r = createdWeb();
        Map<String, String> recordsBefore = new HashMap<>(r.getAttributes());
        updateWithoutPort443(r);
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(443)))).thenThrow(
                new AwsException("InvalidParameterValue", "Invalid value for portRange.", 400));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(8080)));
        verify(ec2, times(2)).createTags(eq("us-east-1"), eq(List.of("sg-1")), argThat(tags("team")));
        assertEquals(recordsBefore, r.getAttributes());
    }

    @Test
    void aRollbackThatCannotPutARuleBackFailsAndCanBeRepeated() throws Exception {
        StackResource r = createdWeb();
        updateWithoutPort443(r);
        when(ec2.authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(443)))).thenThrow(
                new AwsException("RulesPerSecurityGroupLimitExceeded", "Too many rules", 400)).thenReturn(List.of());

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertNotNull(r.getAttributes().get(Ec2SecurityGroupCfnProvisioner.UPDATE_SNAPSHOT_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));
        assertNull(r.getAttributes().get(Ec2SecurityGroupCfnProvisioner.UPDATE_SNAPSHOT_ATTR));
    }

    private void updateWithoutPort443(StackResource r) throws Exception {
        SecurityGroup afterUpdate = group("sg-1", "web", "web tier", "vpc-1");
        afterUpdate.getIpPermissions().add(tcp(80, "0.0.0.0/0"));
        afterUpdate.getIpPermissions().add(tcp(8080, "0.0.0.0/0"));
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(webBeforeUpdate()), List.of(afterUpdate));
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(List.of(tagEntry("sg-1", "team", "core")),
                List.of(tagEntry("sg-1", "team", "core")), List.of(tagEntry("sg-1", "owner", "platform")));
        provisioner.provision(r, props(WEB_80_8080), ctx("sg-1"));
    }

    @Test
    void aRollbackDoesNotAuthorizeARuleTheGroupStillCarries() throws Exception {
        StackResource r = createdWeb();
        // The update's revoke never took effect, so 443 is still there when the rollback runs.
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(webBeforeUpdate()));
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(List.of(tagEntry("sg-1", "team", "core")));
        provisioner.provision(r, props(WEB_80_8080), ctx("sg-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2, times(1)).authorizeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(443)));
    }

    @Test
    void aSourceAPermissionOutsideTheStackAlreadyHoldsIsNeitherAuthorizedNorRolledBack() throws Exception {
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        // One permission holding two sources, as an AuthorizeSecurityGroupIngress outside the stack
        // can leave it; the template declares one of them.
        SecurityGroup group = group("sg-1", "web", "web tier", "vpc-1");
        IpPermission external = tcp(80, "0.0.0.0/0");
        external.getIpRanges().add(new IpRange("10.0.0.0/8"));
        group.getIpPermissions().add(external);
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of())).thenReturn(List.of(group));

        provisioner.provision(r, props(WEB_80_8080), ctx("sg-1"));
        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2, never()).authorizeSecurityGroupIngress(anyString(), anyString(), argThat(port(80)));
        // A revoke of 80 would take 0.0.0.0/0 out of the permission that held it before the update.
        verify(ec2, never()).revokeSecurityGroupIngress(anyString(), anyString(), argThat(port(80)));
        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(8080)));
    }

    @Test
    void aRollbackPutsBackATagThatHadNoValue() throws Exception {
        StackResource r = resource("WebSg");
        r.setPhysicalId("sg-1");
        r.getAttributes().put(Ec2SecurityGroupCfnProvisioner.TAG_KEYS_ATTR, "[\"owner\"]");
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(group("sg-1", "web", "web tier", "vpc-1")));
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(
                List.of(tagEntry("sg-1", "owner", null)),
                List.of(tagEntry("sg-1", "owner", null)),
                List.of(tagEntry("sg-1", "owner", "platform")));

        provisioner.provision(r, props(WEB_80_8080), ctx("sg-1"));
        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).createTags(eq("us-east-1"), eq(List.of("sg-1")), argThat(actual -> actual.size() == 1
                && "owner".equals(actual.getFirst().getKey()) && actual.getFirst().getValue() == null));
    }

    @Test
    void aFailedStepPutsAReusedGroupBackBeforeTheFailurePropagates() throws Exception {
        StackResource r = createdWeb();
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(webBeforeUpdate()));
        when(ec2.describeTags(eq("us-east-1"), any())).thenReturn(List.of(tagEntry("sg-1", "team", "core")));
        doThrow(new AwsException("InternalError", "ec2 is down", 500))
                .when(ec2).createTags(eq("us-east-1"), eq(List.of("sg-1")), argThat(tags("owner")));

        assertThrows(AwsException.class, () -> provisioner.provision(r, props(WEB_80_8080), ctx("sg-1")));

        verify(ec2).revokeSecurityGroupIngress(eq("us-east-1"), eq("sg-1"), argThat(port(8080)));
        assertFalse(r.getAttributes().containsKey(Ec2SecurityGroupCfnProvisioner.UPDATE_SNAPSHOT_ATTR));
        verify(ec2, never()).deleteSecurityGroup(anyString(), anyString());
    }

    @Test
    void aFailedTagWriteOnANewGroupDeletesIt() throws Exception {
        when(ec2.createSecurityGroup("us-east-1", "web", "web tier", "vpc-1"))
                .thenReturn(group("sg-1", "web", "web tier", "vpc-1"));
        doThrow(new AwsException("InternalError", "ec2 is down", 500))
                .when(ec2).createTags(anyString(), anyList(), anyList());

        assertThrows(AwsException.class, () -> provisioner.provision(resource("WebSg"), props(WEB_80_443), ctx(null)));

        verify(ec2).deleteSecurityGroup("us-east-1", "sg-1");
    }

    @Test
    void aReplacedGroupRestoresItsPriorIdentityOnRollback() throws Exception {
        StackResource r = createdWeb();
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(webBeforeUpdate()));
        when(ec2.createSecurityGroup("us-east-1", "web", "new description", "vpc-1"))
                .thenReturn(group("sg-2", "web", "new description", "vpc-1"));

        provisioner.provision(r, props("""
                {"GroupName": "web", "GroupDescription": "new description", "VpcId": "vpc-1"}
                """), ctx("sg-1"));

        assertEquals("sg-2", r.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("sg-1", r.getPhysicalId());
        assertEquals("sg-1", r.getAttributes().get("GroupId"));
        verify(ec2).deleteSecurityGroup("us-east-1", "sg-2");
        verify(ec2, never()).deleteSecurityGroup("us-east-1", "sg-1");
    }

    @Test
    void aCommittedOrClearedUpdateDropsTheSnapshot() throws Exception {
        StackResource r = createdWeb();
        when(ec2.describeSecurityGroups("us-east-1", List.of("sg-1"), List.of(), Map.of()))
                .thenReturn(List.of(webBeforeUpdate()));
        provisioner.provision(r, props(WEB_80_8080), ctx("sg-1"));
        assertTrue(r.getAttributes().containsKey(Ec2SecurityGroupCfnProvisioner.UPDATE_SNAPSHOT_ATTR));

        provisioner.completeUpdate(r);
        assertFalse(r.getAttributes().containsKey(Ec2SecurityGroupCfnProvisioner.UPDATE_SNAPSHOT_ATTR));

        provisioner.provision(r, props(WEB_80_443), ctx("sg-1"));
        provisioner.clearUpdate(r);
        assertFalse(r.getAttributes().containsKey(Ec2SecurityGroupCfnProvisioner.UPDATE_SNAPSHOT_ATTR));
    }

    private static ArgumentMatcher<List<IpPermission>> port(int port) {
        return perms -> perms != null && perms.size() == 1 && perms.getFirst().getFromPort() == port;
    }

    private static ArgumentMatcher<List<Tag>> tags(String... keys) {
        return actual -> actual != null
                && actual.stream().map(Tag::getKey).collect(Collectors.toSet()).equals(Set.of(keys));
    }

    private static Map<String, String> tagEntry(String resourceId, String key, String value) {
        Map<String, String> entry = new HashMap<>();
        entry.put("resourceId", resourceId);
        entry.put("key", key);
        entry.put("value", value);
        return entry;
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return ctx(priorPhysicalId, null);
    }

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "my-stack",
                priorPhysicalId, event -> {}, priorProperties);
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }

    private JsonNode inlineIngress() throws Exception {
        return props("""
                {"GroupName":"web","GroupDescription":"web tier","VpcId":"vpc-1",
                 "SecurityGroupIngress":[
                   {"IpProtocol":"tcp","FromPort":443,"ToPort":443,"CidrIp":"192.0.2.1/32"}
                 ]}
                """);
    }

    private static StackResource resource(String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static SecurityGroup group(String id, String name, String description, String vpcId) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(id);
        group.setGroupName(name);
        group.setDescription(description);
        group.setVpcId(vpcId);
        group.setIpPermissions(new ArrayList<>());
        group.setIpPermissionsEgress(new ArrayList<>());
        return group;
    }

    private static IpPermission tcp(int port, String cidr) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("tcp");
        permission.setFromPort(port);
        permission.setToPort(port);
        permission.setIpRanges(new ArrayList<>(List.of(new IpRange(cidr))));
        return permission;
    }
}
