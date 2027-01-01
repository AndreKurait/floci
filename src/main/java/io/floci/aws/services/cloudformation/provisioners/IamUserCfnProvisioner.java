package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.IamService.StoredInlinePolicyChange;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.LoginProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for {@code AWS::IAM::User}, moved out of the
 * former CloudFormation monolith's switch.
 */
@ApplicationScoped
public class IamUserCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamUserCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String INLINE_NAMES_ATTR = IamRoleCfnProvisioner.INLINE_NAMES_ATTR;
    private static final String MANAGED_ARNS_ATTR = IamRoleCfnProvisioner.MANAGED_ARNS_ATTR;
    static final String GROUPS_ATTR = "__FlociGroups";
    /** Written for an image from before the stack went by the user's name, which updates only the user of this ID. */
    static final String USER_ID_ATTR = "__FlociUserId";
    private static final String SNAPSHOT_ATTR = CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR;

    private final CfnIam iamService;

    @Inject
    public IamUserCfnProvisioner(CfnIam iamService) {
        this.iamService = iamService;
    }

    /** {@code document} is what the change left, null when it removed the policy. */
    private record InlinePolicyUndo(String name, String document, InlinePolicyChange change) {}

    /**
     * The template's {@code LoginProfile}: the console password, whether the user must change it and, where the
     * template gives one, how long a sign-in session with it lasts at most.
     */
    private record LoginProfileSetting(String password, boolean passwordResetRequired, Integer signinLimit) {}

    /**
     * What an update did to the console password: made a profile, deleted the one the template dropped, or
     * wrote a new password at {@code passwordDate}, and the reset flag the profile had when the update changed it.
     * {@code signinLimitChanged} says that it changed the limit of the sign-in session, from
     * {@code previousSigninLimit}, null for none.
     */
    private record LoginProfileChange(boolean created, boolean deleted, String passwordDate,
                                      Boolean previousResetRequired, boolean signinLimitChanged,
                                      Integer previousSigninLimit) {
        static final LoginProfileChange NONE = new LoginProfileChange(false, false);

        LoginProfileChange(boolean created, boolean deleted) {
            this(created, deleted, null, null, false, null);
        }
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::IAM::User");
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> iamService.getUser(id.getFirst()) != null);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes("AWS::IAM::User", props, ctx.resolveOptional(props, "UserName"),
                r.getLogicalId(), 64, false, UnaryOperator.identity(), stub);
        if (change.replaces()) {
            ReplacementCleanup.replace(r, ctx, replacement -> settle(replacement, change.name(), props, ctx));
            r.getAttributes().remove(SNAPSHOT_ATTR);
        } else {
            settle(r, change.name(), props, ctx);
        }
    }

    /** Creates the user, or gives the one {@code r} already names what the template says. */
    private void settle(StackResource r, String resolvedUserName, JsonNode props, ProvisionContext ctx) {
        String path = ctx.resolveOptional(props, "Path");
        if (path == null) {
            path = "/";
        }
        final String resolvedPath = path;
        Map<String, String> found = new HashMap<>(r.getAttributes());

        List<String> managedPolicyArns = ctx.resolveStringList(props, "ManagedPolicyArns");
        List<String> groups = ctx.resolveStringList(props, "Groups");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String permissionsBoundary = ctx.resolveOptionalLimit(props, "PermissionsBoundary", "AWS::IAM::User");
        LoginProfileSetting loginProfile = resolveLoginProfile(props, ctx);
        boolean loginProfileDropped = loginProfile == null && ctx.reusesPriorEntity(resolvedUserName)
                && ctx.previouslyDeclared("LoginProfile");

        IamUser user;
        boolean createdUser = false;
        JsonNode adopted = null;
        // What the user had before this attempt changed anything. The attempt adds what it writes.
        ObjectNode snapshot;
        try {
            user = iamService.createUser(ctx.reusesPriorEntity(resolvedUserName), resolvedUserName, resolvedPath,
                    permissionsBoundary);
            createdUser = true;
            snapshot = snapshot(r, user);
            snapshot.put("created", true);
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        } catch (AwsException e) {
            if (!ctx.reusesPriorEntity(resolvedUserName) || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            // The stack acts on the user its physical name names, as AWS's handlers go by the schema's
            // primaryIdentifier (UserName); the schema gives a user no ID at all.
            adopted = MAPPER.valueToTree(iamService.getUser(resolvedUserName));
            snapshot = iamService.withUser(resolvedUserName, current -> {
                ObjectNode taken = snapshot(r, current);
                if (!ctx.leaves("AWS::IAM::User", props, "Path") && !resolvedPath.equals(current.getPath())) {
                    taken.withObject("/prior").put("path", current.getPath());
                    iamService.updateUser(resolvedUserName, resolvedPath);
                    taken.withObject("/changes").put("path", iamService.getUser(resolvedUserName).getPath());
                }
                return taken;
            });
            user = iamService.getUser(resolvedUserName);
        }

        // One a skipped rollback left describes the update before this one.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        r.setPhysicalId(resolvedUserName);
        r.getAttributes().put("Arn", user.getArn());
        r.getAttributes().put(USER_ID_ATTR, user.getUserId());

        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);
        Set<String> previousGroups = CfnTrackedSets.read(r, GROUPS_ATTR);

        Map<String, String> originalInlinePolicies = new HashMap<>(user.getInlinePolicies());
        // By the key IAM has each tag under: the value from before the write and the one written, null for none.
        Map<String, String> tagsBefore = new LinkedHashMap<>();
        Map<String, String> tagChanges = new LinkedHashMap<>();

        // Groups by name and managed policies by ARN, as the type names them.
        LinkedHashSet<String> groupsAddedByThisAttempt = new LinkedHashSet<>();
        LinkedHashSet<String> groupsRemovedByThisAttempt = new LinkedHashSet<>();
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashSet<String> attachedByThisAttempt = new LinkedHashSet<>();
        LinkedHashSet<String> detachedByThisAttempt = new LinkedHashSet<>();
        // How this attempt puts a policy it detached back, which can be one that may no longer be attached by hand.
        Map<String, Runnable> reattach = new HashMap<>();
        LinkedHashSet<String> inlineOfTheTemplate = new LinkedHashSet<>();
        List<InlinePolicyUndo> inlineChanges = new ArrayList<>();
        LoginProfileChange loginProfileChange = LoginProfileChange.NONE;

        JsonNode before = adopted;
        boolean existed = !createdUser;
        // What the update leaves as the template had it stays as the user has it, also where it was changed outside
        // the stack.
        Predicate<String> left = property -> existed && ctx.leaves("AWS::IAM::User", props, property);
        boolean leavesGroups = left.test("Groups");
        boolean leavesManaged = left.test("ManagedPolicyArns");
        boolean leavesInline = left.test("Policies");

        try {
            // createUser() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the user has one and the template dropped it.
            if (!createdUser && !left.test("PermissionsBoundary")) {
                changeBoundary(snapshot, resolvedUserName, permissionsBoundary);
            }

            List<String> groupsToLeave = previousGroups.stream().filter(group -> !groups.contains(group)).toList();
            for (String groupName : leavesGroups ? List.<String>of() : groups) {
                iamService.withUser(resolvedUserName, current -> {
                    if (!current.getGroupNames().contains(groupName)) {
                        if (ctx.takesFormerValues()) {
                            iamService.restoreUserInGroup(groupName, resolvedUserName);
                        } else {
                            iamService.addUserToGroup(groupName, resolvedUserName, groupsToLeave);
                        }
                        groupsAddedByThisAttempt.add(groupName);
                    }
                    return current;
                });
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iamService.canonicalPolicyArn(policyArn);
                iamService.withUser(resolvedUserName, current -> {
                    if (!leavesManaged && !current.getAttachedPolicyArns().contains(canonicalArn)) {
                        iamService.attachUserPolicy(resolvedUserName, canonicalArn);
                        attachedByThisAttempt.add(canonicalArn);
                    }
                    return current;
                });
                canonicalPolicyArns.add(canonicalArn);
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
                if (!leavesInline && originalInlinePolicies.containsKey(stale)
                        && !originalInlinePolicies.get(stale).equals(desiredInlinePolicies.get(stale))) {
                    inlineChanges.add(new InlinePolicyUndo(stale, null,
                            iamService.deleteUserPolicyWithRollback(resolvedUserName, stale)));
                }
            }
            // Release replaced documents before writing, including policies that retain their names.
            for (Map.Entry<String, String> policy : desiredInlinePolicies.entrySet()) {
                if (!leavesInline) {
                    inlineChanges.add(new InlinePolicyUndo(policy.getKey(), policy.getValue(),
                            iamService.putUserPolicyWithRollback(
                                    resolvedUserName, policy.getKey(), policy.getValue())));
                }
                inlineOfTheTemplate.add(policy.getKey());
            }
            for (String stale : previousManagedArns) {
                if (!leavesManaged && !canonicalPolicyArns.contains(stale)) {
                    iamService.withUser(resolvedUserName, current -> {
                        if (current.getAttachedPolicyArns().contains(stale)) {
                            reattach.put(stale, iamService.detachUserPolicyWithRollback(resolvedUserName, stale));
                            detachedByThisAttempt.add(stale);
                        }
                        return current;
                    });
                }
            }
            for (String stale : groupsToLeave) {
                if (!leavesGroups) {
                    iamService.withUser(resolvedUserName, current -> {
                        if (current.getGroupNames().contains(stale)) {
                            iamService.removeUserFromGroup(stale, resolvedUserName);
                            groupsRemovedByThisAttempt.add(stale);
                        }
                        return current;
                    });
                }
            }
            if (createdUser ? !tags.isEmpty() : !ctx.leavesTags(r)) {
                changeTags(resolvedUserName, tags, createdUser ? tags : ctx.givenTags(r, tags),
                        MovedTags.owned(r, ctx), tagsBefore, tagChanges);
                MovedTags.record(r, tags);
            }
            // Last, so the one write that can be refused for the password alone (the account's password
            // policy) leaves every earlier change to be rolled back by the handler below.
            // A user made again, as the one the stack knew is gone, has no password yet.
            if (!left.test("LoginProfile")) {
                loginProfileChange = applyLoginProfile(resolvedUserName, loginProfile, loginProfileDropped);
            }
        } catch (RuntimeException failure) {
            if (!createdUser && CfnRollback.leftAsFound(r, found, SNAPSHOT_ATTR,
                    () -> before.equals(MAPPER.valueToTree(iamService.getUser(resolvedUserName))))) {
                throw failure;
            }
            recordChanges(snapshot, inlineChanges, attachedByThisAttempt, detachedByThisAttempt,
                    groupsAddedByThisAttempt, groupsRemovedByThisAttempt, tagsBefore, tagChanges);
            ObjectNode written = snapshot;
            boolean cleanupSucceeded = CfnRollback.attemptIamCleanup(failure,
                    "undo the changes to user " + resolvedUserName, () -> undoUpdate(written, reattach, () -> null));
            if (createdUser) {
                cleanupSucceeded &= CfnRollback.attemptIamCleanup(failure, "delete user " + resolvedUserName,
                        () -> iamService.deleteUser(resolvedUserName));
                if (cleanupSucceeded) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            } else {
                // GetAtt Arn names the user at its path, which this attempt changed and the undo has put back.
                CfnRollback.attemptIamCleanup(failure, "read the ARN of user " + resolvedUserName,
                        () -> r.getAttributes().put("Arn", iamService.getUser(resolvedUserName).getArn()));
                if (!cleanupSucceeded) {
                    // What this attempt gave may be there still, for the next update to take off.
                    CfnTrackedSets.write(r, INLINE_NAMES_ATTR,
                            IamUpdateUndo.union(previousInlineNames, inlineOfTheTemplate));
                    CfnTrackedSets.write(r, MANAGED_ARNS_ATTR,
                            IamUpdateUndo.union(previousManagedArns, attachedByThisAttempt));
                    CfnTrackedSets.write(r, GROUPS_ATTR,
                            IamUpdateUndo.union(previousGroups, groupsAddedByThisAttempt));
                    r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
                    r.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                            "Could not restore user after failed update: " + failure.getMessage());
                }
            }
            throw failure;
        }

        CfnTrackedSets.write(r, INLINE_NAMES_ATTR,
                CfnTrackedSets.after(leavesInline, previousInlineNames, inlineOfTheTemplate));
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR,
                CfnTrackedSets.after(leavesManaged, previousManagedArns, canonicalPolicyArns));
        CfnTrackedSets.write(r, GROUPS_ATTR, CfnTrackedSets.after(leavesGroups, previousGroups, groups));
        if (ctx.isUpdate()) {
            recordChanges(snapshot, inlineChanges, attachedByThisAttempt, detachedByThisAttempt,
                    groupsAddedByThisAttempt, groupsRemovedByThisAttempt, tagsBefore, tagChanges);
            recordLoginProfile(snapshot, loginProfileChange);
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
    }

    /** Who {@code user} is and what its resource has before an update, for {@link #rollbackUpdate}. */
    private static ObjectNode snapshot(StackResource resource, IamUser user) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", user.getUserName());
        snapshot.putObject("prior");
        ObjectNode attributes = MAPPER.valueToTree(resource.getAttributes());
        attributes.remove(SNAPSHOT_ATTR);
        snapshot.set("attributes", attributes);
        return snapshot;
    }

    /** Sets another boundary, or none, and records it and the one it replaces in the same step. */
    private void changeBoundary(ObjectNode snapshot, String userName, String boundary) {
        iamService.withUser(userName, user -> {
            String before = user.getPermissionsBoundaryArn();
            if (Objects.equals(boundary, before)) {
                return user;
            }
            snapshot.withObject("/prior").put("boundary", before);
            // Read before the write, so that nothing is left to fail once the user is changed.
            String written = boundary == null ? null : iamService.canonicalPolicyArn(boundary);
            applyPermissionsBoundary(userName, boundary);
            snapshot.withObject("/changes").put("boundary", written);
            return user;
        });
    }

    /**
     * Gives the user those of the tags {@code desired} that the update gives, {@code given}, in place of those the
     * stack gave it, {@code owned}, and records what that replaces and writes after each call. A tag given outside the
     * stack stays.
     */
    private void changeTags(String userName, Map<String, String> desired, Map<String, String> given,
                            Set<String> owned, Map<String, String> before, Map<String, String> written) {
        iamService.withUser(userName, user -> {
            Map<String, String> live = new HashMap<>(user.getTags());
            Map<String, String> updates = new HashMap<>();
            given.forEach((key, value) -> {
                if (!value.equals(live.get(key))) {
                    updates.put(key, value);
                }
            });
            // IAM keeps one tag for keys that differ in case alone.
            List<String> removals = live.keySet().stream().filter(key -> owned.stream().anyMatch(key::equalsIgnoreCase)
                    && desired.keySet().stream().noneMatch(key::equalsIgnoreCase)).toList();
            if (!updates.isEmpty()) {
                iamService.tagUser(userName, updates);
                updates.forEach((key, value) -> {
                    String storedKey = IamService.storedTagKey(live, key).orElse(key);
                    before.put(storedKey, live.get(storedKey));
                    written.put(storedKey, value);
                });
            }
            if (!removals.isEmpty()) {
                iamService.untagUser(userName, removals);
                removals.forEach(key -> {
                    before.put(key, live.get(key));
                    written.put(key, null);
                });
            }
            return user;
        });
    }

    /**
     * Adds what the update wrote to its snapshot, so the rollback undoes only that and can tell it
     * from a later write. Groups are kept by name, as the type's {@code Groups} names them: the
     * rollback goes to the group the name names then.
     */
    private static void recordChanges(ObjectNode snapshot, List<InlinePolicyUndo> inline,
                                      Collection<String> attached, Collection<String> detached,
                                      Collection<String> groupsAdded, Collection<String> groupsRemoved,
                                      Map<String, String> tagsBefore, Map<String, String> tags) {
        ObjectNode prior = snapshot.withObject("/prior");
        ObjectNode changes = snapshot.withObject("/changes");
        changes.set("inline", MAPPER.valueToTree(storedInlineChanges(inline)));
        prior.set("managed", MAPPER.valueToTree(detached));
        changes.set("managed", MAPPER.valueToTree(IamUpdateUndo.union(attached, detached)));
        prior.set("groups", MAPPER.valueToTree(groupsRemoved));
        changes.set("groups", MAPPER.valueToTree(IamUpdateUndo.union(groupsAdded, groupsRemoved)));
        ObjectNode priorTags = prior.putObject("tags");
        tagsBefore.forEach(priorTags::put);
        ObjectNode tagChanges = changes.putObject("tags");
        tags.forEach(tagChanges::put);
    }

    /**
     * One change per inline policy, as an update can remove a policy before it writes it again. If someone
     * else wrote it in between, that document is the one to put back. A document can return as long as the
     * user has no more than before the first change. A write of the document the user already had changed nothing
     * and is left out, so a later edit of that policy is not the rollback's to judge.
     */
    private static Map<String, StoredInlinePolicyChange> storedInlineChanges(List<InlinePolicyUndo> changes) {
        // A write that would have changed nothing is not made with enforcement on, and measures nothing then.
        long previousSize = changes.stream().map(InlinePolicyUndo::change)
                .filter(CfnIam::written)
                .mapToLong(InlinePolicyChange::previousSize).findFirst().orElse(0);
        Map<String, StoredInlinePolicyChange> byName = new LinkedHashMap<>();
        for (InlinePolicyUndo undo : changes) {
            StoredInlinePolicyChange earlier = byName.get(undo.name());
            String replaced = undo.change().previousDocument();
            boolean continues = earlier != null && Objects.equals(earlier.after(), replaced);
            byName.put(undo.name(), new StoredInlinePolicyChange(continues ? earlier.before() : replaced,
                    undo.document(), previousSize, false));
        }
        byName.values().removeIf(change -> Objects.equals(change.before(), change.after()));
        return byName;
    }

    private void applyPermissionsBoundary(String userName, String boundaryArn) {
        if (boundaryArn == null) {
            iamService.deleteUserPermissionsBoundary(userName);
        } else {
            iamService.putUserPermissionsBoundary(userName, boundaryArn);
        }
    }

    private static void recordLoginProfile(ObjectNode snapshot, LoginProfileChange change) {
        ObjectNode profile = snapshot.putObject("loginProfile");
        profile.put("created", change.created());
        profile.put("deleted", change.deleted());
        profile.put("passwordChanged", change.passwordDate() != null);
        profile.put("passwordDate", change.passwordDate());
        if (change.previousResetRequired() != null) {
            profile.put("previousResetRequired", change.previousResetRequired());
        }
        if (change.signinLimitChanged()) {
            profile.put("previousSigninLimit", change.previousSigninLimit());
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
        Integer signinLimit = ctx.resolveOptionalInt(declared, "MaxSigninSessionDuration");
        if (signinLimit != null) {
            IamRequestShapes.checkMember("UpdateLoginProfile", "MaxSigninSessionDuration",
                    Integer.toString(signinLimit));
        }
        return new LoginProfileSetting(password, Boolean.TRUE.equals(resetRequired), signinLimit);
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
                    () -> iamService.deleteLoginProfile(userName), "NoSuchEntity");
            return new LoginProfileChange(false, existed);
        }
        LoginProfile current = currentLoginProfile(userName);
        if (current == null) {
            iamService.createLoginProfile(userName, setting.password(), setting.passwordResetRequired(),
                    setting.signinLimit());
            return new LoginProfileChange(true, false);
        }
        String password = setting.password().equals(current.getPassword()) ? null : setting.password();
        // Read before the update, which changes this very profile.
        boolean resetWasRequired = current.isPasswordResetRequired();
        Boolean resetRequired = setting.passwordResetRequired() == resetWasRequired
                ? null : setting.passwordResetRequired();
        Integer previousLimit = current.getMaxSigninSessionDuration();
        boolean limitChanges = !Objects.equals(setting.signinLimit(), previousLimit);
        if (password != null || resetRequired != null || limitChanges) {
            iamService.updateLoginProfile(userName, password, resetRequired,
                    limitChanges ? setting.signinLimit() : null, limitChanges && setting.signinLimit() == null);
        }
        return new LoginProfileChange(false, false,
                password == null ? null : passwordDate(currentLoginProfile(userName)),
                resetRequired == null ? null : resetWasRequired, limitChanges, previousLimit);
    }

    /** When the profile got its password, which tells it from one that was set since. Null for no profile. */
    private static String passwordDate(LoginProfile profile) {
        return profile == null ? null : String.valueOf(profile.getPasswordLastChanged());
    }

    /** The user's console password profile, or null when it has none. */
    private LoginProfile currentLoginProfile(String userName) {
        try {
            return iamService.getLoginProfile(userName);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    /**
     * Undoes what the update recorded that it did to the user, and gives the resource its attributes back. A
     * user the update created because the one it knew was gone is deleted again. Each step compares with what
     * the user has now, so a retry repeats only what is left, and the snapshot stays while a step fails. A
     * snapshot that does not say whose it is fails too, as the user would keep what the update gave it.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return rollBack(resource, () -> {
            throw new IllegalStateException("The console password of user " + resource.getPhysicalId()
                    + " cannot be restored: the previous template is not known");
        });
    }

    /** The record of the update says that there was another password, and not which. */
    @Override
    public boolean undoTakesPreviousProperties(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        return snapshot != null && replacedPassword(snapshot.path("loginProfile"));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource, JsonNode previousProperties, ProvisionContext ctx) {
        return rollBack(resource, previousLoginProfile(previousProperties, ctx));
    }

    /**
     * Resolved before the undo locks the user, as a dynamic reference calls another service. A failure is one of the
     * password alone, so it is thrown where that is written.
     */
    private static Supplier<LoginProfileSetting> previousLoginProfile(JsonNode properties, ProvisionContext ctx) {
        try {
            LoginProfileSetting previous = resolveLoginProfile(properties, ctx);
            return () -> previous;
        } catch (RuntimeException failure) {
            return () -> {
                throw failure;
            };
        }
    }

    private static boolean replacedPassword(JsonNode profile) {
        return JsonNodes.asBoolean(profile.path("deleted"), false)
                || JsonNodes.asBoolean(profile.path("passwordChanged"), false);
    }

    private boolean rollBack(StackResource resource, Supplier<LoginProfileSetting> previousLoginProfile) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode stored = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (stored == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        boolean created = JsonNodes.asBoolean(stored.path("created"), false);
        if (IamUserLegacyUndo.reads(stored)) {
            rollbackLegacyUpdate(resource, stored, created);
            return true;
        }
        String userName = recorded(resource, stored, "name");
        ObjectNode snapshot = (ObjectNode) stored;
        groupsByName(snapshot);
        if (created) {
            deleteCreatedUser(userName);
        } else {
            try {
                undoUpdate(snapshot, Map.of(), previousLoginProfile);
            } catch (RuntimeException failure) {
                // The undo notes which policies it took off, which a retry must not take for a later change.
                resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
                throw failure;
            }
        }
        resource.getAttributes().clear();
        snapshot.path("attributes").properties().forEach(attribute ->
                resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        if (!created) {
            // GetAtt Arn names the user at its path, which the update changed and the rollback has put back.
            resource.getAttributes().put("Arn", iamService.getUser(userName).getArn());
        }
        return true;
    }

    /** Undoes an update whose snapshot was stored in the form {@link IamUserLegacyUndo} reads. */
    private void rollbackLegacyUpdate(StackResource resource, JsonNode snapshot, boolean created) {
        String userName = recorded(resource, snapshot, "userName");
        if (created) {
            deleteCreatedUser(userName);
        } else {
            // One that was cut short would read as a user that had no path, and no boundary to put back.
            recorded(resource, snapshot, "path");
            new IamUserLegacyUndo(iamService).restore(resource, snapshot, userName);
        }
        CfnTrackedSets.write(resource, GROUPS_ATTR, IamUserLegacyUndo.names(snapshot, "trackedGroups"));
        CfnTrackedSets.write(resource, MANAGED_ARNS_ATTR, IamUserLegacyUndo.names(snapshot, "trackedManagedArns"));
        CfnTrackedSets.write(resource, INLINE_NAMES_ATTR, IamUserLegacyUndo.names(snapshot, "trackedInlineNames"));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private static String recorded(StackResource resource, JsonNode snapshot, String field) {
        String value = CfnRollback.snapshotText(snapshot, field);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Cannot roll back the update of user " + resource.getPhysicalId()
                    + ": its update snapshot has no " + field);
        }
        return value;
    }

    private void deleteCreatedUser(String userName) {
        try {
            iamService.withUser(userName, user -> {
                deleteUser(userName);
                return user;
            });
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user already gone, treating as deleted: {0}", userName);
        }
    }

    /**
     * Undoes an update that finished or failed halfway, under one lock, on the user of the name it changed.
     * {@code reattach} says how to put a policy back that this very attempt detached, {@code previousLoginProfile}
     * what the previous template declares, or fails where that is not known.
     */
    private void undoUpdate(ObjectNode snapshot, Map<String, Runnable> reattach,
                            Supplier<LoginProfileSetting> previousLoginProfile) {
        iamService.withUser(JsonNodes.asText(snapshot.path("name")), user -> {
            undoUpdate(snapshot, user, reattach, previousLoginProfile);
            return user;
        });
    }

    /**
     * Undoes the changes the update recorded. A step that fails does not stop the others of its stage, but each
     * stage waits for the one before it, so the user never holds a policy the update added under the boundary or
     * tags it had before the update:
     * <ol>
     * <li>What the update added comes off: its managed policies, groups, inline policies, a rewritten one
     * included, and tags.</li>
     * <li>The boundary the user had comes back, or the one the update set goes. After it the tags it had.</li>
     * <li>The groups and policies the update took away or rewrote return.</li>
     * </ol>
     * The path and the reset flag of a password that stayed do not wait. The console password of the previous template
     * returns last, to a user that has its boundary and tags again and nothing of the update.
     */
    private void undoUpdate(ObjectNode snapshot, IamUser user, Map<String, Runnable> reattach,
                            Supplier<LoginProfileSetting> previousLoginProfile) {
        String userName = user.getUserName();
        JsonNode profile = snapshot.path("loginProfile");
        IamUpdateUndo undo = new IamUpdateUndo("user", userName, snapshot.path("prior"),
                snapshot.path("changes"));
        restoreLoginProfile(undo, profile, userName);
        boolean grantsAsBefore = restoreGrants(undo, snapshot, user, reattach);
        undo.restoreValue("path", "path", user.getPath(), before -> iamService.updateUser(userName, before));
        if (grantsAsBefore && replacedPassword(profile)) {
            undo.attempt("restore the console password",
                    () -> restorePassword(profile, userName, previousLoginProfile.get()));
        }
        undo.throwFirstFailure();
    }

    /**
     * Writes the login profile of the previous template, as that one's update did. A password set since the update
     * stays. So does the update's where the previous template gives the same one, as the user had another then.
     */
    private void restorePassword(JsonNode profile, String userName, LoginProfileSetting before) {
        LoginProfile live = currentLoginProfile(userName);
        boolean changedSince = !Objects.equals(passwordDate(live), CfnRollback.snapshotText(profile, "passwordDate"));
        boolean asBefore = before != null && live != null && before.password().equals(live.getPassword());
        if (asBefore && changedSince) {
            return;
        }
        if (before == null || asBefore) {
            throw new IllegalStateException("The console password of user " + userName
                    + " cannot be restored: the previous template does not have it");
        }
        if (changedSince) {
            throw new AwsException("ConcurrentModification", "The console password of user " + userName
                    + " cannot be restored: it was changed after the update.", 409);
        }
        if (live == null) {
            iamService.createLoginProfile(userName, before.password(), before.passwordResetRequired(),
                    before.signinLimit());
        } else {
            Integer limit = live.getMaxSigninSessionDuration();
            boolean limitChanges = !Objects.equals(before.signinLimit(), limit);
            iamService.updateLoginProfile(userName, before.password(), before.passwordResetRequired(),
                    limitChanges ? before.signinLimit() : null, limitChanges && before.signinLimit() == null);
        }
    }

    /** @return whether nothing that the update added is left, and the user has its boundary and tags again */
    private boolean restoreGrants(IamUpdateUndo undo, ObjectNode snapshot, IamUser user,
                                  Map<String, Runnable> reattach) {
        String userName = user.getUserName();
        Set<String> liveArns = Set.copyOf(user.getAttachedPolicyArns());
        List<String> liveGroups = iamService.listGroupsForUser(userName).stream().map(IamGroup::getGroupName).toList();
        String liveBoundary = user.getPermissionsBoundaryArn();
        Map<String, String> liveTags = new HashMap<>(user.getTags());

        boolean removalsDone = undo.removeAdded("managed", liveArns,
                policyArn -> iamService.detachUserPolicy(userName, policyArn));
        removalsDone &= undo.removeAdded("groups", liveGroups,
                groupName -> iamService.removeUserFromGroup(groupName, userName));
        removalsDone &= takeOffInlinePolicies(undo, snapshot, userName);
        // A tag the update added is part of what it added: under ABAC a leftover one grants.
        removalsDone &= restoreTags(undo, snapshot, liveTags, false,
                added -> iamService.untagUser(userName, List.copyOf(added.keySet())));
        // The tags the user had come back before the groups and policies: none returns under those of the update.
        if (!removalsDone
                || !undo.restoreBoundary(liveBoundary, boundary -> restorePermissionsBoundary(userName, boundary))
                || !restoreTags(undo, snapshot, liveTags, true, replaced -> iamService.tagUser(userName, replaced))) {
            return false;
        }

        undo.addRemoved("groups", liveGroups, groupName -> iamService.restoreUserInGroup(groupName, userName));
        undo.addRemoved("managed", liveArns, policyArn -> reattach.getOrDefault(policyArn,
                () -> iamService.attachUserPolicy(userName, policyArn)).run());
        inlineChanges(snapshot).forEach((name, change) -> {
            if (change.before() != null) {
                undo.attempt("restore the inline policy " + name,
                        () -> iamService.undoInlinePolicyChange("User", userName, name, change));
            }
        });
        return true;
    }

    /**
     * Takes the inline policies the update wrote off the user. One it rewrote comes off too: the old document
     * returns with the rest, once the boundary is back, and a restore that fails leaves the policy off, not the
     * update's version. The snapshot then says that the policy is off, so a retry can tell that from a removal
     * by someone else.
     */
    private boolean takeOffInlinePolicies(IamUpdateUndo undo, ObjectNode snapshot, String userName) {
        Map<String, String> live = new HashMap<>(iamService.getUser(userName).getInlinePolicies());
        boolean removed = true;
        for (Map.Entry<String, StoredInlinePolicyChange> entry : inlineChanges(snapshot).entrySet()) {
            String name = entry.getKey();
            StoredInlinePolicyChange change = entry.getValue();
            if (change.after() == null) {
                continue;
            }
            removed &= undo.attempt("take " + name + " of the update off the inline policies", () -> {
                if (undo.needsRestore("inline policy " + name, change.before(), change.after(), live.get(name))) {
                    iamService.deleteUserPolicy(userName, name);
                    snapshot.withObject("/changes").withObject("/inline").set(name, MAPPER.valueToTree(
                            new StoredInlinePolicyChange(change.before(), null, change.previousSize(), false)));
                }
            });
        }
        return removed;
    }

    private static Map<String, StoredInlinePolicyChange> inlineChanges(JsonNode snapshot) {
        return MAPPER.convertValue(snapshot.path("changes").path("inline"),
                new TypeReference<LinkedHashMap<String, StoredInlinePolicyChange>>() {});
    }

    /**
     * Gives the groups of {@code snapshot} by name. One stored before holds each group by its ID, with the name it
     * had in {@code groupNames}: the rollback goes to the group of that name.
     */
    private static void groupsByName(ObjectNode snapshot) {
        JsonNode names = snapshot.remove("groupNames");
        if (names == null) {
            return;
        }
        for (String part : List.of("prior", "changes")) {
            JsonNode ids = snapshot.path(part).path("groups");
            if (ids.isArray()) {
                ArrayNode groups = snapshot.withObject("/" + part).putArray("groups");
                ids.forEach(id -> groups.add(CfnRollback.snapshotText(names, JsonNodes.asText(id))));
            }
        }
    }

    /**
     * Passes {@code restore} the tags the update wrote that still have to be undone: those the user {@code had}
     * before with the value they had, or those it had not, with a null value.
     */
    private boolean restoreTags(IamUpdateUndo undo, JsonNode snapshot, Map<String, String> live, boolean had,
                                Consumer<Map<String, String>> restore) {
        JsonNode prior = snapshot.path("prior").path("tags");
        JsonNode written = snapshot.path("changes").path("tags");
        Map<String, String> tags = new LinkedHashMap<>();
        boolean restored = true;
        for (String key : written.propertyNames()) {
            String before = CfnRollback.snapshotText(prior, key);
            if (had != (before != null)) {
                continue;
            }
            restored &= undo.attempt("restore the tag " + key, () -> {
                String value = IamService.storedTagKey(live, key).map(live::get).orElse(null);
                if (undo.needsRestore("tag " + key, before, CfnRollback.snapshotText(written, key), value)) {
                    tags.put(key, before);
                }
            });
        }
        if (!tags.isEmpty()) {
            restored &= undo.attempt("restore the tags", () -> restore.accept(tags));
        }
        return restored;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    private void restorePermissionsBoundary(String userName, String boundaryArn) {
        if (boundaryArn == null) {
            iamService.deleteUserPermissionsBoundary(userName);
        } else {
            iamService.restoreUserPermissionsBoundary(userName, boundaryArn);
        }
    }

    /** A profile the update created is deleted, and a reset flag or a sign-in limit it changed is put back. */
    private void restoreLoginProfile(IamUpdateUndo undo, JsonNode profile, String userName) {
        if (JsonNodes.asBoolean(profile.path("created"), false)) {
            undo.attempt("delete the login profile", () -> CfnDeletes.safeDelete("login profile on user", userName,
                    () -> iamService.deleteLoginProfile(userName), "NoSuchEntity"));
        }
        // A password that the update wrote keeps its own flag and limit until it goes.
        if (replacedPassword(profile)) {
            return;
        }
        if (profile.hasNonNull("previousResetRequired")) {
            boolean previous = JsonNodes.asBoolean(profile.path("previousResetRequired"), false);
            undo.attempt("restore the password reset flag",
                    () -> iamService.updateLoginProfile(userName, null, previous));
        }
        if (profile.has("previousSigninLimit")) {
            JsonNode previous = profile.path("previousSigninLimit");
            undo.attempt("restore the limit of the sign-in session", () -> iamService.updateLoginProfile(
                    userName, null, null, previous.isNull() ? null : (Integer) previous.intValue(), previous.isNull()));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteUser(physicalId);
    }

    private void deleteUser(String physicalId) {
        IamUser user;
        try {
            user = iamService.getUser(physicalId);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user already gone, treating as deleted: {0}", physicalId);
            return;
        }

        for (String policyArn : new ArrayList<>(user.getAttachedPolicyArns())) {
            CfnDeletes.safeDelete("attached policy " + policyArn + " on user", physicalId,
                    () -> iamService.detachUserPolicy(physicalId, policyArn), "NoSuchEntity");
        }

        for (String policyName : new ArrayList<>(user.getInlinePolicies().keySet())) {
            CfnDeletes.safeDelete("inline policy " + policyName + " on user", physicalId,
                    () -> iamService.deleteUserPolicy(physicalId, policyName), "NoSuchEntity");
        }

        for (String groupName : new ArrayList<>(user.getGroupNames())) {
            CfnDeletes.safeDelete("user " + physicalId + " membership in group " + groupName, physicalId,
                    () -> iamService.removeUserFromGroup(groupName, physicalId), "NoSuchEntity");
        }

        try {
            for (AccessKey key : iamService.listAccessKeys(physicalId)) {
                CfnDeletes.safeDelete("access key " + key.getAccessKeyId() + " on user", physicalId,
                        () -> iamService.deleteAccessKey(physicalId, key.getAccessKeyId()), "NoSuchEntity");
            }
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user access keys already gone, treating as deleted: {0}", physicalId);
        }

        CfnDeletes.safeDelete("login profile on user", physicalId,
                () -> iamService.deleteLoginProfile(physicalId), "NoSuchEntity");

        CfnDeletes.safeDelete("IAM user", physicalId,
                () -> iamService.deleteUser(physicalId), "NoSuchEntity");
    }
}
