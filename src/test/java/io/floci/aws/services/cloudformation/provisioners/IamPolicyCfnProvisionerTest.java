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
import java.util.List;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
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
        StackResource replacement = provisionedWithAnotherDocument();
        holdWhatWasWritten();

        provisioner.delete(r, "us-east-1", List.of(replacement));

        // Catches: a stack update that moved a principal's policy to a new resource of the same PolicyName writing
        // the new document, then the old resource's delete taking it off again, a Deny in it too.
        verify(iam, never()).deleteRolePolicy(any(), any());
        verify(iam, never()).deleteUserPolicy(any(), any());
        verify(iam, never()).deleteGroupPolicy(any(), any());
    }

    @Test
    void deleteTakesOffAPolicyThatAPutRolePolicyReplacedMeanwhile() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);
        when(iam.getUserPolicy("ci-user", "app-policy")).thenReturn(OTHER_DOCUMENT);
        when(iam.getGroupPolicy("devs", "app-policy")).thenReturn(OTHER_DOCUMENT);

        provisioner.delete(r, "us-east-1");

        // Catches: a delete that leaves permissions on a principal the stack no longer owns because somebody
        // put the policy again after the resource wrote it.
        verify(iam).deleteRolePolicy("web-role", "app-policy");
        verify(iam).deleteUserPolicy("ci-user", "app-policy");
        verify(iam).deleteGroupPolicy("devs", "app-policy");
    }

    @Test
    void deleteTakesOffAMovedPolicyThatWasReplacedSinceTheOtherResourceWroteIt() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        StackResource replacement = provisionedWithAnotherDocument();
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn("{\"Statement\":[\"put again\"]}");

        provisioner.delete(r, "us-east-1", List.of(replacement));

        verify(iam).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void deleteTakesOffAPolicyNoOtherResourceClaims() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        StackResource unrelated = resource();
        provisioner.provision(unrelated, props(EVERY_KIND.replace("app-policy", "another-policy")
                .replace("\"Statement\": []", "\"Statement\": [{\"Effect\": \"Deny\"}]")), ctx(null));
        holdWhatWasWritten();

        provisioner.delete(r, "us-east-1", List.of(unrelated));

        verify(iam).deleteRolePolicy("web-role", "app-policy");
        verify(iam, never()).deleteRolePolicy("web-role", "another-policy");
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
    void deleteOfAResourceKeptBeforeClaimsWereKeptTakesWhateverItHoldsOff() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        StackResource peer = resource();
        peer.setPhysicalId("app-policy");
        peer.getAttributes().put("InlineRoleTargets", "web-role");
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);

        provisioner.delete(r, "us-east-1", List.of(peer));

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
        StackResource replacement = provisionedWithAnotherDocument();
        holdWhatWasWritten();
        ProvisionContext update = ctx("app-policy");
        when(update.engine().attributesOfOtherResources(anyString())).thenReturn(List.of(replacement.getAttributes()));

        provisioner.provision(r, props(EVERY_KIND.replace("app-policy", "renamed-policy")), update);

        verify(iam).putRolePolicy(eq("web-role"), eq("renamed-policy"), any());
        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void aRenameTakesTheOldNameOffAPrincipalThatAPutRolePolicyReplacedMeanwhile() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        StackResource replacement = provisionedWithAnotherDocument();
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);
        ProvisionContext update = ctx("app-policy");
        when(update.engine().attributesOfOtherResources(anyString())).thenReturn(List.of(replacement.getAttributes()));

        provisioner.provision(r, props(EVERY_KIND.replace("app-policy", "renamed-policy")), update);

        verify(iam).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void anUpdateTakesThePolicyOffADroppedRoleWhateverAPutRolePolicyWroteMeanwhile() throws Exception {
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

        // Catches: an update that drops a role leaving the permissions on it because the policy was put again after
        // the resource wrote it, on a role the stack no longer owns.
        verify(iam).deleteRolePolicy("held-role", "app-policy");
        verify(iam).deleteRolePolicy("taken-role", "app-policy");
    }

    @Test
    void anUpdateLeavesADroppedRoleThatAnotherResourceNowHolds() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role", "moved-role"]}
                """), ctx(null));
        StackResource replacement = resource();
        provisioner.provision(replacement, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny"}]},
                 "Roles": ["moved-role"]}
                """), ctx(null));
        ArgumentCaptor<String> written = ArgumentCaptor.forClass(String.class);
        verify(iam, atLeastOnce()).putRolePolicy(eq("moved-role"), eq("app-policy"), written.capture());
        when(iam.getRolePolicy("moved-role", "app-policy")).thenReturn(written.getValue());
        ProvisionContext update = ctx("app-policy");
        when(update.engine().attributesOfOtherResources(anyString())).thenReturn(List.of(replacement.getAttributes()));

        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), update);

        verify(iam, never()).deleteRolePolicy("moved-role", "app-policy");
    }

    @Test
    void aRolledBackUpdateGivesTheResourceItsEarlierClaimsBack() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        ArgumentCaptor<String> first = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), first.capture());
        String firstDocument = first.getValue();
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(firstDocument);
        provisioner.provision(r, props(EVERY_KIND.replace("\"Statement\": []",
                "\"Statement\": [{\"Effect\": \"Deny\", \"Action\": \"s3:*\", \"Resource\": \"*\"}]")),
                ctx("app-policy"));
        assertTrue(provisioner.rollbackUpdate(r));
        StackResource other = provisionedWithAnotherDocument();
        clearInvocations(iam);

        provisioner.delete(other, "us-east-1", List.of(r));

        // Catches: a rolled back update leaving the claim of the document it wrote, so the resource, which holds
        // the earlier document again, would no longer have its policy left on the role.
        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void aCreateThatFailedPartwayClaimsWhatItWrote() throws Exception {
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
        StackResource earlier = resource();
        earlier.setPhysicalId("app-policy");
        earlier.getAttributes().put("InlineRoleTargets", "first-role");

        provisioner.delete(earlier, "us-east-1", List.of(r));

        verify(iam, never()).deleteRolePolicy("first-role", "app-policy");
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

    /** A second policy resource of the stack that puts its own document under the same name on the same principals. */
    private StackResource provisionedWithAnotherDocument() throws Exception {
        StackResource replacement = resource();
        provisioner.provision(replacement, props(EVERY_KIND.replace("\"Statement\": []",
                "\"Statement\": [{\"Effect\": \"Deny\", \"Action\": \"s3:*\", \"Resource\": \"*\"}]")), ctx(null));
        return replacement;
    }

    /** The principals hold the last document put to them under the name, as IAM does. */
    private void holdWhatWasWritten() {
        ArgumentCaptor<String> role = ArgumentCaptor.forClass(String.class);
        verify(iam, atLeastOnce()).putRolePolicy(eq("web-role"), eq("app-policy"), role.capture());
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(role.getValue());
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(iam, atLeastOnce()).putUserPolicy(eq("ci-user"), eq("app-policy"), user.capture());
        when(iam.getUserPolicy("ci-user", "app-policy")).thenReturn(user.getValue());
        ArgumentCaptor<String> group = ArgumentCaptor.forClass(String.class);
        verify(iam, atLeastOnce()).putGroupPolicy(eq("devs"), eq("app-policy"), group.capture());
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
