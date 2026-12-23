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
import org.mockito.ArgumentCaptor;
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
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::IAM::Policy} (an inline policy) in isolation: it embeds the document into each
 * declared role, user and group, Ref is the policy name with no ARN, an update reuses the name and
 * detaches principals no longer listed, and delete removes the policy from every recorded target.
 */
class IamPolicyCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::Policy";
    private static final String EVERY_KIND = """
            {"PolicyName": "app-policy",
             "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
             "Roles": ["web-role"], "Users": ["ci-user"], "Groups": ["devs"]}
            """;
    private static final String OTHER_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\"}]}";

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
    void deleteLeavesAPolicyAnotherResourceWroteUnderTheSameName() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);
        when(iam.getUserPolicy("ci-user", "app-policy")).thenReturn(OTHER_DOCUMENT);
        when(iam.getGroupPolicy("devs", "app-policy")).thenReturn(OTHER_DOCUMENT);

        provisioner.delete(r, "us-east-1");

        // Catches: a stack update that moved a principal's policy to a new resource of the same PolicyName writing
        // the new document, then the old resource's delete taking it off again, a Deny in it too.
        verify(iam, never()).deleteRolePolicy(any(), any());
        verify(iam, never()).deleteUserPolicy(any(), any());
        verify(iam, never()).deleteGroupPolicy(any(), any());
    }

    @Test
    void deleteTakesOffWhatTheResourceWroteFromEveryKindOfPrincipal() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        holdWhatWasWritten();

        provisioner.delete(r, "us-east-1");

        // Catches: the guard that spares another resource's policy also sparing this resource's own.
        verify(iam).deleteRolePolicy("web-role", "app-policy");
        verify(iam).deleteUserPolicy("ci-user", "app-policy");
        verify(iam).deleteGroupPolicy("devs", "app-policy");
    }

    @Test
    void deleteOfAResourceKeptBeforeThePolicyWasRecordedTakesWhateverItHoldsOff() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);

        provisioner.delete(r, "us-east-1");

        verify(iam).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void deleteOfAPolicyAlreadyOffItsPrincipalIsDone() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        when(iam.getRolePolicy("web-role", "app-policy"))
                .thenThrow(new AwsException("NoSuchEntity", "gone", 404));
        doThrow(new AwsException("NoSuchEntity", "gone", 404)).when(iam).deleteRolePolicy("web-role", "app-policy");

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
    }

    @Test
    void aRenameLeavesAPolicyAnotherResourceWroteUnderTheOldName() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);

        provisioner.provision(r, props(EVERY_KIND.replace("app-policy", "renamed-policy")), ctx("app-policy"));

        verify(iam).putRolePolicy(eq("web-role"), eq("renamed-policy"), any());
        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void anUpdateTakesThePolicyOffAPrincipalOnlyWhileItHoldsWhatTheResourceWrote() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role", "held-role", "taken-role"]}
                """), ctx(null));
        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("held-role"), eq("app-policy"), written.capture());
        when(iam.getRolePolicy("held-role", "app-policy")).thenReturn(written.getValue());
        when(iam.getRolePolicy("taken-role", "app-policy")).thenReturn(OTHER_DOCUMENT);

        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx("app-policy"));

        verify(iam).deleteRolePolicy("held-role", "app-policy");
        verify(iam, never()).deleteRolePolicy("taken-role", "app-policy");
    }

    @Test
    void aRolledBackUpdateGivesTheResourceItsEarlierRecordBack() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        ArgumentCaptor<String> first = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), first.capture());
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(first.getValue());
        provisioner.provision(r, props(EVERY_KIND.replace("\"Statement\": []",
                "\"Statement\": [{\"Effect\": \"Deny\", \"Action\": \"s3:*\", \"Resource\": \"*\"}]")),
                ctx("app-policy"));
        assertTrue(provisioner.rollbackUpdate(r));
        reset(iam);
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(first.getValue());

        provisioner.delete(r, "us-east-1");

        // Catches: a rolled back update leaving the record of the document it wrote, so the resource, which holds
        // the earlier document again, would no longer take its policy off the role.
        verify(iam).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void aCreateThatFailedPartwayRecordsWhatItWrote() throws Exception {
        StackResource r = resource();
        doThrow(new AwsException("LimitExceeded", "full", 409))
                .when(iam).putRolePolicy(eq("second-role"), any(), any());
        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["first-role", "second-role"]}
                """), ctx(null)));
        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("first-role"), eq("app-policy"), written.capture());
        when(iam.getRolePolicy("first-role", "app-policy")).thenReturn(written.getValue());

        provisioner.delete(r, "us-east-1");

        verify(iam).deleteRolePolicy("first-role", "app-policy");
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

    private void holdWhatWasWritten() {
        ArgumentCaptor<String> role = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), role.capture());
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(role.getValue());
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(iam).putUserPolicy(eq("ci-user"), eq("app-policy"), user.capture());
        when(iam.getUserPolicy("ci-user", "app-policy")).thenReturn(user.getValue());
        ArgumentCaptor<String> group = ArgumentCaptor.forClass(String.class);
        verify(iam).putGroupPolicy(eq("devs"), eq("app-policy"), group.capture());
        when(iam.getGroupPolicy("devs", "app-policy")).thenReturn(group.getValue());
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
