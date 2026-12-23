package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamInlinePolicyMock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::IAM::Policy} (an inline policy) in isolation: it embeds the document into each
 * declared role, user and group, Ref is the policy name with no ARN, an update reuses the name and
 * detaches principals no longer listed, and delete removes the policy from every recorded target.
 */
class IamPolicyCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::Policy";

    private final IamService iam = mock(IamService.class);
    private final IamPolicyCfnProvisioner provisioner =
            new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));

    @BeforeEach
    void configureInlinePolicyChanges() {
        IamInlinePolicyMock.configure(iam);
    }

    @Test
    void embedsThePolicyIntoEachPrincipalAndRefIsTheName() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"], "Users": ["ci-user"]}
                """), ctx(null));

        assertEquals("app-policy", r.getPhysicalId());
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), any());
        verify(iam).putUserPolicy(eq("ci-user"), eq("app-policy"), any());
        assertEquals("web-role", r.getAttributes().get("InlineRoleTargets"));
        assertEquals("ci-user", r.getAttributes().get("InlineUserTargets"));
        // Inline policies have no ARN.
        assertEquals(null, r.getAttributes().get("Arn"));
    }

    @Test
    void missingPolicyNameOnCreateIsRejected() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx(null)));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void aPolicyThatNamesNoPrincipalIsRejected() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(null)));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void updateReusesTheNameAndDetachesAPrincipalNoLongerListed() throws Exception {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role\nold-role");

        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx("app-policy"));

        assertEquals("app-policy", r.getPhysicalId());
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), any());
        // old-role dropped from the template, so its inline copy is deleted.
        verify(iam).deleteRolePolicy("old-role", "app-policy");
        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void deleteRemovesThePolicyFromEveryRecordedTarget() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        r.getAttributes().put("InlineUserTargets", "ci-user");
        r.getAttributes().put("InlineGroupTargets", "");

        provisioner.delete(r, "us-east-1");

        verify(iam).deleteRolePolicy("web-role", "app-policy");
        verify(iam).deleteUserPolicy("ci-user", "app-policy");
    }

    @Test
    void deleteToleratesAPrincipalAlreadyGone() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        doThrow(new AwsException("NoSuchEntity", "gone", 404))
                .when(iam).deleteRolePolicy("web-role", "app-policy");

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
    }

    @Test
    void deletePropagatesANonNotFoundFailure() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).deleteRolePolicy("web-role", "app-policy");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(r, "us-east-1"));
        assertEquals("AccessDenied", failure.getErrorCode());
    }

    @Test
    void aRollbackPutsBackWhatTheUpdateWroteAndTakesOffWhatItAdded() throws Exception {
        StackResource r = updatedResource("app-policy", "web-role\nold-role");
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn("web-before");
        when(iam.getRolePolicy("old-role", "app-policy")).thenReturn("old-before");
        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role", "new-role"]}
                """), ctx("app-policy"));
        assertEquals("web-role\nnew-role", r.getAttributes().get("InlineRoleTargets"));

        // Catches: a rollback that left the document the update wrote, left the policy on a principal the
        // update added, or did not put back the one the update took it off, which changes who may do what.
        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).restoreRolePolicy("web-role", "app-policy", "web-before");
        verify(iam).restoreRolePolicy("old-role", "app-policy", "old-before");
        verify(iam).deleteRolePolicy("new-role", "app-policy");
        assertEquals("app-policy", r.getPhysicalId());
        assertEquals("web-role\nold-role", r.getAttributes().get("InlineRoleTargets"));
        assertNull(r.getAttributes().get(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aRollbackOfARenamePutsTheOldNameBackAndTakesTheNewOneOff() throws Exception {
        StackResource r = updatedResource("app-policy", "web-role");
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn("web-before");
        provisioner.provision(r, props("""
                {"PolicyName": "renamed-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx("app-policy"));
        assertEquals("renamed-policy", r.getPhysicalId());

        // Catches: a rollback that kept the renamed policy on the role and lost the one it had.
        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).deleteRolePolicy("web-role", "renamed-policy");
        verify(iam).restoreRolePolicy("web-role", "app-policy", "web-before");
        assertEquals("app-policy", r.getPhysicalId());
        assertEquals("web-role", r.getAttributes().get("InlineRoleTargets"));
    }

    @Test
    void aRollbackThatCannotRestoreOnePrincipalStillTriesTheOthersAndKeepsTheSnapshot() throws Exception {
        StackResource r = updatedResource("app-policy", "web-role\nold-role");
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn("web-before");
        when(iam.getRolePolicy("old-role", "app-policy")).thenReturn("old-before");
        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx("app-policy"));
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).restoreRolePolicy("web-role", "app-policy", "web-before");

        // Catches: a rollback that stopped at the first failure and left the other principals changed, or
        // dropped the snapshot so the stack could not try again.
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("AccessDenied", failure.getErrorCode());
        verify(iam).restoreRolePolicy("old-role", "app-policy", "old-before");
        assertTrue(r.getAttributes().containsKey(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR));
        assertEquals("web-role", r.getAttributes().get("InlineRoleTargets"));
    }

    @Test
    void aResourceWithoutASnapshotHasNothingToRollBack() {
        StackResource r = updatedResource("app-policy", "web-role");

        assertFalse(provisioner.rollbackUpdate(r));

        verify(iam, never()).deleteRolePolicy(any(), any());
    }

    @Test
    void aCompletedUpdateSpendsTheSnapshot() throws Exception {
        StackResource r = updatedResource("app-policy", "web-role");
        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx("app-policy"));
        assertTrue(r.getAttributes().containsKey(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR));

        provisioner.completeUpdate(r);

        assertFalse(r.getAttributes().containsKey(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR));
    }

    private static StackResource updatedResource(String policyName, String roleTargets) {
        StackResource r = resource();
        r.setPhysicalId(policyName);
        r.getAttributes().put("InlineRoleTargets", roleTargets);
        return r;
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
