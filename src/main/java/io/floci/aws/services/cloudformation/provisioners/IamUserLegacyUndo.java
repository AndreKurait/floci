package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.model.IamUser;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Undoes an {@code AWS::IAM::User} update from a record stored before {@link IamUpdateUndo} was there, so a
 * stack that waits for its rollback, or for {@code ContinueUpdateRollback}, can still finish it. Such a record
 * says under {@code userName} whose it is, and holds what the user had under the names the update touched
 * ({@code groupsTouched}, {@code groupsHeld} and so on) instead of what the update wrote. No new record has
 * this form.
 */
final class IamUserLegacyUndo {

    private final CfnIam iam;

    IamUserLegacyUndo(CfnIam iam) {
        this.iam = iam;
    }

    /** Whether {@code snapshot} is a record of this form. */
    static boolean reads(JsonNode snapshot) {
        return snapshot.has("userName");
    }

    /** Puts back what the update of {@code snapshot} changed on the user it did not create, or throws. */
    void restore(StackResource resource, JsonNode snapshot, String userName) {
        IllegalStateException failure = new IllegalStateException(
                "Could not restore user " + userName + " to the state before the update");
        if (!restoreUser(resource, snapshot, userName, failure)) {
            throw CfnRollback.firstFailure(failure);
        }
    }

    /**
     * Three stages, each only if the one before it worked, so the user never holds a policy the update
     * added under the boundary or tags it had before the update. What the update added comes off first:
     * its groups, managed attachments, inline policies, a rewritten one included, and tags. Then the
     * boundary the user had comes back, or a boundary the update added goes. Only then do the tags, and
     * after them the groups, attachments and policies the update took away or rewrote, return. A user
     * deleted and recreated under its name since the update is not touched at all.
     */
    private boolean restoreUser(StackResource resource, JsonNode snapshot, String userName,
                                IllegalStateException failure) {
        String userId = CfnRollback.snapshotText(snapshot, "userId");
        IamUser current = iam.getUser(userName);
        if (!userId.equals(current.getUserId())) {
            throw new IllegalStateException("Could not restore user " + userName
                    + ": it was replaced outside the stack");
        }
        String boundary = CfnRollback.snapshotText(snapshot, "permissionsBoundary");
        JsonNode profile = snapshot.path("loginProfile");
        boolean restored = restoreLoginProfile(profile, userName, failure);
        boolean removalsDone = CfnRollback.attemptIamCleanup(failure,
                "remove user " + userName + " from the groups the update added",
                () -> removeFromGroupsTheUpdateAdded(snapshot, userName, current));
        removalsDone &= CfnRollback.attemptIamCleanup(failure,
                "detach the policies the update attached from user " + userName,
                () -> detachPoliciesTheUpdateAttached(snapshot, userName, current));
        removalsDone &= CfnRollback.attemptIamCleanup(failure,
                "take the inline policies the update wrote off user " + userName,
                () -> deleteInlinePoliciesTheUpdateWrote(snapshot, userName, current));
        // A tag the update added is part of what it added: under ABAC a leftover one grants.
        removalsDone &= CfnRollback.attemptIamCleanup(failure,
                "take the tags the update added off user " + userName,
                () -> CfnRollback.untagDropped(CfnRollback.snapshotTagKeys(snapshot),
                        CfnRollback.snapshotTags(snapshot), keys -> iam.untagUser(userName, keys)));
        boolean capBack = false;
        if (removalsDone) {
            boolean boundaryBack = boundary == null || CfnRollback.attemptIamCleanup(failure,
                    "restore permissions boundary of user " + userName, () -> {
                        if (!boundary.equals(current.getPermissionsBoundaryArn())) {
                            iam.restoreUserPermissionsBoundary(userName, boundary, userId);
                        }
                    });
            boolean addedBoundaryOff = boundary != null || current.getPermissionsBoundaryArn() == null
                    || CfnRollback.attemptIamCleanup(failure,
                            "remove the permissions boundary the update added to user " + userName,
                            () -> iam.deleteUserPermissionsBoundary(userName, userId));
            capBack = boundaryBack && addedBoundaryOff;
        }
        restored &= removalsDone && capBack;
        // The tags the user had come back before the groups and policies: none returns under the tags of the update.
        boolean tagsBack = capBack && CfnRollback.attemptIamCleanup(failure,
                "restore the tags of user " + userName,
                () -> CfnRollback.tagDesired(CfnRollback.snapshotTags(snapshot), tags -> iam.tagUser(userName, tags)));
        restored &= tagsBack;
        if (tagsBack) {
            restored &= CfnRollback.attemptIamCleanup(failure,
                    "add user " + userName + " to the groups it held",
                    () -> addToGroupsTheUserHeld(snapshot, userName, current));
            restored &= CfnRollback.attemptIamCleanup(failure,
                    "attach the policies user " + userName + " held",
                    () -> attachPoliciesTheUserHeld(snapshot, userName, current));
            restored &= CfnRollback.attemptIamCleanup(failure,
                    "put back the inline policies user " + userName + " held",
                    () -> putBackInlinePoliciesTheUserHeld(snapshot, userName, current));
        }
        restored &= CfnRollback.attemptIamCleanup(failure, "restore path of user " + userName, () -> {
            String path = CfnRollback.snapshotText(snapshot, "path");
            if (!path.equals(current.getPath())) {
                iam.updateUser(userName, path, userId);
            }
            // GetAtt Arn names the user at its path, which the update changed and the rollback has put back.
            resource.getAttributes().put("Arn", iam.getUser(userName).getArn());
        });
        if (JsonNodes.asBoolean(profile.path("deleted"), false)
                || JsonNodes.asBoolean(profile.path("passwordChanged"), false)) {
            failure.addSuppressed(new IllegalStateException("The console password of user " + userName
                    + " cannot be restored: the one before the update is not kept"));
            restored = false;
        }
        return restored;
    }

    /** Groups the user did not hold, under the names the update touched. */
    private void removeFromGroupsTheUpdateAdded(JsonNode snapshot, String userName, IamUser current) {
        Set<String> heldGroups = names(snapshot, "groupsHeld");
        for (String group : names(snapshot, "groupsTouched")) {
            if (!heldGroups.contains(group) && current.getGroupNames().contains(group)) {
                iam.removeUserFromGroup(group, userName);
            }
        }
    }

    /** Managed policies the user did not hold, under the ARNs the update touched. */
    private void detachPoliciesTheUpdateAttached(JsonNode snapshot, String userName, IamUser current) {
        Set<String> heldPolicies = names(snapshot, "managedPolicyArnsHeld");
        for (String arn : names(snapshot, "managedPolicyArnsTouched")) {
            if (!heldPolicies.contains(arn) && current.getAttachedPolicyArns().contains(arn)) {
                iam.detachUserPolicy(userName, arn);
            }
        }
    }

    /**
     * Inline policies the user did not hold, under the names the update touched. One the user held and the
     * update rewrote comes off too: the old document returns with the rest, once the boundary is back, and a
     * restore that fails leaves the policy off, not the update's version.
     */
    private void deleteInlinePoliciesTheUpdateWrote(JsonNode snapshot, String userName, IamUser current) {
        JsonNode heldInline = snapshot.path("inlinePoliciesHeld");
        for (String name : names(snapshot, "inlinePolicyNamesTouched")) {
            String live = current.getInlinePolicies().get(name);
            if (live != null && !live.equals(CfnRollback.snapshotText(heldInline, name))) {
                iam.deleteUserPolicy(userName, name);
            }
        }
    }

    /** Groups the user held, under the names the update touched. */
    private void addToGroupsTheUserHeld(JsonNode snapshot, String userName, IamUser current) {
        Set<String> heldGroups = names(snapshot, "groupsHeld");
        for (String group : names(snapshot, "groupsTouched")) {
            if (heldGroups.contains(group) && !current.getGroupNames().contains(group)) {
                iam.addUserToGroup(group, userName);
            }
        }
    }

    /** Managed policies the user held, under the ARNs the update touched. */
    private void attachPoliciesTheUserHeld(JsonNode snapshot, String userName, IamUser current) {
        Set<String> heldPolicies = names(snapshot, "managedPolicyArnsHeld");
        for (String arn : names(snapshot, "managedPolicyArnsTouched")) {
            if (heldPolicies.contains(arn) && !current.getAttachedPolicyArns().contains(arn)) {
                iam.attachUserPolicy(userName, arn);
            }
        }
    }

    /** Inline policies the user held, under the names the update touched. */
    private void putBackInlinePoliciesTheUserHeld(JsonNode snapshot, String userName, IamUser current) {
        JsonNode heldInline = snapshot.path("inlinePoliciesHeld");
        for (String name : names(snapshot, "inlinePolicyNamesTouched")) {
            String document = CfnRollback.snapshotText(heldInline, name);
            if (document != null && !document.equals(current.getInlinePolicies().get(name))) {
                iam.restoreUserPolicy(userName, name, document);
            }
        }
    }

    /** A profile the update created is deleted, and a reset flag it changed is put back. */
    private boolean restoreLoginProfile(JsonNode profile, String userName, IllegalStateException failure) {
        boolean restored = true;
        if (JsonNodes.asBoolean(profile.path("created"), false)) {
            restored = CfnRollback.attemptIamCleanup(failure, "delete the login profile of user " + userName,
                    () -> CfnDeletes.safeDelete("login profile on user", userName,
                            () -> iam.deleteLoginProfile(userName), "NoSuchEntity"));
        }
        if (profile.hasNonNull("previousResetRequired")) {
            boolean previous = JsonNodes.asBoolean(profile.path("previousResetRequired"), false);
            restored &= CfnRollback.attemptIamCleanup(failure,
                    "restore the password reset flag of user " + userName,
                    () -> iam.updateLoginProfile(userName, null, previous));
        }
        return restored;
    }

    static Set<String> names(JsonNode snapshot, String field) {
        Set<String> names = new LinkedHashSet<>();
        snapshot.path(field).forEach(name -> names.add(JsonNodes.asText(name)));
        return names;
    }
}
