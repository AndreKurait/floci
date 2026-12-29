package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/** Rolls back stacks whose update was recorded in the form {@link IamUserLegacyUndo} reads. */
class IamUserLegacyUndoTest {

    private static final String SNAPSHOT = "__FlociIamUserUpdateSnapshot";
    private static final String OLD = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
    private static final String NEW = OLD.replace("s3:GetObject", "s3:*");

    private final IamService iam =
            spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", OLD));
    private final IamUserCfnProvisioner provisioner =
            new IamUserCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));

    private String oldPolicy;
    private String newPolicy;

    @BeforeEach
    void createPoliciesAndGroups() {
        oldPolicy = iam.createPolicy("old", "/", null, OLD, Map.of()).getArn();
        newPolicy = iam.createPolicy("new", "/", null, NEW, Map.of()).getArn();
        iam.createGroup("old-group", "/");
        iam.createGroup("new-group", "/");
        iam.createGroup("outside-group", "/");
    }

    /** The user as the update left it, and its resource with the tracked names of the update. */
    private StackResource updatedUser(String snapshot) {
        IamUser user = iam.createUser("app-user", "/after/");
        iam.putUserPermissionsBoundary("app-user", newPolicy);
        iam.addUserToGroup("new-group", "app-user");
        iam.addUserToGroup("outside-group", "app-user");
        iam.attachUserPolicy("app-user", newPolicy);
        iam.putUserPolicy("app-user", "rewritten", NEW);
        iam.putUserPolicy("app-user", "added", NEW);
        iam.putUserPolicy("app-user", "outside", NEW);
        iam.tagUser("app-user", Map.of("team", "after", "added", "yes", "outside", "yes"));
        iam.createLoginProfile("app-user", "Sup3r$ecret!", true);

        StackResource resource = new StackResource();
        resource.setLogicalId("AppUser");
        resource.setResourceType("AWS::IAM::User");
        resource.setPhysicalId("app-user");
        resource.setAttributes(new HashMap<>(Map.of(
                "Arn", user.getArn(),
                "__FlociUserId", user.getUserId(),
                "__FlociGroups", "new-group",
                "__FlociManagedPolicyArns", newPolicy,
                "__FlociInlinePolicyNames", "added\nrewritten",
                "__FlociRollbackOwned", "true",
                SNAPSHOT, snapshot.replace("USER_ID", user.getUserId()))));
        return resource;
    }

    /** What IamUserCfnProvisioner stored for an update of the user, before this form was replaced. */
    private static final String UPDATED = """
            {"userName":"app-user","created":false,"trackedGroups":["old-group"],
            "trackedManagedArns":["arn:aws:iam::123456789012:policy/old"],
            "trackedInlineNames":["removed","rewritten"],"userId":"USER_ID","path":"/before/",
            "permissionsBoundary":"arn:aws:iam::123456789012:policy/old",
            "groupsTouched":["new-group","old-group"],"groupsHeld":["old-group"],
            "managedPolicyArnsTouched":["arn:aws:iam::123456789012:policy/new","arn:aws:iam::123456789012:policy/old"],
            "managedPolicyArnsHeld":["arn:aws:iam::123456789012:policy/old"],
            "inlinePolicyNamesTouched":["added","removed","rewritten"],
            "inlinePoliciesHeld":{"removed":"DOCUMENT","rewritten":"DOCUMENT"},
            "tagKeys":["added","cost","outside","team"],
            "tags":{"cost":"before","outside":"yes","team":"before"},
            "loginProfile":{"created":false,"deleted":false,"passwordChanged":false,"previousResetRequired":true}}
            """.replace("DOCUMENT", OLD.replace("\"", "\\\""));

    /** What it stored for an update that created the user, as somebody had deleted it. */
    private static final String CREATED = """
            {"userName":"app-user","created":true,"trackedGroups":["new-group"],
            "trackedManagedArns":["arn:aws:iam::123456789012:policy/new"],
            "trackedInlineNames":["added","rewritten"]}
            """;

    private void assertRestored(StackResource resource) {
        IamUser user = iam.getUser("app-user");
        assertEquals("/before/", user.getPath());
        assertEquals(oldPolicy, user.getPermissionsBoundaryArn());
        assertEquals(Set.of("old-group", "outside-group"), Set.copyOf(user.getGroupNames()));
        assertEquals(List.of(oldPolicy), user.getAttachedPolicyArns());
        assertEquals(Map.of("removed", OLD, "rewritten", OLD, "outside", NEW), user.getInlinePolicies());
        assertEquals(Map.of("cost", "before", "team", "before", "outside", "yes"), user.getTags());
        assertEquals(user.getArn(), resource.getAttributes().get("Arn"));
    }

    private void assertTracksWhatItDidBeforeTheUpdate(StackResource resource, Set<String> groups,
                                                      Set<String> policies, Set<String> inline) {
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        assertEquals(groups, CfnTrackedSets.read(resource, "__FlociGroups"));
        assertEquals(policies, CfnTrackedSets.read(resource, "__FlociManagedPolicyArns"));
        assertEquals(inline, CfnTrackedSets.read(resource, "__FlociInlinePolicyNames"));
    }

    @Test
    void theUserIsPutBackAsItWasBeforeTheUpdate() {
        StackResource resource = updatedUser(UPDATED);

        assertTrue(provisioner.rollbackUpdate(resource));

        assertRestored(resource);
        assertTracksWhatItDidBeforeTheUpdate(resource, Set.of("old-group"), Set.of(oldPolicy),
                Set.of("removed", "rewritten"));
    }

    /** ContinueUpdateRollback finds the snapshot again and does what is left. */
    @Test
    void aStepThatFailedIsDoneByTheNextRollback() {
        StackResource resource = updatedUser(UPDATED);
        doThrow(new AwsException("ServiceFailure", "detach failed", 500)).doCallRealMethod()
                .when(iam).detachUserPolicy("app-user", newPolicy);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));

        assertEquals("detach failed", failure.getMessage());
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        assertEquals(newPolicy, iam.getUser("app-user").getPermissionsBoundaryArn());
        assertFalse(iam.getUser("app-user").getInlinePolicies().containsKey("removed"));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertRestored(resource);
    }

    @Test
    void aReplacedPasswordIsReportedAfterTheRestIsRestored() {
        StackResource resource = updatedUser(UPDATED.replace("\"passwordChanged\":false", "\"passwordChanged\":true")
                .replace("\"previousResetRequired\":true", "\"previousResetRequired\":false"));

        RuntimeException failure = assertThrows(RuntimeException.class, () -> provisioner.rollbackUpdate(resource));

        assertEquals("The console password of user app-user cannot be restored: the one before the update is not kept",
                failure.getMessage());
        assertRestored(resource);
        assertFalse(iam.getLoginProfile("app-user").isPasswordResetRequired());
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aUserTheUpdateCreatedIsDeletedWithWhatItGot() {
        StackResource resource = updatedUser(CREATED);
        resource.getAttributes().putAll(Map.of("__FlociGroups", "old-group", "__FlociManagedPolicyArns", oldPolicy,
                "__FlociInlinePolicyNames", "removed\nrewritten"));

        assertTrue(provisioner.rollbackUpdate(resource));

        assertEquals("NoSuchEntity",
                assertThrows(AwsException.class, () -> iam.getUser("app-user")).getErrorCode());
        assertTracksWhatItDidBeforeTheUpdate(resource, Set.of("new-group"), Set.of(newPolicy),
                Set.of("added", "rewritten"));
        // A user that is gone already counts as rolled back.
        resource.getAttributes().put(SNAPSHOT, CREATED);
        assertTrue(provisioner.rollbackUpdate(resource));
    }

    @Test
    void aUserTheUpdateCreatedStaysWhileItsDeletionFails() {
        StackResource resource = updatedUser(CREATED);
        doThrow(new AwsException("ServiceFailure", "delete failed", 500)).doCallRealMethod()
                .when(iam).deleteUser("app-user");

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertThrows(AwsException.class, () -> iam.getUser("app-user"));
    }

    /** Someone deleted the user and made another of the same name, which is not the stack's. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aUserReplacedSinceTheUpdateIsLeftAlone(boolean created) {
        StackResource resource = updatedUser(created ? CREATED : UPDATED);
        String updated = iam.getUser("app-user").getUserId();
        iam.getUser("app-user").setUserId("AIDAOTHER");

        assertThrows(RuntimeException.class, () -> provisioner.rollbackUpdate(resource));

        assertLeftAsTheUpdateMadeIt();
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        iam.getUser("app-user").setUserId(updated);
    }

    /** Whose record it is cannot be told, and a rollback that reported success would leave the user as it is. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"created\":true}",
            "{\"created\":true,\"name\":\"\",\"id\":\"USER_ID\"}",
            "{\"created\":true,\"name\":\"app-user\"}",
            "{\"created\":false,\"id\":\"USER_ID\",\"changes\":{}}",
            "{\"created\":true,\"userName\":\"\"}",
            "{\"created\":true,\"userName\":null}",
            "{\"created\":false,\"userName\":\"app-user\"}",
            "[]"
    })
    void aRecordThatDoesNotNameTheUserFailsTheRollback(String snapshot) {
        StackResource resource = updatedUser(snapshot);

        IllegalStateException failure =
                assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));

        assertTrue(failure.getMessage().startsWith("Cannot roll back the update of user app-user: "),
                failure.getMessage());
        assertLeftAsTheUpdateMadeIt();
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
    }

    /** Without its ID, the user of that name now need not be the one the update created. */
    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void aCreatedUserWithoutAStoredIdIsNotDeleted(String userId) {
        StackResource resource = updatedUser(CREATED);
        resource.getAttributes().put("__FlociUserId", userId);

        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));

        assertLeftAsTheUpdateMadeIt();
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
    }

    /** The boundary the user had is refused, so what the update took away stays away. */
    @Test
    void nothingReturnsWithoutTheBoundaryTheUserHad() {
        StackResource resource = updatedUser(UPDATED);
        doThrow(new AwsException("ServiceFailure", "boundary failed", 500)).doCallRealMethod()
                .when(iam).restoreUserPermissionsBoundary(eq("app-user"), eq(oldPolicy), any());

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(resource));

        IamUser user = iam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(Set.of("outside-group"), Set.copyOf(user.getGroupNames()));
        assertEquals(Map.of("outside", NEW), user.getInlinePolicies());
        assertTrue(provisioner.rollbackUpdate(resource));
        assertRestored(resource);
    }

    private void assertLeftAsTheUpdateMadeIt() {
        IamUser user = iam.getUser("app-user");
        assertEquals("/after/", user.getPath());
        assertEquals(newPolicy, user.getPermissionsBoundaryArn());
        assertEquals(Set.of("new-group", "outside-group"), Set.copyOf(user.getGroupNames()));
        assertEquals(List.of(newPolicy), user.getAttachedPolicyArns());
        assertEquals(Map.of("rewritten", NEW, "added", NEW, "outside", NEW), user.getInlinePolicies());
        assertEquals("after", user.getTags().get("team"));
        assertTrue(iam.getLoginProfile("app-user").isPasswordResetRequired());
    }
}
