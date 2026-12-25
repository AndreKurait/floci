package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.LoginProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * CloudFormation provisioning for {@code AWS::IAM::User}, moved out of the
 * former CloudFormation monolith's switch.
 */
@ApplicationScoped
public class IamUserCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamUserCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String INLINE_NAMES_ATTR = "__FlociInlinePolicyNames";
    private static final String MANAGED_ARNS_ATTR = "__FlociManagedPolicyArns";
    private static final String GROUPS_ATTR = "__FlociGroups";
    private static final String USER_ID_ATTR = "__FlociUserId";
    private static final String SNAPSHOT = CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR;

    private final CfnIam iam;

    @Inject
    public IamUserCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    /**
     * What a failed update did to one inline policy of the user and how to undo it. {@code written} is the
     * document the update put, null for a policy the update took off (the old one is released before its
     * replacement is written, or the template dropped it).
     */
    private record InlinePolicyUndo(String name, InlinePolicyChange change, String written) {
        /** The update added the policy: it comes off first. */
        boolean added() {
            return written != null && change.previousDocument() == null;
        }

        /** The update replaced a document the user held, without taking it off first: off first, back last. */
        boolean rewritten() {
            return written != null && change.previousDocument() != null
                    && !written.equals(change.previousDocument());
        }

        /** The update took the policy off: it goes back last. */
        boolean takenOff() {
            return written == null;
        }
    }

    /** The template's {@code LoginProfile}: the console password and whether the user must change it. */
    private record LoginProfileSetting(String password, boolean passwordResetRequired) {}

    /**
     * What an update did to the console password: made a profile, deleted the one the template dropped, or
     * wrote a new password, and the reset flag the profile had when the update changed it.
     */
    private record LoginProfileChange(boolean created, boolean deleted, boolean passwordChanged,
                                      Boolean previousResetRequired) {
        static final LoginProfileChange NONE = new LoginProfileChange(false, false, false, null);
    }

    /** The user as the update found it: what the rollback puts back, and the tracked sets it carried. */
    private record UserBefore(String userName, String userId, String path, String permissionsBoundary,
                              Set<String> groups, Set<String> managedPolicyArns, Map<String, String> inlinePolicies,
                              Map<String, String> tags, Set<String> trackedGroups, Set<String> trackedManagedArns,
                              Set<String> trackedInlineNames) {}

    /** What the update asked of the user, which names the rollback may touch. */
    private record UserAfter(Collection<String> groups, Collection<String> managedPolicyArns,
                             Collection<String> inlinePolicyNames, Collection<String> tagKeys,
                             LoginProfileChange loginProfile) {}

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::IAM::User");
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String userName = ctx.stablePhysicalName(ctx.resolveOptional(props, "UserName"),
                r.getLogicalId(), 64, false);
        final String resolvedUserName = userName;
        if (ctx.isUpdate() && !ctx.priorPhysicalId().equals(resolvedUserName)) {
            throw new AwsException("ValidationError",
                    "Updating UserName requires resource replacement, which is not supported.", 400);
        }

        String path = ctx.resolveOptional(props, "Path");
        if (path == null) {
            path = "/";
        }
        final String resolvedPath = path;

        List<String> managedPolicyArns = ctx.resolveStringList(props, "ManagedPolicyArns");
        List<String> groups = ctx.resolveStringList(props, "Groups");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String permissionsBoundary = ctx.resolveOptionalLimit(props, "PermissionsBoundary", "AWS::IAM::User");
        LoginProfileSetting loginProfile = resolveLoginProfile(props, ctx);
        boolean loginProfileDropped = loginProfile == null && ctx.previouslyDeclared("LoginProfile");

        IamUser user;
        boolean createdUser = false;
        String priorPath = null;
        String priorUserId = null;
        String priorPermissionsBoundary = null;
        try {
            user = iam.createUser(ctx.reusesPriorEntity(resolvedUserName), resolvedUserName, resolvedPath,
                    permissionsBoundary);
            createdUser = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        } catch (AwsException e) {
            if (!ctx.reusesPriorEntity(resolvedUserName) || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            user = iam.getUser(resolvedUserName);
            String existingUserId = r.getAttributes().get(USER_ID_ATTR);
            if (existingUserId == null || existingUserId.isBlank()
                    || !existingUserId.equals(user.getUserId())) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                throw e;
            }
            priorPath = user.getPath();
            priorUserId = existingUserId;
            priorPermissionsBoundary = user.getPermissionsBoundaryArn();
            if (!resolvedPath.equals(user.getPath())) {
                iam.updateUser(resolvedUserName, resolvedPath, existingUserId);
                user = iam.getUser(resolvedUserName);
            }
        }

        r.setPhysicalId(resolvedUserName);
        r.getAttributes().put("Arn", user.getArn());
        r.getAttributes().put(USER_ID_ATTR, user.getUserId());

        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);
        Set<String> previousGroups = CfnTrackedSets.read(r, GROUPS_ATTR);

        Set<String> originalGroups = new HashSet<>(user.getGroupNames());
        Set<String> originalPolicyArns = new HashSet<>(user.getAttachedPolicyArns());
        Map<String, String> originalInlinePolicies = new HashMap<>(user.getInlinePolicies());
        Map<String, String> originalTags = new HashMap<>(user.getTags());
        UserBefore before = new UserBefore(resolvedUserName, priorUserId, priorPath, priorPermissionsBoundary,
                originalGroups, originalPolicyArns, originalInlinePolicies, originalTags, previousGroups,
                previousManagedArns, previousInlineNames);

        Map<String, String> tagUpdates = new HashMap<>();
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            if (!originalTags.containsKey(entry.getKey())
                    || !entry.getValue().equals(originalTags.get(entry.getKey()))) {
                tagUpdates.put(entry.getKey(), entry.getValue());
            }
        }
        List<String> tagRemovals = new ArrayList<>();
        for (String key : originalTags.keySet()) {
            if (!tags.containsKey(key)) {
                tagRemovals.add(key);
            }
        }

        LinkedHashSet<String> groupsAddedByThisAttempt = new LinkedHashSet<>();
        LinkedHashSet<String> groupsRemovedByThisAttempt = new LinkedHashSet<>();
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashSet<String> attachedByThisAttempt = new LinkedHashSet<>();
        Map<String, Runnable> detachedByThisAttempt = new LinkedHashMap<>();
        LinkedHashSet<String> inlineWrittenByThisAttempt = new LinkedHashSet<>();
        List<InlinePolicyUndo> inlineChanges = new ArrayList<>();
        boolean tagMutationStarted = false;

        final String pathToRestore = priorPath;
        final String userIdToRestore = priorUserId;
        final String boundaryToRestore = priorPermissionsBoundary;
        boolean boundaryChangedByThisAttempt = false;
        LoginProfileChange loginProfileChange = LoginProfileChange.NONE;

        try {
            // createUser() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the user has one and the template dropped it.
            // ID-verified like the path write, here and in the rollback restore.
            if (!createdUser && !Objects.equals(permissionsBoundary, boundaryToRestore)) {
                applyPermissionsBoundary(resolvedUserName, permissionsBoundary, userIdToRestore);
                boundaryChangedByThisAttempt = true;
            }

            for (String groupName : groups) {
                iam.addUserToGroup(groupName, resolvedUserName);
                if (!originalGroups.contains(groupName)) {
                    groupsAddedByThisAttempt.add(groupName);
                }
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iam.canonicalPolicyArn(policyArn);
                iam.attachUserPolicy(resolvedUserName, canonicalArn);
                canonicalPolicyArns.add(canonicalArn);
                if (!originalPolicyArns.contains(canonicalArn)) {
                    attachedByThisAttempt.add(canonicalArn);
                }
            }

            Map<String, String> desiredInlinePolicies = new LinkedHashMap<>();
            if (props != null && props.has("Policies")) {
                for (JsonNode policy : ctx.engine().resolvePropertyShape(props.get("Policies"))) {
                    String declaredName = ctx.resolveOptional(policy, "PolicyName");
                    if (declaredName == null || declaredName.isBlank()) {
                        throw new AwsException("ValidationError",
                                "An inline policy on user " + resolvedUserName + " has no PolicyName.", 400);
                    }
                    final String policyName = declaredName;
                    JsonNode document = policy.get("PolicyDocument");
                    if (document == null || document.isNull()) {
                        throw new AwsException("ValidationError",
                                "Inline policy '" + policyName + "' on user " + resolvedUserName
                                        + " has no PolicyDocument.", 400);
                    }
                    desiredInlinePolicies.put(policyName, ctx.engine().resolveJsonAttributeStrict(document));
                }
            }

            for (String stale : previousInlineNames) {
                if (originalInlinePolicies.containsKey(stale)
                        && !originalInlinePolicies.get(stale).equals(desiredInlinePolicies.get(stale))) {
                    inlineChanges.add(new InlinePolicyUndo(stale,
                            iam.deleteUserPolicyWithRollback(resolvedUserName, stale), null));
                }
            }
            // Release replaced documents before writing, including policies that retain their names.
            for (Map.Entry<String, String> policy : desiredInlinePolicies.entrySet()) {
                inlineChanges.add(new InlinePolicyUndo(policy.getKey(), iam.putUserPolicyWithRollback(
                        resolvedUserName, policy.getKey(), policy.getValue()), policy.getValue()));
                inlineWrittenByThisAttempt.add(policy.getKey());
            }
            for (String stale : previousManagedArns) {
                if (!canonicalPolicyArns.contains(stale) && originalPolicyArns.contains(stale)) {
                    detachedByThisAttempt.put(stale,
                            iam.detachUserPolicyWithRollback(resolvedUserName, stale));
                }
            }
            for (String stale : previousGroups) {
                if (!groups.contains(stale) && originalGroups.contains(stale)) {
                    iam.removeUserFromGroup(stale, resolvedUserName);
                    groupsRemovedByThisAttempt.add(stale);
                }
            }
            if (!tagUpdates.isEmpty() || !tagRemovals.isEmpty()) {
                tagMutationStarted = true;
                if (!tagUpdates.isEmpty()) {
                    iam.tagUser(resolvedUserName, tagUpdates);
                }
                if (!tagRemovals.isEmpty()) {
                    iam.untagUser(resolvedUserName, tagRemovals);
                }
            }
            // Last, so the one write that can be refused for the password alone (the account's password
            // policy) leaves every earlier change to be rolled back by the handler below.
            loginProfileChange = applyLoginProfile(resolvedUserName, loginProfile, loginProfileDropped);
        } catch (RuntimeException failure) {
            boolean cleanupSucceeded = true;

            // A failed update is taken apart in three stages, each only if the one before it worked.
            // What the update added comes off first, its tags included, which also keeps the user within
            // its quotas while the old policies are still off. Then the boundary the user had comes
            // back, or a boundary the update added goes. Only then do the old tags, groups, attachments
            // and policies go back. The user never holds a policy the update added under the boundary or
            // tags it had before the update: if a removal fails, the update's boundary and tags stay in
            // place and nothing is put back.
            boolean removalsDone = true;
            for (InlinePolicyUndo undo : inlineChanges.reversed()) {
                if (undo.added() && !CfnRollback.attemptIamCleanup(failure,
                        "remove inline policy " + undo.name() + " on user " + resolvedUserName,
                        undo.change().rollback())) {
                    removalsDone = false;
                } else if (undo.rewritten() && !CfnRollback.attemptIamCleanup(failure,
                        "take the update's version of inline policy " + undo.name() + " off user "
                                + resolvedUserName,
                        () -> takeOffInlinePolicy(resolvedUserName, undo.name()))) {
                    removalsDone = false;
                }
            }

            List<String> rollbackArns = new ArrayList<>(attachedByThisAttempt);
            Collections.reverse(rollbackArns);
            for (String policyArn : rollbackArns) {
                String cleanupDescription = "detach policy " + policyArn + " from user " + resolvedUserName;
                if (!CfnRollback.attemptIamCleanup(failure, cleanupDescription,
                        () -> iam.detachUserPolicy(resolvedUserName, policyArn))) {
                    removalsDone = false;
                }
            }

            List<String> rollbackGroups = new ArrayList<>(groupsAddedByThisAttempt);
            Collections.reverse(rollbackGroups);
            for (String groupName : rollbackGroups) {
                String cleanupDescription = "remove user " + resolvedUserName + " from group " + groupName;
                if (!CfnRollback.attemptIamCleanup(failure, cleanupDescription,
                        () -> iam.removeUserFromGroup(groupName, resolvedUserName))) {
                    removalsDone = false;
                }
            }

            // A tag the update added is part of what it added: under ABAC a leftover one grants.
            if (tagMutationStarted) {
                List<String> introducedTagKeys = new ArrayList<>(tags.keySet());
                introducedTagKeys.removeAll(originalTags.keySet());
                if (!introducedTagKeys.isEmpty()
                        && !CfnRollback.attemptIamCleanup(failure,
                        "remove newly applied tags from user " + resolvedUserName,
                        () -> iam.untagUser(resolvedUserName, introducedTagKeys))) {
                    removalsDone = false;
                }
            }

            boolean capBack = false;
            if (removalsDone) {
                boolean boundaryBack = !boundaryChangedByThisAttempt || boundaryToRestore == null
                        || CfnRollback.attemptIamCleanup(failure,
                                "restore prior permissions boundary on user " + resolvedUserName,
                                () -> applyPermissionsBoundary(resolvedUserName, boundaryToRestore,
                                        userIdToRestore));
                boolean addedBoundaryOff = !boundaryChangedByThisAttempt || boundaryToRestore != null
                        || CfnRollback.attemptIamCleanup(failure,
                                "remove the permissions boundary the update added to user " + resolvedUserName,
                                () -> applyPermissionsBoundary(resolvedUserName, null, userIdToRestore));
                capBack = boundaryBack && addedBoundaryOff;
            }
            if (!removalsDone || !capBack) {
                cleanupSucceeded = false;
            }

            // The tags the user had come back before the groups and policies: none returns under the tags
            // of the update.
            boolean tagsBack = capBack;
            if (capBack && tagMutationStarted && !originalTags.isEmpty()) {
                tagsBack = CfnRollback.attemptIamCleanup(failure,
                        "restore prior tags on user " + resolvedUserName,
                        () -> iam.tagUser(resolvedUserName, originalTags));
                if (!tagsBack) {
                    cleanupSucceeded = false;
                }
            }
            if (tagsBack) {
                for (String groupName : groupsRemovedByThisAttempt) {
                    if (!CfnRollback.attemptIamCleanup(failure,
                            "re-add user " + resolvedUserName + " to group " + groupName,
                            () -> iam.addUserToGroup(groupName, resolvedUserName))) {
                        cleanupSucceeded = false;
                    }
                }
                for (Map.Entry<String, Runnable> detached : detachedByThisAttempt.entrySet()) {
                    String policyArn = detached.getKey();
                    if (!CfnRollback.attemptIamCleanup(failure,
                            "reattach policy " + policyArn + " to user " + resolvedUserName,
                            detached.getValue())) {
                        cleanupSucceeded = false;
                    }
                }
                for (InlinePolicyUndo undo : inlineChanges.reversed()) {
                    if (undo.takenOff() && !CfnRollback.attemptIamCleanup(failure,
                            "restore inline policy " + undo.name() + " on user " + resolvedUserName,
                            undo.change().rollback())) {
                        cleanupSucceeded = false;
                    } else if (undo.rewritten() && !CfnRollback.attemptIamCleanup(failure,
                            "restore inline policy " + undo.name() + " on user " + resolvedUserName,
                            () -> iam.restoreUserPolicy(resolvedUserName, undo.name(),
                                    undo.change().previousDocument()))) {
                        cleanupSucceeded = false;
                    }
                }
            } else {
                LOG.warnv("Not putting policies back on user {0}: what the update added was not all taken off, "
                        + "or its permissions boundary or tags were not put back", resolvedUserName);
            }

            if (pathToRestore != null) {
                if (!CfnRollback.attemptIamCleanup(failure, "restore prior path on user " + resolvedUserName, () -> {
                    iam.updateUser(resolvedUserName, pathToRestore, userIdToRestore);
                    r.getAttributes().put("Arn", iam.getUser(resolvedUserName).getArn());
                })) {
                    cleanupSucceeded = false;
                }
            }

            if (createdUser) {
                if (!CfnRollback.attemptIamCleanup(failure, "delete user " + resolvedUserName,
                        () -> iam.deleteUser(resolvedUserName))) {
                    cleanupSucceeded = false;
                }
                if (cleanupSucceeded) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            }
            if (!createdUser && !cleanupSucceeded) {
                r.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not restore user after failed update: " + failure.getMessage());
            }
            throw failure;
        }

        CfnTrackedSets.write(r, INLINE_NAMES_ATTR, inlineWrittenByThisAttempt);
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR, canonicalPolicyArns);
        CfnTrackedSets.write(r, GROUPS_ATTR, groups);
        if (ctx.isUpdate()) {
            recordUpdateSnapshot(r, createdUser, before, new UserAfter(groups, canonicalPolicyArns,
                    inlineWrittenByThisAttempt, tags.keySet(), loginProfileChange));
        }
    }

    /** Null when the template has no {@code LoginProfile}; a profile without a {@code Password} is refused. */
    private static LoginProfileSetting resolveLoginProfile(JsonNode props, ProvisionContext ctx) {
        JsonNode declared = props == null ? null : props.get("LoginProfile");
        if (declared == null || declared.isNull()) {
            return null;
        }
        String password = ctx.resolveOptional(declared, "Password");
        if (password == null || password.isEmpty()) {
            throw new AwsException("ValidationError", "Property Password cannot be empty in LoginProfile.", 400);
        }
        Boolean resetRequired = ctx.resolveOptionalBoolean(declared, "PasswordResetRequired");
        return new LoginProfileSetting(password, Boolean.TRUE.equals(resetRequired));
    }

    /**
     * Creates the user's console password, or changes only what the template changed on the one it has: a
     * password that is already the stored one is not written again, as the account's reuse rule would refuse
     * it. A template that drops {@code LoginProfile} deletes the profile it declared before; one the stack
     * never declared stays. Returns what it did, for the rollback.
     */
    private LoginProfileChange applyLoginProfile(String userName, LoginProfileSetting setting, boolean dropped) {
        if (setting == null) {
            if (!dropped) {
                return LoginProfileChange.NONE;
            }
            boolean existed = currentLoginProfile(userName) != null;
            CfnDeletes.safeDelete("login profile on user", userName,
                    () -> iam.deleteLoginProfile(userName), "NoSuchEntity");
            return new LoginProfileChange(false, existed, false, null);
        }
        LoginProfile current = currentLoginProfile(userName);
        if (current == null) {
            iam.createLoginProfile(userName, setting.password(), setting.passwordResetRequired());
            return new LoginProfileChange(true, false, false, null);
        }
        String password = setting.password().equals(current.getPassword()) ? null : setting.password();
        Boolean resetRequired = setting.passwordResetRequired() == current.isPasswordResetRequired()
                ? null : setting.passwordResetRequired();
        if (password != null || resetRequired != null) {
            iam.updateLoginProfile(userName, password, resetRequired);
        }
        return new LoginProfileChange(false, false, password != null,
                resetRequired == null ? null : current.isPasswordResetRequired());
    }

    /** The user's console password profile, or null when it has none. */
    private LoginProfile currentLoginProfile(String userName) {
        try {
            return iam.getLoginProfile(userName);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    private static void recordUpdateSnapshot(StackResource r, boolean created, UserBefore before, UserAfter after) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("userName", before.userName());
        snapshot.put("created", created);
        putNames(snapshot, "trackedGroups", before.trackedGroups());
        putNames(snapshot, "trackedManagedArns", before.trackedManagedArns());
        putNames(snapshot, "trackedInlineNames", before.trackedInlineNames());
        if (!created) {
            snapshot.put("userId", before.userId());
            snapshot.put("path", before.path());
            snapshot.put("permissionsBoundary", before.permissionsBoundary());
            Set<String> groups = touched(before.trackedGroups(), after.groups());
            putNames(snapshot, "groupsTouched", groups);
            putNames(snapshot, "groupsHeld", held(groups, before.groups()));
            Set<String> managed = touched(before.trackedManagedArns(), after.managedPolicyArns());
            putNames(snapshot, "managedPolicyArnsTouched", managed);
            putNames(snapshot, "managedPolicyArnsHeld", held(managed, before.managedPolicyArns()));
            Set<String> inline = touched(before.trackedInlineNames(), after.inlinePolicyNames());
            putNames(snapshot, "inlinePolicyNamesTouched", inline);
            ObjectNode heldInline = snapshot.putObject("inlinePoliciesHeld");
            for (String name : inline) {
                if (before.inlinePolicies().containsKey(name)) {
                    heldInline.put(name, before.inlinePolicies().get(name));
                }
            }
            Set<String> tagKeys = new TreeSet<>(before.tags().keySet());
            tagKeys.addAll(after.tagKeys());
            CfnRollback.putTagSnapshot(snapshot, tagKeys, before.tags());
            ObjectNode profile = snapshot.putObject("loginProfile");
            profile.put("created", after.loginProfile().created());
            profile.put("deleted", after.loginProfile().deleted());
            profile.put("passwordChanged", after.loginProfile().passwordChanged());
            if (after.loginProfile().previousResetRequired() != null) {
                profile.put("previousResetRequired", after.loginProfile().previousResetRequired());
            }
        }
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
    }

    private static Set<String> touched(Collection<String> tracked, Collection<String> wanted) {
        Set<String> names = new TreeSet<>(tracked);
        names.addAll(wanted);
        return names;
    }

    private static Set<String> held(Collection<String> names, Collection<String> original) {
        Set<String> held = new TreeSet<>(names);
        held.retainAll(original);
        return held;
    }

    private static void putNames(ObjectNode snapshot, String field, Collection<String> names) {
        names.stream().sorted().forEach(snapshot.putArray(field)::add);
    }

    private static Set<String> names(JsonNode snapshot, String field) {
        Set<String> names = new LinkedHashSet<>();
        snapshot.path(field).forEach(name -> names.add(JsonNodes.asText(name)));
        return names;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts the user back as the update found it, from the snapshot the update took: path, permissions boundary,
     * and the groups, managed policies, inline policies and tags under the names it touched. A user the update
     * created because the one it knew was gone is deleted again. Every step reads what the user holds now, so a
     * retry repeats only what is left, and the snapshot stays while a step fails. The console password the
     * update replaced or deleted cannot be put back, as the one before it is not kept: that is reported after
     * the rest is restored. A profile the update created is deleted, and a reset flag it changed is put back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        String userName = JsonNodes.asText(snapshot.path("userName"));
        IllegalStateException failure = new IllegalStateException(
                "Could not restore user " + userName + " to the state before the update");
        if (JsonNodes.asBoolean(snapshot.path("created"), false)) {
            deleteUser(userName);
        } else if (!restoreUser(resource, snapshot, userName, failure)) {
            throw CfnRollback.firstFailure(failure);
        }
        CfnTrackedSets.write(resource, GROUPS_ATTR, names(snapshot, "trackedGroups"));
        CfnTrackedSets.write(resource, MANAGED_ARNS_ATTR, names(snapshot, "trackedManagedArns"));
        CfnTrackedSets.write(resource, INLINE_NAMES_ATTR, names(snapshot, "trackedInlineNames"));
        resource.getAttributes().remove(SNAPSHOT);
        return true;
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
                            applyPermissionsBoundary(userName, boundary, userId);
                        }
                    });
            boolean addedBoundaryOff = boundary != null || current.getPermissionsBoundaryArn() == null
                    || CfnRollback.attemptIamCleanup(failure,
                            "remove the permissions boundary the update added to user " + userName,
                            () -> applyPermissionsBoundary(userName, null, userId));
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

    /** A policy the update rewrote comes off, so its old document can go back once the boundary is back. */
    private void takeOffInlinePolicy(String userName, String policyName) {
        if (iam.getUser(userName).getInlinePolicies().containsKey(policyName)) {
            iam.deleteUserPolicy(userName, policyName);
        }
    }

    private void applyPermissionsBoundary(String userName, String boundaryArn, String userId) {
        if (boundaryArn == null) {
            iam.deleteUserPermissionsBoundary(userName, userId);
        } else {
            iam.putUserPermissionsBoundary(userName, boundaryArn, userId);
        }
    }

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

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteUser(physicalId);
    }

    private void deleteUser(String physicalId) {
        IamUser user;
        try {
            user = iam.getUser(physicalId);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user already gone, treating as deleted: {0}", physicalId);
            return;
        }

        for (String policyArn : new ArrayList<>(user.getAttachedPolicyArns())) {
            CfnDeletes.safeDelete("attached policy " + policyArn + " on user", physicalId,
                    () -> iam.detachUserPolicy(physicalId, policyArn), "NoSuchEntity");
        }

        for (String policyName : new ArrayList<>(user.getInlinePolicies().keySet())) {
            CfnDeletes.safeDelete("inline policy " + policyName + " on user", physicalId,
                    () -> iam.deleteUserPolicy(physicalId, policyName), "NoSuchEntity");
        }

        for (String groupName : new ArrayList<>(user.getGroupNames())) {
            CfnDeletes.safeDelete("user " + physicalId + " membership in group " + groupName, physicalId,
                    () -> iam.removeUserFromGroup(groupName, physicalId), "NoSuchEntity");
        }

        try {
            for (AccessKey key : iam.listAccessKeys(physicalId)) {
                CfnDeletes.safeDelete("access key " + key.getAccessKeyId() + " on user", physicalId,
                        () -> iam.deleteAccessKey(physicalId, key.getAccessKeyId()), "NoSuchEntity");
            }
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user access keys already gone, treating as deleted: {0}", physicalId);
        }

        CfnDeletes.safeDelete("login profile on user", physicalId,
                () -> iam.deleteLoginProfile(physicalId), "NoSuchEntity");

        CfnDeletes.safeDelete("IAM user", physicalId,
                () -> iam.deleteUser(physicalId), "NoSuchEntity");
    }
}
