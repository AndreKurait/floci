package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.PolicyVersion;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::IAM::ManagedPolicy} in isolation: a create publishes the ARN for Ref and Fn::GetAtt
 * PolicyArn, attaches the declared roles, and a delete detaches the roles before removing the
 * policy, tolerating an already-gone attachment while propagating real failures. The deep
 * adopt-on-update, version-pruning and rollback paths are exercised through the dispatcher by
 * {@code CloudFormationIamAttachmentProvisionerTest} and the managed-policy integration test.
 */
class IamManagedPolicyCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::ManagedPolicy";
    private static final String ARN = "arn:aws:iam::000000000000:policy/app-policy";
    private static final String SNAPSHOT = CfnRollback.IAM_MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final String PRUNED_DOCUMENT = "{\"v\":2}";

    private final IamService iam = mock(IamService.class);
    private final IamManagedPolicyCfnProvisioner provisioner =
            new IamManagedPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));

    @Test
    void createPublishesTheArnAndAttachesRoles() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v1");
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);

        StackResource r = resource();
        provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx(null));

        assertEquals(ARN, r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("PolicyArn"));
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals("v1", r.getAttributes().get("DefaultVersionId"));
        verify(iam).attachRolePolicy("web-role", ARN);
    }

    @Test
    void missingGroupFailsBeforeCreatingThePolicy() throws Exception {
        when(iam.getGroup("missing-group"))
                .thenThrow(new AwsException("NoSuchEntity", "missing group", 404));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Users": ["app-user"], "Groups": ["missing-group"]}
                """), ctx(null)));

        assertEquals("NoSuchEntity", failure.getErrorCode());
        verify(iam, never()).createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of()));
    }

    @Test
    void failedAttachmentSnapshotDoesNotMutateAnExistingPolicy() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenThrow(new AwsException("ServiceFailure", "snapshot failed", 500));
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Users": ["app-user"]}
                """), ctx(ARN)));

        verify(iam, never()).createPolicyVersion(eq(ARN), any(), eq(true));
        verify(iam, never()).detachUserPolicy("app-user", ARN);
    }

    @Test
    void updateDetachesExplicitLegacyUserAndGroupTargets() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v1");
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenReturn(new IamService.PolicyEntities(List.of(), List.of(), List.of()));
        when(iam.listPolicyVersions(ARN)).thenReturn(List.of());
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");
        r.getAttributes().put("ManagedPolicyUserTargets", "legacy-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "legacy-group");

        provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(ARN));

        verify(iam).detachUserPolicy("legacy-user", ARN);
        verify(iam).detachGroupPolicy("legacy-group", ARN);
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        assertEquals("", r.getAttributes().get("ManagedPolicyUserTargets"));
        assertEquals("", r.getAttributes().get("ManagedPolicyGroupTargets"));
    }

    /** A stack provisioned before {@code Path} was applied owns its pathed policy at the root path. */
    @Test
    void unchangedPathAdoptsAPolicyStoredAtTheRootPath() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v2");
        when(iam.createPolicy(eq("app-policy"), eq("/team/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenReturn(new IamService.PolicyEntities(List.of(), List.of(), List.of()));
        when(iam.listPolicyVersions(ARN)).thenReturn(List.of());
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");
        JsonNode properties = props("""
                {"ManagedPolicyName": "app-policy", "Path": "/team/",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """);

        provisioner.provision(r, properties, new ProvisionContext(ctx(ARN).engine(), "us-east-1", "000000000000",
                "my-stack", ARN, event -> { }, properties));

        verify(iam).createPolicyVersion(eq(ARN), any(), eq(true));
        assertEquals(ARN, r.getPhysicalId());
    }

    @Test
    void pathWithoutSlashesIsRefusedBeforeCreatingThePolicy() throws Exception {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"ManagedPolicyName": "app-policy", "Path": "team",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        assertEquals("1 validation error detected: Value at 'path' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: ((/[A-Za-z0-9\\.,\\+@=_-]+)*)/", failure.getMessage());
        verify(iam, never()).createPolicy(any(), any(), any(), any(), any());
    }

    @Test
    void failedGroupAttachUndoesNewRoleAndUserAttachments() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);
        doThrow(new AwsException("ServiceFailure", "group attach failed", 500))
                .when(iam).attachGroupPolicy("app-group", ARN);

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["app-role"], "Users": ["app-user"], "Groups": ["app-group"]}
                """), ctx(null)));

        InOrder order = inOrder(iam);
        order.verify(iam).attachRolePolicy("app-role", ARN);
        order.verify(iam).attachUserPolicy("app-user", ARN);
        order.verify(iam).attachGroupPolicy("app-group", ARN);
        order.verify(iam).detachUserPolicy("app-user", ARN);
        order.verify(iam).detachRolePolicy("app-role", ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    /** The engine restores the previous resource after a failed update and keeps only the merged tracking. */
    @Test
    void newPolicyAFailedUpdateCannotRemoveIsDeletedByTheNextCleanup() throws Exception {
        String newArn = "arn:aws:iam::000000000000:policy/renamed-policy";
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(newArn);
        when(iam.createPolicy(eq("renamed-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);
        doThrow(new AwsException("ServiceFailure", "user attach failed", 500))
                .when(iam).attachUserPolicy("app-user", newArn);
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doNothing().when(iam).detachRolePolicy("new-role", newArn);
        doThrow(new AwsException("DeleteConflict", "still attached", 409))
                .doNothing().when(iam).deletePolicy(newArn);
        StackResource previous = resource();
        previous.setPhysicalId(ARN);
        previous.getAttributes().put("ManagedPolicyRoleTargets", "old-role");
        StackResource attempted = resource();
        attempted.setPhysicalId(ARN);
        attempted.setAttributes(new HashMap<>(previous.getAttributes()));

        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props("""
                {"ManagedPolicyName": "renamed-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["new-role"], "Users": ["app-user"]}
                """), ctx(ARN)));
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertEquals(newArn, provisioner.updateCleanupPhysicalId(previous));
        assertTrue(provisioner.completeUpdate(previous).complete());
        provisioner.clearUpdate(previous);

        verify(iam, times(2)).detachRolePolicy("new-role", newArn);
        verify(iam, times(2)).deletePolicy(newArn);
        verify(iam, never()).detachRolePolicy(eq("old-role"), any());
        verify(iam, never()).deletePolicy(ARN);
        assertEquals(Map.of("ManagedPolicyRoleTargets", "old-role"), previous.getAttributes());
    }

    /**
     * Catches: a failed stack update that left a managed policy on the new default version, with the new
     * role attached and the old one detached, because the rollback replayed nothing for it.
     */
    @Test
    void rollbackOfAnUpdateInPlaceRestoresTheVersionsAndPrincipals() throws Exception {
        StackResource r = updateInPlace();

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("new-role", ARN);
        order.verify(iam).attachRolePolicy("old-role", ARN);
        order.verify(iam).setDefaultPolicyVersion(ARN, "v1");
        order.verify(iam).deletePolicyVersion(ARN, "v6");
        order.verify(iam).restorePolicyVersion(ARN, PRUNED_DOCUMENT, false);
        assertEquals("old-role", r.getAttributes().get("ManagedPolicyRoleTargets"));
        assertFalse(r.getAttributes().containsKey("ManagedPolicyUserTargets"));
        assertFalse(r.getAttributes().containsKey("ManagedPolicyGroupTargets"));
        assertEquals("v1", r.getAttributes().get("DefaultVersionId"));
        assertFalse(r.getAttributes().containsKey(SNAPSHOT));
        assertEquals(ARN, r.getPhysicalId());
    }

    /**
     * Catches: a retried rollback that attached, detached and recreated again what the first attempt had
     * restored, which recreates a pruned version over IAM's cap, or stops on an entity already gone.
     */
    @Test
    void aFailedRollbackKeepsTheSnapshotAndTheRetryDoesOnlyWhatIsLeft() throws Exception {
        StackResource r = updateInPlace();
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachRolePolicy("new-role", ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failure.getErrorCode());
        assertTrue(r.getAttributes().containsKey(SNAPSHOT));
        assertEquals("v6", r.getAttributes().get("DefaultVersionId"));
        doThrow(new AwsException("NoSuchEntity", "gone", 404)).when(iam).detachRolePolicy("new-role", ARN);
        doThrow(new AwsException("NoSuchEntity", "gone", 404)).when(iam).deletePolicyVersion(ARN, "v6");

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam, times(1)).restorePolicyVersion(ARN, PRUNED_DOCUMENT, false);
        verify(iam, times(2)).setDefaultPolicyVersion(ARN, "v1");
        assertEquals("old-role", r.getAttributes().get("ManagedPolicyRoleTargets"));
        assertEquals("v1", r.getAttributes().get("DefaultVersionId"));
        assertFalse(r.getAttributes().containsKey(SNAPSHOT));
    }

    /** Catches: a snapshot of an update that committed, which a later stack's rollback would undo. */
    @Test
    void aCommittedUpdateDropsItsSnapshot() throws Exception {
        StackResource completed = updateInPlace();
        assertTrue(completed.getAttributes().containsKey(SNAPSHOT));

        assertTrue(provisioner.completeUpdate(completed).complete());

        assertFalse(completed.getAttributes().containsKey(SNAPSHOT));
        StackResource cleared = resource();
        cleared.getAttributes().put(SNAPSHOT, "{}");
        provisioner.clearUpdate(cleared);
        assertFalse(cleared.getAttributes().containsKey(SNAPSHOT));
    }

    /** Catches: a snapshot of an earlier update that a replacement keeps, and a rollback then undoes the wrong policy. */
    @Test
    void aReplacementDoesNotKeepTheSnapshotOfAnEarlierUpdate() throws Exception {
        String newArn = "arn:aws:iam::000000000000:policy/renamed-policy";
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(newArn);
        when(policy.getPolicyId()).thenReturn("AID2");
        when(iam.createPolicy(eq("renamed-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put(SNAPSHOT, "{\"defaultVersionId\":\"v1\"}");

        provisioner.provision(r, props("""
                {"ManagedPolicyName": "renamed-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(ARN));

        assertEquals(newArn, r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(SNAPSHOT));
    }

    /**
     * Runs an update in place that swaps the attached role, publishes a sixth version and so prunes the
     * oldest one: the state a rollback of a later failure has to undo.
     */
    private StackResource updateInPlace() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v1", "v6");
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenReturn(new IamService.PolicyEntities(List.of(), List.of(), List.of()));
        when(iam.listPolicyVersions(ARN)).thenReturn(List.of(
                new PolicyVersion("v1", "{\"v\":1}", true), new PolicyVersion("v2", PRUNED_DOCUMENT, false),
                new PolicyVersion("v3", "{\"v\":3}", false), new PolicyVersion("v4", "{\"v\":4}", false),
                new PolicyVersion("v5", "{\"v\":5}", false)));
        when(iam.createPolicyVersion(eq(ARN), any(), eq(true)))
                .thenReturn(new PolicyVersion("v6", "{\"v\":6}", true));
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");
        r.getAttributes().put("DefaultVersionId", "v1");
        r.getAttributes().put("ManagedPolicyRoleTargets", "old-role");

        provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "New"}]},
                 "Roles": ["new-role"]}
                """), ctx(ARN));

        verify(iam).deletePolicyVersion(ARN, "v2");
        verify(iam).detachRolePolicy("old-role", ARN);
        verify(iam).attachRolePolicy("new-role", ARN);
        assertEquals("v6", r.getAttributes().get("DefaultVersionId"));
        assertEquals("new-role", r.getAttributes().get("ManagedPolicyRoleTargets"));
        return r;
    }

    @Test
    void deleteDetachesRolesThenRemovesThePolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");

        provisioner.delete(r, "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("web-role", ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    /**
     * The versions an update left on the policy go before the delete that would otherwise be
     * refused over them, and after the detaches, which is the order AWS's steps for deleting a
     * managed policy are written in.
     */
    @Test
    void deleteClearsTheVersionsAnUpdateLeftBeforeRemovingThePolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");

        provisioner.delete(r, "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("web-role", ARN);
        order.verify(iam).clearNonDefaultPolicyVersions(ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    @Test
    void deleteDetachesEveryStoredPrincipalBeforeRemovingThePolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "app-role");
        r.getAttributes().put("ManagedPolicyUserTargets", "app-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "app-group");
        r.getAttributes().put("ManagedPolicyUserTargetIds", "AIDAUSER");
        r.getAttributes().put("ManagedPolicyGroupTargetIds", "AGROUP");
        IamUser user = mock(IamUser.class);
        when(user.getUserId()).thenReturn("AIDAUSER");
        when(user.getUserName()).thenReturn("app-user");
        when(iam.listUsers("/")).thenReturn(List.of(user));
        IamGroup group = mock(IamGroup.class);
        when(group.getGroupId()).thenReturn("AGROUP");
        when(group.getGroupName()).thenReturn("app-group");
        when(iam.listGroups("/")).thenReturn(List.of(group));

        provisioner.delete(r, "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("app-role", ARN);
        order.verify(iam).detachUserPolicy("app-user", ARN);
        order.verify(iam).detachGroupPolicy("app-group", ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    @Test
    void deleteUsesExplicitLegacyUserAndGroupTargetsWithoutScanning() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyUserTargets", "legacy-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "legacy-group");

        provisioner.delete(r, "us-east-1");

        verify(iam).detachUserPolicy("legacy-user", ARN);
        verify(iam).detachGroupPolicy("legacy-group", ARN);
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void legacyPolicyDeletePreservesUnrecordedUserAndGroupAttachments() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        when(iam.listRoles("/")).thenReturn(List.of());
        IamUser outsideUser = mock(IamUser.class);
        when(outsideUser.getAttachedPolicyArns()).thenReturn(new ArrayList<>(List.of(ARN)));
        when(outsideUser.getUserName()).thenReturn("outside-user");
        when(iam.listUsers("/")).thenReturn(List.of(outsideUser));
        IamGroup outsideGroup = mock(IamGroup.class);
        when(outsideGroup.getAttachedPolicyArns()).thenReturn(new ArrayList<>(List.of(ARN)));
        when(outsideGroup.getGroupName()).thenReturn("outside-group");
        when(iam.listGroups("/")).thenReturn(List.of(outsideGroup));
        doThrow(new AwsException("DeleteConflict", "policy still attached", 409))
                .when(iam).deletePolicy(ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));

        assertEquals("DeleteConflict", failure.getErrorCode());
        verify(iam, never()).detachUserPolicy("outside-user", ARN);
        verify(iam, never()).detachGroupPolicy("outside-group", ARN);
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
    }

    @Test
    void emptyRecordedPrincipalTargetsDoNotScanOrDetach() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyUserTargets", "\n");
        r.getAttributes().put("ManagedPolicyGroupTargets", "\n");
        r.getAttributes().put("ManagedPolicyUserTargetIds", "AIDAUSER");
        r.getAttributes().put("ManagedPolicyGroupTargetIds", "AGROUP");

        provisioner.delete(r, "us-east-1");

        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        verify(iam, never()).detachUserPolicy(any(), eq(ARN));
        verify(iam, never()).detachGroupPolicy(any(), eq(ARN));
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void deleteToleratesAnAlreadyDetachedRole() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");
        doThrow(new AwsException("NoSuchEntity", "gone", 404))
                .when(iam).detachRolePolicy("web-role", ARN);

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void deletePropagatesANonNotFoundDetachFailure() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).detachRolePolicy("web-role", ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));
        assertEquals("AccessDenied", failure.getErrorCode());
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : node.toString();
        });
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(element -> out.add(element.asString()));
            }
            return out;
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Policy");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }
}
