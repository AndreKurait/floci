package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkAclAssociation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The EC2 network ACL family provisioner in isolation: one mocked service instead of the
 * ~30 the monolithic provisioner needed.
 */
class Ec2NetworkAclCfnProvisionerTest {

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2NetworkAclCfnProvisioner provisioner = new Ec2NetworkAclCfnProvisioner(ec2);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        // The engine is a collaborator; scalars resolve to their text and {"Ref": "X"} nodes
        // resolve to "resolved-X", enough to prove every property goes through the engine.
        // {"Ref": "AWS::NoValue"} resolves to "", as it does in the real engine.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node == null) {
                return null;
            }
            if (node.isObject() && node.has("Ref")) {
                String ref = node.get("Ref").asString();
                return "AWS::NoValue".equals(ref) ? "" : "resolved-" + ref;
            }
            return node.asString();
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private static NetworkAcl acl(String aclId, String vpcId, boolean isDefault, NetworkAclAssociation... assocs) {
        NetworkAcl acl = new NetworkAcl();
        acl.setNetworkAclId(aclId);
        acl.setVpcId(vpcId);
        acl.setDefault(isDefault);
        acl.setAssociations(List.of(assocs));
        return acl;
    }

    private static NetworkAclAssociation assoc(String assocId, String aclId, String subnetId) {
        NetworkAclAssociation a = new NetworkAclAssociation();
        a.setNetworkAclAssociationId(assocId);
        a.setNetworkAclId(aclId);
        a.setSubnetId(subnetId);
        return a;
    }

    @Test
    void networkAclSetsPhysicalIdAndIdAttribute() {
        when(ec2.createNetworkAcl("us-east-1", "vpc-123")).thenReturn(acl("acl-abc", "vpc-123", false));
        StackResource r = resource("AWS::EC2::NetworkAcl", "Acl");
        ObjectNode props = mapper.createObjectNode().put("VpcId", "vpc-123");

        provisioner.provision(r, props, ctx());

        assertEquals("acl-abc", r.getPhysicalId());
        assertEquals("acl-abc", r.getAttributes().get("Id"));
    }

    @Test
    void aclEntryResolvesEveryPropertyThroughTheEngine() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode();
        props.set("NetworkAclId", mapper.createObjectNode().put("Ref", "Acl"));
        // RuleNumber/Egress/PortRange arrive as intrinsics too: they must resolve, not be read raw.
        props.set("RuleNumber", mapper.createObjectNode().put("Ref", "Rule"));
        props.put("Protocol", "6");
        props.put("RuleAction", "deny");
        props.put("Egress", true);
        props.put("CidrBlock", "0.0.0.0/0");
        ObjectNode portRange = mapper.createObjectNode();
        portRange.set("From", mapper.createObjectNode().put("Ref", "Port"));
        portRange.put("To", 22);
        props.set("PortRange", portRange);

        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node.isObject() && node.has("Ref")) {
                return switch (node.get("Ref").asString()) {
                    case "Acl" -> "acl-abc";
                    case "Rule" -> "150";
                    case "Port" -> "22";
                    default -> "";
                };
            }
            return node.asString();
        });
        provisioner.provision(r, props, new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack"));

        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 150, "6", "deny", true,
                "0.0.0.0/0", null, null, null, 22, 22, false);
        assertEquals("acl-abc|150|egress", r.getPhysicalId());
    }

    @Test
    void aclEntryDefaultsMatchPriorBehavior() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode().put("NetworkAclId", "acl-abc");

        provisioner.provision(r, props, ctx());

        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 100, "-1", null, false,
                null, null, null, null, null, null, false);
        assertEquals("acl-abc|100|ingress", r.getPhysicalId());
    }

    @Test
    void aclEntryPassesIpv6CidrBlockThrough() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode()
                .put("NetworkAclId", "acl-abc")
                .put("RuleNumber", 101)
                .put("Protocol", "-1")
                .put("RuleAction", "allow")
                .put("Ipv6CidrBlock", "::/0");

        provisioner.provision(r, props, ctx());

        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 101, "-1", "allow", false,
                null, "::/0", null, null, null, null, false);
    }

    @Test
    void aclEntryPassesIcmpTypeAndCodeThrough() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode()
                .put("NetworkAclId", "acl-abc")
                .put("RuleNumber", 110)
                .put("Protocol", "1")
                .put("RuleAction", "allow")
                .put("CidrBlock", "0.0.0.0/0");
        props.set("Icmp", mapper.createObjectNode().put("Type", 8).put("Code", -1));

        provisioner.provision(r, props, ctx());

        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 110, "1", "allow", false,
                "0.0.0.0/0", null, 8, -1, null, null, false);
    }

    @Test
    void aclEntryOmitsIcmpTypeAndCodeThatResolveToNoValue() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode()
                .put("NetworkAclId", "acl-abc")
                .put("RuleNumber", 120)
                .put("Protocol", "1")
                .put("RuleAction", "allow")
                .put("CidrBlock", "0.0.0.0/0");
        ObjectNode icmp = mapper.createObjectNode();
        icmp.set("Type", mapper.createObjectNode().put("Ref", "AWS::NoValue"));
        icmp.set("Code", mapper.createObjectNode().put("Ref", "AWS::NoValue"));
        props.set("Icmp", icmp);

        provisioner.provision(r, props, ctx());

        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 120, "1", "allow", false,
                "0.0.0.0/0", null, null, null, null, null, false);
    }

    @Test
    void aclEntryOmitsPortRangeAndRuleNumberThatResolveToNoValue() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode()
                .put("NetworkAclId", "acl-abc")
                .put("Protocol", "6")
                .put("RuleAction", "allow")
                .put("CidrBlock", "0.0.0.0/0");
        props.set("RuleNumber", mapper.createObjectNode().put("Ref", "AWS::NoValue"));
        ObjectNode portRange = mapper.createObjectNode();
        portRange.set("From", mapper.createObjectNode().put("Ref", "AWS::NoValue"));
        portRange.set("To", mapper.createObjectNode().put("Ref", "AWS::NoValue"));
        props.set("PortRange", portRange);

        provisioner.provision(r, props, ctx());

        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 100, "6", "allow", false,
                "0.0.0.0/0", null, null, null, null, null, false);
    }

    /**
     * Id is the type's primaryIdentifier and its only schema readOnlyProperty. It went unset for a
     * long time because the sibling NetworkAcl arm sets one too, and the coverage scan read the
     * class as a whole, so the gap never reached getatt-attribute-gaps.tsv.
     */
    @Test
    void aclEntrySetsTheIdAttributeItsSchemaDeclares() {
        StackResource r = resource("AWS::EC2::NetworkAclEntry", "Entry");
        ObjectNode props = mapper.createObjectNode()
                .put("NetworkAclId", "acl-abc")
                .put("RuleNumber", 150)
                .put("Egress", true);

        provisioner.provision(r, props, ctx());

        assertEquals("acl-abc|150|egress", r.getPhysicalId());
        assertEquals("acl-abc|150|egress", r.getAttributes().get("Id"));
        assertEquals(Set.of("Id"), r.getAttributes().keySet());
    }

    // Catches: an entry write that replaces whatever holds its key, so a create or a key-changing update
    // overwrote an entry the stack still had and the cleanup of the old key then deleted the new one.
    @Test
    void aclEntryRewritesItsKeyOnlyWhenTheResourceAlreadyHoldsIt() {
        ObjectNode props = mapper.createObjectNode().put("NetworkAclId", "acl-abc").put("RuleNumber", 150);
        ProvisionContext sameKey = updateCtx("acl-abc|150|ingress");
        ProvisionContext otherKey = updateCtx("acl-abc|140|ingress");

        provisioner.provision(resource("AWS::EC2::NetworkAclEntry", "Same"), props, sameKey);
        verify(ec2).createNetworkAclEntry("us-east-1", "acl-abc", 150, "-1", null, false,
                null, null, null, null, null, null, true);

        provisioner.provision(resource("AWS::EC2::NetworkAclEntry", "Moved"), props, otherKey);
        provisioner.provision(resource("AWS::EC2::NetworkAclEntry", "Added"), props, ctx());
        verify(ec2, times(2)).createNetworkAclEntry("us-east-1", "acl-abc", 150, "-1", null, false,
                null, null, null, null, null, null, false);
    }

    // Catches: a stack that an earlier version gave an entry EC2 refuses now, whose update failed, ended in
    // UPDATE_ROLLBACK_FAILED with the entry of the update that failed.
    @Test
    void aRollbackPutsAnEntryBackThatIsRefusedToday() {
        ObjectNode props = mapper.createObjectNode().put("NetworkAclId", "acl-abc").put("RuleNumber", 150)
                .put("Protocol", "tcp").put("RuleAction", "deny").put("CidrBlock", "10.0.0.0/8");
        ProvisionContext update = updateCtx("acl-abc|150|ingress");
        ProvisionContext rollback = new ProvisionContext(update.engine(), update.region(), update.accountId(),
                update.stackName(), update.priorPhysicalId(), update.progress(), update.priorProperties(),
                update.changes(), update.delegatedRoleBoundaryArn(), update.priorEngine(), update.updatePolicy(),
                update.priorUpdatePolicy(), new CfnPassedRoles(null, true), update.handlerWork(),
                update.updateReplacePolicy(), update.refusesReplacement());

        provisioner.provision(resource("AWS::EC2::NetworkAclEntry", "Entry"), props, rollback);

        verify(ec2).restoreNetworkAclEntry("us-east-1", "acl-abc", 150, "tcp", "deny", false, "10.0.0.0/8", null,
                null, null, null, null);
        verifyNoMoreInteractions(ec2);
    }

    @Test
    void updateReusesTheAclThisStackAlreadyCreated() {
        StackResource r = resource("AWS::EC2::NetworkAcl", "Acl");
        r.setPhysicalId("acl-abc");
        when(ec2.describeNetworkAcls("us-east-1", List.of("acl-abc"), Map.of()))
                .thenReturn(List.of(acl("acl-abc", "vpc-123", false)));
        ObjectNode props = mapper.createObjectNode().put("VpcId", "vpc-123");

        provisioner.provision(r, props, ctx());

        // A second ACL here would orphan the first permanently: nothing else references it.
        verify(ec2, never()).createNetworkAcl(any(), any());
        assertEquals("acl-abc", r.getPhysicalId());
        assertEquals("acl-abc", r.getAttributes().get("Id"));
    }

    @Test
    void updateRecreatesAnAclRemovedOutOfBand() {
        StackResource r = resource("AWS::EC2::NetworkAcl", "Acl");
        r.setPhysicalId("acl-gone");
        when(ec2.describeNetworkAcls("us-east-1", List.of("acl-gone"), Map.of()))
                .thenReturn(List.of());
        when(ec2.createNetworkAcl("us-east-1", "vpc-123")).thenReturn(acl("acl-new", "vpc-123", false));
        ObjectNode props = mapper.createObjectNode().put("VpcId", "vpc-123");

        provisioner.provision(r, props, ctx());

        assertEquals("acl-new", r.getPhysicalId());
        assertEquals("acl-new", r.getAttributes().get("Id"));
    }

    @Test
    void anotherVpcMakesAnotherAclAndTheOldOneIsDeletedOnceTheUpdateIsDone() {
        StackResource r = movedToAnotherVpc();
        assertEquals("acl-new", r.getPhysicalId());
        assertEquals("acl-new", r.getAttributes().get("Id"));
        verify(ec2, never()).deleteNetworkAcl(any(), any());

        assertNull(provisioner.completeUpdate(r).failureReason());

        verify(ec2).deleteNetworkAcl("us-east-1", "acl-abc");
        verify(ec2, never()).deleteNetworkAcl("us-east-1", "acl-new");
        assertEquals("acl-new", r.getPhysicalId());
    }

    @Test
    void aRollbackDeletesTheAclOfTheOtherVpcAndNamesThePriorOneAgain() {
        StackResource r = movedToAnotherVpc();

        assertTrue(provisioner.rollbackUpdate(r));

        verify(ec2).deleteNetworkAcl("us-east-1", "acl-new");
        verify(ec2, never()).deleteNetworkAcl("us-east-1", "acl-abc");
        assertEquals("acl-abc", r.getPhysicalId());
        assertEquals("acl-abc", r.getAttributes().get("Id"));
        assertEquals("[\"old\"]", r.getAttributes().get(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR));
    }

    /** The stack's {@code acl-abc} of vpc-123, tagged with the key {@code old}, updated to vpc-456. */
    private StackResource movedToAnotherVpc() {
        StackResource r = reusedAclWithTags(Map.of("old", "gone"));
        r.getAttributes().put("Id", "acl-abc");
        r.getAttributes().put(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR, "[\"old\"]");
        when(ec2.createNetworkAcl("us-east-1", "vpc-456")).thenReturn(acl("acl-new", "vpc-456", false));
        return ProvisionContexts.provisionUpdate(provisioner, r,
                mapper.createObjectNode().put("VpcId", "vpc-456"), updateCtx("acl-abc", "old"));
    }

    /** A create whose properties resolve as written, which the tag properties need. */
    private static ProvisionContext createCtx() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "my-stack");
    }

    /** An update of the stack resource at {@code priorId} whose previous template declared {@code priorTagKeys}. */
    private ProvisionContext updateCtx(String priorId, String... priorTagKeys) {
        ObjectNode priorProps = mapper.createObjectNode().put("VpcId", "vpc-123");
        for (String key : priorTagKeys) {
            priorProps.withArray("Tags").addObject().put("Key", key).put("Value", "prior");
        }
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "my-stack",
                priorId, event -> { }, priorProps, null, null, null);
    }

    /** Tag has no equals, so a tag list is matched on its one key and value. */
    private static List<Tag> tags(String key, String value) {
        return argThat(tags -> tags.size() == 1 && key.equals(tags.get(0).getKey())
                && value.equals(tags.get(0).getValue()));
    }

    /** A stack resource pointing at a stored ACL that EC2 reports {@code tags} on. */
    private StackResource reusedAclWithTags(Map<String, String> tags) {
        StackResource r = resource("AWS::EC2::NetworkAcl", "Acl");
        r.setPhysicalId("acl-abc");
        when(ec2.describeNetworkAcls("us-east-1", List.of("acl-abc"), Map.of()))
                .thenReturn(List.of(acl("acl-abc", "vpc-123", false)));
        when(ec2.describeTags("us-east-1", Map.of("resource-id", List.of("acl-abc"))))
                .thenReturn(new TreeMap<>(tags).entrySet().stream()
                        .map(tag -> Map.of("key", tag.getKey(), "value", tag.getValue())).toList());
        return r;
    }

    private ObjectNode propsWithTeamTag() {
        ObjectNode props = mapper.createObjectNode().put("VpcId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "core");
        return props;
    }

    @Test
    void createTagsTheNewNetworkAcl() {
        when(ec2.createNetworkAcl("us-east-1", "vpc-123")).thenReturn(acl("acl-abc", "vpc-123", false));
        StackResource r = resource("AWS::EC2::NetworkAcl", "Acl");

        provisioner.provision(r, propsWithTeamTag(), createCtx());

        verify(ec2).createTags(eq("us-east-1"), eq(List.of("acl-abc")), tags("team", "core"));
        assertEquals("[\"team\"]", r.getAttributes().get(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void updateReplacesTheTemplatesKeysAndKeepsATagAddedOutsideTheStack() {
        StackResource r = reusedAclWithTags(Map.of("old", "gone", "external", "preserve"));

        provisioner.provision(r, propsWithTeamTag(), updateCtx("acl-abc", "old"));

        // Tags are the one property an update changes in place, so the ACL is kept, not replaced.
        verify(ec2, never()).createNetworkAcl(any(), any());
        // Only the key the previous template owned goes; AWS keeps one added through EC2.
        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("acl-abc")), tags("old", "gone"));
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("acl-abc")), tags("team", "core"));
    }

    @Test
    void droppingTheTemplatesTagsKeepsATagAddedOutsideTheStack() {
        StackResource r = reusedAclWithTags(Map.of("team", "core", "external", "preserve"));

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", "vpc-123"), updateCtx("acl-abc", "team"));

        verify(ec2).deleteTags(eq("us-east-1"), eq(List.of("acl-abc")), tags("team", "core"));
        verify(ec2, never()).createTags(anyString(), any(), any());
    }

    @Test
    void aReservedTagKeyCreatesNoNetworkAcl() {
        ObjectNode props = mapper.createObjectNode().put("VpcId", "vpc-123");
        props.putArray("Tags").addObject().put("Key", "aws:reserved").put("Value", "x");

        assertThrows(AwsException.class, () -> provisioner.provision(resource("AWS::EC2::NetworkAcl", "Acl"),
                props, createCtx()));

        verify(ec2, never()).createNetworkAcl(any(), any());
    }

    @Test
    void aFailedTagWriteDeletesTheNewNetworkAcl() {
        when(ec2.createNetworkAcl("us-east-1", "vpc-123")).thenReturn(acl("acl-abc", "vpc-123", false));
        doThrow(new AwsException("InternalError", "tag store down", 500))
                .when(ec2).createTags(anyString(), any(), any());

        assertThrows(AwsException.class, () -> provisioner.provision(resource("AWS::EC2::NetworkAcl", "Acl"),
                propsWithTeamTag(), createCtx()));

        // Otherwise the ACL outlives the failed stack, which recorded no id to delete.
        verify(ec2).deleteNetworkAcl("us-east-1", "acl-abc");
    }

    @Test
    void rollbackPutsBackTheTagsAnUpdateChanged() {
        StackResource r = reusedAclWithTags(Map.of("old", "gone", "external", "preserve"));
        r.getAttributes().put(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR, "[\"old\"]");
        provisioner.provision(r, propsWithTeamTag(), updateCtx("acl-abc", "old"));
        assertTrue(r.getAttributes().containsKey(CfnRollback.NETWORK_ACL_UPDATE_SNAPSHOT_ATTR));

        // A later resource failed the update, so the stack rolls this one back.
        assertTrue(provisioner.rollbackUpdate(r));

        // The touched keys go back; the external tag was never touched, so it is not rewritten.
        verify(ec2).createTags(eq("us-east-1"), eq(List.of("acl-abc")), tags("old", "gone"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.NETWORK_ACL_UPDATE_SNAPSHOT_ATTR));
        assertEquals("[\"old\"]", r.getAttributes().get(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void anUnchangedReuseLeavesNoTagSnapshot() {
        StackResource r = reusedAclWithTags(Map.of("team", "core", "external", "preserve"));

        provisioner.provision(r, propsWithTeamTag(), updateCtx("acl-abc", "team"));

        assertFalse(r.getAttributes().containsKey(CfnRollback.NETWORK_ACL_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(ec2, never()).deleteTags(anyString(), any(), any());
    }

    @Test
    void aCommittedUpdateDropsTheTagSnapshot() {
        StackResource r = reusedAclWithTags(Map.of("old", "gone"));
        provisioner.provision(r, propsWithTeamTag(), updateCtx("acl-abc", "old"));

        provisioner.completeUpdate(r);

        assertFalse(r.getAttributes().containsKey(CfnRollback.NETWORK_ACL_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackDeletesTheAclAnUpdateRecreatedAndNamesThePriorOneAgain() {
        StackResource r = resource("AWS::EC2::NetworkAcl", "Acl");
        r.setPhysicalId("acl-gone");
        r.getAttributes().put("Id", "acl-gone");
        r.getAttributes().put(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR, "[\"old\"]");
        when(ec2.describeNetworkAcls("us-east-1", List.of("acl-gone"), Map.of())).thenReturn(List.of());
        when(ec2.createNetworkAcl("us-east-1", "vpc-123")).thenReturn(acl("acl-new", "vpc-123", false));

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, propsWithTeamTag(),
                updateCtx("acl-gone", "old"));
        assertEquals("acl-new", updated.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(ec2).deleteNetworkAcl("us-east-1", "acl-new");
        assertEquals("acl-gone", updated.getPhysicalId());
        assertEquals("acl-gone", updated.getAttributes().get("Id"));
        assertEquals("[\"old\"]", updated.getAttributes().get(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR));
        assertFalse(updated.getAttributes().containsKey(CfnRollback.NETWORK_ACL_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aTagFreeNetworkAclOwnsNoKeysAndTouchesNoTags() {
        StackResource r = reusedAclWithTags(Map.of("external", "preserve"));

        provisioner.provision(r, mapper.createObjectNode().put("VpcId", "vpc-123"), updateCtx("acl-abc"));

        verify(ec2, never()).createTags(anyString(), any(), any());
        verify(ec2, never()).deleteTags(anyString(), any(), any());
        assertEquals("[]", r.getAttributes().get(Ec2NetworkAclCfnProvisioner.TAG_KEYS_ATTR));
    }

    @Test
    void subnetAssociationReplacesTheSubnetsLiveAssociation() {
        when(ec2.describeNetworkAcls(eq("us-east-1"), eq(List.of()), anyMap()))
                .thenReturn(List.of(acl("acl-default", "vpc-123", true,
                        assoc("aclassoc-1", "acl-default", "subnet-1"))));
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-1", "acl-abc"))
                .thenReturn(assoc("aclassoc-2", "acl-abc", "subnet-1"));
        StackResource r = resource("AWS::EC2::SubnetNetworkAclAssociation", "Assoc");
        ObjectNode props = mapper.createObjectNode()
                .put("SubnetId", "subnet-1")
                .put("NetworkAclId", "acl-abc");

        provisioner.provision(r, props, ctx());

        assertEquals("aclassoc-2", r.getPhysicalId());
        assertEquals("aclassoc-2", r.getAttributes().get("AssociationId"));
    }

    @Test
    void deleteNetworkAclDelegatesToService() {
        provisioner.delete("AWS::EC2::NetworkAcl", "acl-abc", "us-east-1");
        verify(ec2).deleteNetworkAcl("us-east-1", "acl-abc");
    }

    @Test
    void deleteAclEntryParsesThePhysicalId() {
        provisioner.delete("AWS::EC2::NetworkAclEntry", "acl-abc|150|egress", "us-east-1");
        verify(ec2).deleteNetworkAclEntry("us-east-1", "acl-abc", 150, true);
    }

    @Test
    void deleteSubnetAssociationRevertsToTheDefaultAcl() {
        when(ec2.describeNetworkAcls("us-east-1", List.of(),
                Map.of("association.network-acl-association-id", List.of("aclassoc-2"))))
                .thenReturn(List.of(acl("acl-abc", "vpc-123", false,
                        assoc("aclassoc-2", "acl-abc", "subnet-1"))));
        when(ec2.describeNetworkAcls("us-east-1", List.of(),
                Map.of("vpc-id", List.of("vpc-123"), "default", List.of("true"))))
                .thenReturn(List.of(acl("acl-default", "vpc-123", true)));

        provisioner.delete("AWS::EC2::SubnetNetworkAclAssociation", "aclassoc-2", "us-east-1");

        verify(ec2).replaceNetworkAclAssociation("us-east-1", "aclassoc-2", "acl-default");
    }

    @Test
    void deleteSubnetAssociationIsANoOpWhenAlreadyGone() {
        when(ec2.describeNetworkAcls(eq("us-east-1"), eq(List.of()), anyMap())).thenReturn(List.of());

        provisioner.delete("AWS::EC2::SubnetNetworkAclAssociation", "aclassoc-2", "us-east-1");

        verify(ec2, never()).replaceNetworkAclAssociation(any(), any(), any());
    }

    private static final String ASSOCIATION_SNAPSHOT = CfnRollback.NETWORK_ACL_ASSOCIATION_UPDATE_SNAPSHOT_ATTR;
    private static final String REPLACE_ASSOCIATION = "ec2:ReplaceNetworkAclAssociation";

    private ObjectNode association(String subnetId, String aclId) {
        return mapper.createObjectNode().put("SubnetId", subnetId).put("NetworkAclId", aclId);
    }

    private StackResource namedAssociation(String associationId) {
        StackResource r = resource("AWS::EC2::SubnetNetworkAclAssociation", "Assoc");
        r.setPhysicalId(associationId);
        r.getAttributes().put("AssociationId", associationId);
        return r;
    }

    /** subnet-1 on acl-old through aclassoc-1, which the stack names, then moved onto acl-new as aclassoc-2. */
    private StackResource subnetMovedOntoANewAcl() {
        return subnetMovedOntoANewAcl(InlineMocks.inlineMock(CfnHandlerWork.class));
    }

    private StackResource subnetMovedOntoANewAcl(CfnHandlerWork work) {
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of()))
                .thenReturn(List.of(acl("acl-old", "vpc-123", false, assoc("aclassoc-1", "acl-old", "subnet-1"))));
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-1", "acl-new"))
                .thenReturn(assoc("aclassoc-2", "acl-new", "subnet-1"));
        StackResource r = namedAssociation("aclassoc-1");
        provisioner.provision(r, association("subnet-1", "acl-new"),
                ProvisionContexts.asking(work, updateCtx("aclassoc-1")));
        assertEquals("aclassoc-2", r.getPhysicalId());
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of()))
                .thenReturn(List.of(acl("acl-new", "vpc-123", false, assoc("aclassoc-2", "acl-new", "subnet-1"))));
        return r;
    }

    @Test
    void aSubnetIsMovedOnlyWhereTheCallerMayReplaceItsLiveAssociation() {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        doThrow(new AwsException("AccessDenied", "not allowed", 403)).when(work)
                .requireCall(any(), eq(REPLACE_ASSOCIATION), eq(replacing("aclassoc-1", "acl-new")), any(), eq(false));
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of()))
                .thenReturn(List.of(acl("acl-old", "vpc-123", false, assoc("aclassoc-1", "acl-old", "subnet-1"))));

        for (String prior : new String[]{null, "aclassoc-1"}) {
            StackResource r = resource("AWS::EC2::SubnetNetworkAclAssociation", "Assoc");
            r.setPhysicalId(prior);
            AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r,
                    association("subnet-1", "acl-new"), ProvisionContexts.asking(work, updateCtx(prior))));
            assertEquals("AccessDenied", refused.getErrorCode());
            assertEquals(prior, r.getPhysicalId());
        }
        verify(ec2, never()).replaceNetworkAclAssociation(any(), any(), any());
        verify(work, never()).undoneBy(any(), eq(REPLACE_ASSOCIATION), any(), any());
    }

    @Test
    void theRollbackOfAMoveAsksToPutTheNewAssociationBackOnTheFormerAcl() {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);

        subnetMovedOntoANewAcl(work);

        verify(work).requireCall(any(), eq(REPLACE_ASSOCIATION), eq(replacing("aclassoc-1", "acl-new")), any(),
                eq(false));
        verify(work).undoneBy(any(), eq(REPLACE_ASSOCIATION), eq(replacing("aclassoc-2", "acl-old")), any());
    }

    private ObjectNode replacing(String associationId, String aclId) {
        return mapper.createObjectNode().put("AssociationId", associationId).put("NetworkAclId", aclId);
    }

    @Test
    void rollbackOfAMovedAssociationPutsTheSubnetBackOnTheAclItWasOn() {
        StackResource r = subnetMovedOntoANewAcl();
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-2", "acl-old"))
                .thenReturn(assoc("aclassoc-3", "acl-old", "subnet-1"));

        assertTrue(provisioner.rollbackUpdate(r));

        // Catches: a rollback that deleted the new association, which leaves the subnet on the VPC's default
        // ACL, or that failed for want of a snapshot, so a subnet the stack had put behind deny rules stays
        // open to all traffic or the stack stops in UPDATE_ROLLBACK_FAILED.
        verify(ec2).replaceNetworkAclAssociation("us-east-1", "aclassoc-2", "acl-old");
        assertEquals("aclassoc-3", r.getPhysicalId());
        assertEquals("aclassoc-3", r.getAttributes().get("AssociationId"));
        assertFalse(r.getAttributes().containsKey(ASSOCIATION_SNAPSHOT));
    }

    @Test
    void rollbackOfAnAssociationPointedAtAnotherSubnetFreesTheNewOneAndLeavesTheOld() {
        NetworkAcl aclA = acl("acl-a", "vpc-123", false, assoc("aclassoc-1", "acl-a", "subnet-1"));
        NetworkAcl standard = acl("acl-default", "vpc-123", true, assoc("aclassoc-9", "acl-default", "subnet-2"));
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of())).thenReturn(List.of(aclA, standard));
        when(ec2.describeNetworkAcls("us-east-1", List.of(),
                Map.of("association.network-acl-association-id", List.of("aclassoc-1")))).thenReturn(List.of(aclA));
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-9", "acl-a"))
                .thenReturn(assoc("aclassoc-10", "acl-a", "subnet-2"));
        StackResource r = namedAssociation("aclassoc-1");
        provisioner.provision(r, association("subnet-2", "acl-a"), updateCtx("aclassoc-1"));
        assertEquals("aclassoc-10", r.getPhysicalId());
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of())).thenReturn(List.of(
                acl("acl-a", "vpc-123", false, assoc("aclassoc-1", "acl-a", "subnet-1"),
                        assoc("aclassoc-10", "acl-a", "subnet-2")),
                acl("acl-default", "vpc-123", true)));
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-10", "acl-default"))
                .thenReturn(assoc("aclassoc-11", "acl-default", "subnet-2"));

        assertTrue(provisioner.rollbackUpdate(r));

        // Catches: a rollback that left the subnet the update moved onto the new ACL, or touched the first
        // subnet, whose association the update never changed, or named the association it created.
        verify(ec2).replaceNetworkAclAssociation("us-east-1", "aclassoc-10", "acl-default");
        verify(ec2, never()).replaceNetworkAclAssociation(eq("us-east-1"), eq("aclassoc-1"), any());
        assertEquals("aclassoc-1", r.getPhysicalId());
        assertEquals("aclassoc-1", r.getAttributes().get("AssociationId"));
    }

    @Test
    void anAssociationPointedAtAnotherSubnetPutsTheFormerSubnetOnTheDefaultAclAtTheEndOfTheUpdate() {
        NetworkAcl aclA = acl("acl-a", "vpc-123", false, assoc("aclassoc-1", "acl-a", "subnet-1"));
        NetworkAcl standard = acl("acl-default", "vpc-123", true, assoc("aclassoc-9", "acl-default", "subnet-2"));
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of())).thenReturn(List.of(aclA, standard));
        when(ec2.describeNetworkAcls("us-east-1", List.of(),
                Map.of("association.network-acl-association-id", List.of("aclassoc-1")))).thenReturn(List.of(aclA));
        when(ec2.describeNetworkAcls("us-east-1", List.of(),
                Map.of("vpc-id", List.of("vpc-123"), "default", List.of("true")))).thenReturn(List.of(standard));
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-9", "acl-a"))
                .thenReturn(assoc("aclassoc-10", "acl-a", "subnet-2"));
        StackResource r = namedAssociation("aclassoc-1");
        provisioner.provision(r, association("subnet-2", "acl-a"), updateCtx("aclassoc-1"));
        verify(ec2, never()).replaceNetworkAclAssociation(eq("us-east-1"), eq("aclassoc-1"), any());

        assertTrue(provisioner.completeUpdate(r).complete());

        verify(ec2).replaceNetworkAclAssociation("us-east-1", "aclassoc-1", "acl-default");
        assertEquals("aclassoc-10", r.getPhysicalId());
    }

    @Test
    void anAssociationMovedToAnotherAclLeavesNothingToCleanUp() {
        StackResource r = subnetMovedOntoANewAcl();
        clearInvocations(ec2);

        provisioner.completeUpdate(r);

        verify(ec2, never()).replaceNetworkAclAssociation(any(), any(), any());
        assertEquals("aclassoc-2", r.getPhysicalId());
    }

    @Test
    void aFailedMoveBackKeepsTheSnapshotAndTheRetryFinishesIt() {
        StackResource r = subnetMovedOntoANewAcl();
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-2", "acl-old"))
                .thenThrow(new AwsException("InternalFailure", "try again", 500))
                .thenReturn(assoc("aclassoc-3", "acl-old", "subnet-1"));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        // Catches: a failed rollback that dropped its snapshot, so ContinueUpdateRollback would find nothing
        // to undo and report the subnet restored while it is still on the new ACL.
        assertTrue(r.getAttributes().containsKey(ASSOCIATION_SNAPSHOT));
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("aclassoc-3", r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(ASSOCIATION_SNAPSHOT));
    }

    @Test
    void aCommittedUpdateDropsTheSnapshotAndAFirstProvisionKeepsNone() {
        StackResource created = resource("AWS::EC2::SubnetNetworkAclAssociation", "Assoc");
        when(ec2.describeNetworkAcls("us-east-1", List.of(), Map.of()))
                .thenReturn(List.of(acl("acl-default", "vpc-123", true,
                        assoc("aclassoc-1", "acl-default", "subnet-1"))));
        when(ec2.replaceNetworkAclAssociation("us-east-1", "aclassoc-1", "acl-abc"))
                .thenReturn(assoc("aclassoc-2", "acl-abc", "subnet-1"));
        provisioner.provision(created, association("subnet-1", "acl-abc"), ctx());
        StackResource updated = subnetMovedOntoANewAcl();
        assertTrue(updated.getAttributes().containsKey(ASSOCIATION_SNAPSHOT));

        provisioner.completeUpdate(updated);

        // Catches: a snapshot that outlived the committed update, so a later failed update would put the
        // subnet back on the ACL of an update that had already succeeded, or one written on a first provision.
        assertFalse(created.getAttributes().containsKey(ASSOCIATION_SNAPSHOT));
        assertFalse(updated.getAttributes().containsKey(ASSOCIATION_SNAPSHOT));
    }
}
