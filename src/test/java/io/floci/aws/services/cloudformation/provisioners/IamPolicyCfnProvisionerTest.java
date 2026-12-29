package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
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
    /** Statements that make the document of {@code EVERY_KIND}, whose own is empty, another one. */
    private static final String DENY_STATEMENT = "[{\"Effect\": \"Deny\"}]";
    private static final String ALLOW_STATEMENT = "[{\"Effect\": \"Allow\"}]";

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

    // Catches: a role that loses a policy put by hand while the stack still has one of the name for it.
    @Test
    void deleteLeavesAPolicyThatWasReplacedSinceWhileAnotherResourceHasOneForThePrincipal() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        StackResource replacement = provisionedWithAnotherDocument();
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn("{\"Statement\":[\"put again\"]}");

        provisioner.delete(r, "us-east-1", List.of(replacement));

        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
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
    void aRenameLeavesAReplacedPolicyWhileAnotherResourceHasOneOfTheOldName() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props(EVERY_KIND), ctx(null));
        StackResource replacement = provisionedWithAnotherDocument();
        when(iam.getRolePolicy("web-role", "app-policy")).thenReturn(OTHER_DOCUMENT);
        ProvisionContext update = ctx("app-policy");
        when(update.engine().attributesOfOtherResources(anyString())).thenReturn(List.of(replacement.getAttributes()));

        provisioner.provision(r, props(EVERY_KIND.replace("app-policy", "renamed-policy")), update);

        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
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

        // Catches: a rollback that stopped at the first failure and left the other principals changed, that
        // dropped the snapshot so the stack could not try again, or that left the resource without the
        // principal whose policy is back, so a delete of the stack would leave it there.
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("AccessDenied", failure.getErrorCode());
        verify(iam).restoreRolePolicy("old-role", "app-policy", "old-before");
        assertTrue(r.getAttributes().containsKey(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR));
        assertEquals("web-role\nold-role", r.getAttributes().get("InlineRoleTargets"));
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

    @Test
    void anUndoneCreatePutsBackThePolicyOfAnotherResourceItOverwroteOnEveryKindOfPrincipal() throws Exception {
        Map<String, String> held = principalsHoldWhatIsPut();
        StackResource earlier = resource();
        provisioner.provision(earlier, props(EVERY_KIND), ctx(null));
        Map<String, String> before = new HashMap<>(held);
        StackResource moved = provisionedWithStatement(DENY_STATEMENT, earlier);
        assertNotEquals(before, held);

        UndoneCreates.undo(provisioner, moved, earlier);

        // Catches: a stack update that creates a second resource putting its own document under the same name, then
        // fails, whose rollback takes the policy off the principal altogether: the resource the update never touched
        // has lost the policy it wrote, a Deny in it too.
        assertEquals(before, held);
    }

    @Test
    void anUndoneCreateThatFailedPartwayPutsBackWhatItOverwroteAndTakesOffTheRest() throws Exception {
        Map<String, String> held = principalsHoldWhatIsPut();
        StackResource earlier = resource();
        provisioner.provision(earlier, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["first-role"]}
                """), ctx(null));
        String earlierDocument = held.get("Role:first-role:app-policy");
        doThrow(new AwsException("LimitExceeded", "full", 409))
                .when(iam).putRolePolicy(eq("last-role"), any(), any());
        StackResource moved = resource();
        assertThrows(AwsException.class, () -> provisioner.provision(moved, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny"}]},
                 "Roles": ["first-role", "new-role", "last-role"]}
                """), ctx(null, earlier)));

        UndoneCreates.undo(provisioner, moved, earlier);

        // Catches: a create that failed after it overwrote the other resource's policy leaving no record of what it
        // overwrote, and an undo that put the policy back on a role the create only added it to.
        assertEquals(earlierDocument, held.get("Role:first-role:app-policy"));
        assertFalse(held.containsKey("Role:new-role:app-policy"));
    }

    @Test
    void anUndoneCreateLeavesAPolicyAnotherResourceWroteAfterIt() throws Exception {
        Map<String, String> held = principalsHoldWhatIsPut();
        StackResource earlier = resource();
        provisioner.provision(earlier, props(EVERY_KIND), ctx(null));
        StackResource moved = provisionedWithStatement(DENY_STATEMENT, earlier);
        StackResource later = provisionedWithStatement(ALLOW_STATEMENT);
        Map<String, String> laterDocuments = new HashMap<>(held);

        UndoneCreates.undo(provisioner, moved, earlier, later);

        // Catches: an undo that puts the earlier document back over the one a third resource of the stack put after
        // the create, as the create is no longer what the principal holds.
        assertEquals(laterDocuments, held);
    }

    /** A second policy resource of the stack for a role, a user and a group, whose create fails at the group. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"Version\":\"by hand\"}", ""})
    void aFailedCreateLeavesAPrincipalWhatNoResourceWroteWhileThereIsAnotherForIt(String had) throws Exception {
        Map<String, String> held = principalsHoldWhatIsPut();
        StackResource earlier = resource();
        provisioner.provision(earlier, props(EVERY_KIND), ctx(null));
        held.replaceAll((principal, document) -> had);
        if (had.isEmpty()) {
            held.clear();
        }
        Map<String, String> before = new HashMap<>(held);
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).putGroupPolicy(anyString(), anyString(), contains("Deny"));
        StackResource added = resource();

        assertThrows(AwsException.class, () -> provisioner.provision(added,
                props(EVERY_KIND.replace("\"Statement\": []", "\"Statement\": " + DENY_STATEMENT)), ctx(null, earlier)));
        assertNotEquals(before, held);
        UndoneCreates.undo(provisioner, added, earlier);

        // Catches: the policy of the failed create left on a principal, as the earlier resource has one for it.
        assertEquals(before, held);
    }

    @Test
    void anUndoneCreateThatCannotPutAPolicyBackKeepsItForARetry() throws Exception {
        Map<String, String> held = principalsHoldWhatIsPut();
        StackResource earlier = resource();
        provisioner.provision(earlier, props(EVERY_KIND), ctx(null));
        Map<String, String> before = new HashMap<>(held);
        StackResource moved = provisionedWithStatement(DENY_STATEMENT, earlier);
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).restoreRolePolicy(eq("web-role"), any(), any());

        AwsException failure = assertThrows(AwsException.class, () -> UndoneCreates.undo(provisioner, moved, earlier));
        doAnswer(storing(held, "Role")).when(iam).restoreRolePolicy(anyString(), anyString(), anyString());
        UndoneCreates.undo(provisioner, moved, earlier);

        // Catches: an undo that stopped at the first principal it could not restore and then forgot what the create
        // had overwritten, so the retry took the policy off instead.
        assertEquals("AccessDenied", failure.getErrorCode());
        assertEquals(before, held);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFinishedUpdateDoesNotKeepWhatACreateOverwrote(boolean committed) throws Exception {
        Map<String, String> held = principalsHoldWhatIsPut();
        StackResource earlier = resource();
        provisioner.provision(earlier, props(EVERY_KIND), ctx(null));
        StackResource moved = provisionedWithStatement(DENY_STATEMENT, earlier);
        Map<String, String> movedDocuments = new HashMap<>(held);
        if (committed) {
            provisioner.completeUpdate(moved);
        } else {
            provisioner.clearUpdate(moved);
        }

        // Catches: a resource that keeps the old document of a finished update, which a later undo would put back over
        // the document the stack has now.
        assertFalse(provisioner.undoTakeover(moved, "us-east-1"));
        assertEquals(movedDocuments, held);
    }

    /** A policy resource of the stack that puts a document with {@code statement} under the name on every principal. */
    /** One put of the rollback fails, and ContinueUpdateRollback runs the rollback again. */
    @Test
    void retriedRollbackFinishesRestoringThePolicies() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx(null));
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        String original = realIam.getRolePolicy("first", "app");
        owner.provision(r, props(policy("renamed", "s3:*", "first", "third")), ctx("app"));
        doThrow(new AwsException("ServiceFailure", "put failed", 500))
                .doCallRealMethod().when(realIam).undoInlinePolicyChange(eq("Role"), eq("second"), eq("app"), any());

        assertEquals("put failed", assertThrows(AwsException.class, () -> owner.rollbackUpdate(r)).getMessage());
        assertEquals(Map.of(), realIam.getRole("third").getInlinePolicies());
        assertEquals("app", r.getPhysicalId());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("app", original), realIam.getRole("first").getInlinePolicies());
        assertEquals(Map.of("app", original), realIam.getRole("second").getInlinePolicies());
        assertEquals(originalAttributes, r.getAttributes());
    }

    /** The update of the policy itself fails and so does its undo, which the retry then makes. */
    @Test
    void retriedRollbackUndoesAnUpdateThatFailedPartway() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource previous = resource();
        owner.provision(previous, props(policy("app", "s3:GetObject", "first")), ctx(null));
        String original = realIam.getRolePolicy("first", "app");
        Map<String, String> originalAttributes = new HashMap<>(previous.getAttributes());
        StackResource attempted = resource();
        attempted.setPhysicalId("app");
        attempted.getAttributes().putAll(originalAttributes);
        doAnswer(call -> {
            InlinePolicyChange change = (InlinePolicyChange) call.callRealMethod();
            return new InlinePolicyChange(change.previousDocument(), change.principalId(), change.previousSize(),
                    () -> {
                        throw new AwsException("ServiceFailure", "undo failed", 500);
                    });
        }).when(realIam).putRolePolicyWithRollback(eq("first"), eq("app"), any());

        assertThrows(AwsException.class, () -> owner.provision(attempted,
                props(policy("app", "s3:*", "first", "missing")), ctx("app")));
        owner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertTrue(owner.rollbackUpdate(previous));
        assertEquals(original, realIam.getRolePolicy("first", "app"));
        assertEquals(originalAttributes, previous.getAttributes());
    }

    /** The same document written by someone else is theirs: the undo refuses it, and so does every retry. */
    @Test
    void retriedRollbackKeepsAPolicyItsFirstUndoRefused() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource previous = resource();
        owner.provision(previous, props(policy("app", "s3:GetObject", "first")), ctx(null));
        StackResource attempted = resource();
        attempted.setPhysicalId("app");
        attempted.getAttributes().putAll(previous.getAttributes());
        doAnswer(call -> {
            realIam.putRolePolicy("first", "app", realIam.getRolePolicy("first", "app"));
            throw new AwsException("ServiceFailure", "put failed", 500);
        }).when(realIam).putRolePolicyWithRollback(eq("second"), eq("app"), any());

        assertThrows(AwsException.class, () -> owner.provision(attempted,
                props(policy("app", "s3:*", "first", "second")), ctx("app")));
        String written = realIam.getRolePolicy("first", "app");
        owner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertEquals("ConcurrentModification",
                assertThrows(AwsException.class, () -> owner.rollbackUpdate(previous)).getErrorCode());
        assertEquals(written, realIam.getRolePolicy("first", "app"));
    }

    @Test
    void rollbackToleratesARoleDeletedAfterTheUpdateAddedThePolicy() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx("app"));
        realIam.deleteRolePolicy("second", "app");
        realIam.deleteRole("second");

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("first", r.getAttributes().get("InlineRoleTargets"));
    }

    @Test
    void rollbackDoesNotGiveAPolicyToARoleRecreatedUnderTheSameName() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "second")), ctx("app"));
        realIam.deleteRole("first");
        createRole(realIam, "first");

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore inline policy app on first because its rollback ownership or state changed"
                + " after the update.", failure.getMessage());
        assertEquals(Map.of(), realIam.getRole("first").getInlinePolicies());
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    @Test
    void rollbackLeavesAPolicyOfARoleRecreatedAfterTheUpdateAddedOne() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx("app"));
        realIam.deleteRolePolicy("second", "app");
        realIam.deleteRole("second");
        createRole(realIam, "second");
        realIam.putRolePolicy("second", "app", EMPTY_POLICY_DOCUMENT);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("second", "app"));
    }

    /** Policies written since the update are kept, and refusing them does not keep the other roles from theirs. */
    @Test
    void refusedPoliciesDoNotStopTheRollbackOfTheOthers() throws Exception {
        IamService realIam = realIam();
        createRole(realIam, "fourth");
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx(null));
        String original = realIam.getRolePolicy("second", "app");
        owner.provision(r, props(policy("app", "s3:*", "first", "second", "third", "fourth")), ctx("app"));
        realIam.putRolePolicy("first", "app", EMPTY_POLICY_DOCUMENT);
        realIam.putRolePolicy("third", "app", EMPTY_POLICY_DOCUMENT);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("first", "app"));
        assertEquals(original, realIam.getRolePolicy("second", "app"));
        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("third", "app"));
        assertEquals(Map.of(), realIam.getRole("fourth").getInlinePolicies());

        realIam.putRolePolicy("first", "app", original);
        realIam.deleteRolePolicy("third", "app");
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("first\nsecond", r.getAttributes().get("InlineRoleTargets"));
    }

    @Test
    void rollbackKeepsALaterWriteToAPolicyTheUpdateDidNotChange() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx("app"));
        realIam.putRolePolicy("first", "app", EMPTY_POLICY_DOCUMENT);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("first", "app"));
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    /** A rename over a policy from outside the stack: both documents fit only once the new one is undone. */
    @Test
    void rollbackRestoresARenamedPolicyWithinTheQuota() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:" + "a".repeat(9_000), "first")), ctx(null));
        realIam.putRolePolicy("first", "taken", EMPTY_POLICY_DOCUMENT);
        Map<String, String> original = Map.copyOf(realIam.getRole("first").getInlinePolicies());
        owner.provision(r, props(policy("taken", "s3:" + "b".repeat(9_000), "first")), ctx("app"));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(original, realIam.getRole("first").getInlinePolicies());
    }

    /** The document an update replaced must not stay on the resource once the update commits. */
    @Test
    void committedUpdateDropsTheSnapshot() throws Exception {
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam()));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:*", "first")), ctx("app"));

        owner.completeUpdate(r);

        assertFalse(r.getAttributes().containsKey(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(owner.rollbackUpdate(r));
    }

    /** A stack whose rollback failed under an earlier version of Floci stored the earlier documents alone. */
    @Test
    void aSnapshotWithoutTheChangesPutsTheEarlierDocumentsBack() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        String original = realIam.getRolePolicy("first", "app");
        owner.provision(r, props(policy("app", "s3:*", "first", "second")), ctx("app"));
        ObjectNode snapshot = (ObjectNode) CfnRollback.updateSnapshot(r, CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR);
        for (JsonNode entry : snapshot.path("written")) {
            JsonNode before = ((ObjectNode) entry).remove("change").path("before");
            if (!before.isNull()) {
                ((ObjectNode) entry).set("previous", before);
            }
        }
        r.getAttributes().put(CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Map.of("app", original), realIam.getRole("first").getInlinePolicies());
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    /** A stack deleted after a rollback that failed takes off what is on the principals: the old policy and the new. */
    @Test
    void aDeleteAfterAFailedRollbackTakesOffWhatIsBackAndWhatTheUpdateLeft() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("renamed", "s3:*", "first", "second")), ctx("app"));
        doThrow(new AwsException("AccessDenied", "no", 403))
                .when(realIam).undoInlinePolicyChange(eq("Role"), eq("second"), eq("renamed"), any());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals(Set.of("app"), realIam.getRole("first").getInlinePolicies().keySet());
        assertEquals(Set.of("renamed"), realIam.getRole("second").getInlinePolicies().keySet());

        owner.delete(r, "us-east-1");

        // Catches: a failed rollback that leaves the resource naming the policy of the update alone, so the
        // delete of the stack leaves the old policy on the role, or one that forgets what the update added.
        assertEquals(Map.of(), realIam.getRole("first").getInlinePolicies());
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    /** As above, for an update that failed itself and could not take off the policy it added. */
    @Test
    void aDeleteAfterAnUpdateWhoseUndoFailedTakesOffWhatItAdded() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource previous = resource();
        owner.provision(previous, props(policy("app", "s3:GetObject", "first")), ctx(null));
        StackResource attempted = resource();
        attempted.setPhysicalId("app");
        attempted.getAttributes().putAll(previous.getAttributes());
        doAnswer(call -> {
            InlinePolicyChange change = (InlinePolicyChange) call.callRealMethod();
            return new InlinePolicyChange(change.previousDocument(), change.principalId(), change.previousSize(),
                    () -> {
                        throw new AwsException("AccessDenied", "no", 403);
                    });
        }).when(realIam).putRolePolicyWithRollback(eq("second"), eq("app"), any());
        assertThrows(AwsException.class, () -> owner.provision(attempted,
                props(policy("app", "s3:*", "first", "second", "missing")), ctx("app")));
        owner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertEquals(Set.of("app"), realIam.getRole("second").getInlinePolicies().keySet());

        owner.delete(previous, "us-east-1");

        assertEquals(Map.of(), realIam.getRole("first").getInlinePolicies());
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    private static IamService realIam() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user",
                EMPTY_POLICY_DOCUMENT));
        List.of("first", "second", "third").forEach(name -> createRole(realIam, name));
        return realIam;
    }

    private static void createRole(IamService service, String name) {
        service.createRole(name, "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
    }

    private static String policy(String name, String action, String... roles) {
        return """
                {"PolicyName": "%s", "Roles": ["%s"], "PolicyDocument": {"Version": "2012-10-17",
                 "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]}}"""
                .formatted(name, String.join("\", \"", roles), action);
    }

    private StackResource provisionedWithStatement(String statement, StackResource... peers) throws Exception {
        StackResource created = resource();
        provisioner.provision(created, props(EVERY_KIND.replace("\"Statement\": []", "\"Statement\": " + statement)),
                ctx(null, peers));
        return created;
    }

    /** The principals hold what is put to them and give it back as IAM does, by {@code kind:principal:policy name}. */
    private Map<String, String> principalsHoldWhatIsPut() {
        Map<String, String> held = new HashMap<>();
        when(iam.getRolePolicy(anyString(), anyString())).thenAnswer(holding(held, "Role"));
        doAnswer(storing(held, "Role")).when(iam).putRolePolicy(anyString(), anyString(), anyString());
        doAnswer(storing(held, "Role")).when(iam).restoreRolePolicy(anyString(), anyString(), anyString());
        doAnswer(removing(held, "Role")).when(iam).deleteRolePolicy(anyString(), anyString());
        when(iam.getUserPolicy(anyString(), anyString())).thenAnswer(holding(held, "User"));
        doAnswer(storing(held, "User")).when(iam).putUserPolicy(anyString(), anyString(), anyString());
        doAnswer(storing(held, "User")).when(iam).restoreUserPolicy(anyString(), anyString(), anyString());
        doAnswer(removing(held, "User")).when(iam).deleteUserPolicy(anyString(), anyString());
        when(iam.getGroupPolicy(anyString(), anyString())).thenAnswer(holding(held, "Group"));
        doAnswer(storing(held, "Group")).when(iam).putGroupPolicy(anyString(), anyString(), anyString());
        doAnswer(storing(held, "Group")).when(iam).restoreGroupPolicy(anyString(), anyString(), anyString());
        doAnswer(removing(held, "Group")).when(iam).deleteGroupPolicy(anyString(), anyString());
        return held;
    }

    private static String heldKey(String kind, InvocationOnMock call) {
        return kind + ":" + call.getArgument(0) + ":" + call.getArgument(1);
    }

    private static Answer<Object> holding(Map<String, String> held, String kind) {
        return call -> held.get(heldKey(kind, call));
    }

    private static Answer<Object> storing(Map<String, String> held, String kind) {
        return call -> {
            held.put(heldKey(kind, call), call.getArgument(2));
            return null;
        };
    }

    private static Answer<Object> removing(Map<String, String> held, String kind) {
        return call -> {
            held.remove(heldKey(kind, call));
            return null;
        };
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

    /** The context of a provision; {@code peers} are the other policy resources of the stack, with what they claim. */
    private ProvisionContext ctx(String priorPhysicalId, StackResource... peers) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.attributesOfOtherResources(any()))
                .thenReturn(Arrays.stream(peers).map(StackResource::getAttributes).toList());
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
