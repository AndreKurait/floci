package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for {@code AWS::IAM::Role}, moved out of the
 * former CloudFormation monolith's switch. The other IAM types (User, AccessKey, Policy,
 * ManagedPolicy, InstanceProfile) still live there and share {@link CfnRollback} with this class.
 */
@ApplicationScoped
public class IamRoleCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamRoleCfnProvisioner.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DURATION_SNAPSHOT_ATTR = "__FlociRoleDurationSnapshot";

    /** Users have the names under the same attributes. */
    static final String INLINE_NAMES_ATTR = "__FlociInlinePolicyNames";
    static final String MANAGED_ARNS_ATTR = "__FlociManagedPolicyArns";
    private static final String TAG_KEYS_ATTR = "__FlociRoleTagKeys";

    private final CfnIam iam;

    @Inject
    public IamRoleCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::IAM::Role");
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> iam.getRole(id.getFirst()) != null);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes("AWS::IAM::Role", props, ctx.resolveOptional(props, "RoleName"),
                r.getLogicalId(), 64, false, UnaryOperator.identity(), stub);
        if (change.replaces()) {
            ReplacementCleanup.replace(r, ctx, replacement -> settle(replacement, change.name(), props, ctx));
        } else {
            settle(r, change.name(), props, ctx);
        }
    }

    /** Creates the role, or gives the one {@code r} already names what the template says. */
    private void settle(StackResource r, String resolvedRoleName, JsonNode props, ProvisionContext ctx) {
        String existingRoleName = r.getPhysicalId();
        Map<String, String> found = new HashMap<>(r.getAttributes());
        JsonNode assumeDocNode = props != null ? props.get("AssumeRolePolicyDocument") : null;
        String resolvedAssumeDoc = assumeDocNode != null ? ctx.engine().resolveJsonAttributeStrict(assumeDocNode) : null;
        String assumeDoc = resolvedAssumeDoc != null
                ? resolvedAssumeDoc
                : "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        String path = ctx.resolveOptional(props, "Path");
        if (path == null) {
            path = "/";
        }
        // What the update leaves as the template had it stays as the role has it, also where it was changed outside
        // the stack.
        Predicate<String> left = property -> ctx.leaves("AWS::IAM::Role", props, property);
        String description = ctx.resolveOptional(props, "Description");
        // An update that drops the description clears it. One the stack never declared stays.
        String updatedDescription = description == null
                && ctx.changes(r.getResourceType(), props).dropped().contains("Description") ? "" : description;
        Integer declaredDuration = ctx.resolveOptionalInt(props, "MaxSessionDuration");
        int maxSessionDuration = declaredDuration != null ? declaredDuration : 3600;
        MultivaluedMap<String, String> durationParams = new MultivaluedHashMap<>();
        durationParams.putSingle("RoleName", resolvedRoleName);
        durationParams.putSingle("MaxSessionDuration", Integer.toString(maxSessionDuration));
        Integer declaredSignin = ctx.resolveOptionalInt(props, "MaxSigninSessionDuration");
        if (declaredSignin != null) {
            durationParams.putSingle("MaxSigninSessionDuration", Integer.toString(declaredSignin));
        }
        IamRequestShapes.check("UpdateRole", durationParams);
        List<String> managedPolicyArns = ctx.resolveStringList(props, "ManagedPolicyArns");
        String templateBoundary = ctx.resolveOptionalLimit(props, "PermissionsBoundary", "AWS::IAM::Role");
        // A stack a delegation created caps every role it provisions, the guide limiting roles
        // "created or managed through temporary access". The cap is the customer's registration
        // rather than a choice of the template, so it wins over a boundary the template names, the
        // same way it wins over one a CreateRole call names.
        String permissionsBoundary = ctx.delegatedRoleBoundaryArn() != null
                ? ctx.delegatedRoleBoundaryArn() : templateBoundary;
        boolean leavesBoundary = ctx.delegatedRoleBoundaryArn() == null && left.test("PermissionsBoundary");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        checkTemplateTags(resolvedRoleName, tags);

        IamRole role;
        boolean createdRole = false;
        // The tag keys the previous deployment recorded as the stack's, set only on the adoption path, where the
        // update changes the tags.
        Set<String> ownedTagKeys = null;
        // The adopted role's values before this attempt, which tell what the attempt changes.
        String priorPermissionsBoundary = null;
        int priorMaxSessionDuration = 3600;
        // Null where the role has no console sign-in limit.
        Integer priorMaxSigninSessionDuration = null;
        JsonNode adopted = null;
        // The trust policy as the role holds it after this attempt changed it, principals bound to their IDs.
        String changedTrust = null;
        // What the role had before this attempt changed anything. The attempt adds what it writes.
        ObjectNode snapshot;
        try {
            role = iam.createRole(resolvedRoleName.equals(existingRoleName), resolvedRoleName, path, assumeDoc,
                    description, maxSessionDuration, declaredSignin, tags, permissionsBoundary);
            createdRole = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            // One a skipped rollback left describes a role that is gone.
            r.getAttributes().remove(DURATION_SNAPSHOT_ATTR);
            snapshot = takeSnapshot(r, role, Set.of());
        } catch (AwsException e) {
            boolean stackAlreadyOwnsRole = existingRoleName != null
                    && existingRoleName.equals(resolvedRoleName);
            if (!stackAlreadyOwnsRole || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            // Same-stack update/retry: both the physical name and immutable role ID must match.
            // A role deleted out of band and recreated under the same name belongs to its new owner.
            role = iam.getRole(resolvedRoleName);
            String existingRoleId = r.getAttributes().get("RoleId");
            if (existingRoleId == null || existingRoleId.isBlank()
                    || !existingRoleId.equals(role.getRoleId())) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                throw e;
            }
            // createRole() only runs on first create; adopting an existing role on update must
            // still apply this template's current AssumeRolePolicyDocument, or a changed trust
            // policy is silently dropped while the stack still reports UPDATE_COMPLETE.
            //
            // Deliberately not re-fetching the role afterward: everything read from `role` below
            // (Arn, RoleId, AttachedPolicyArns) is unaffected by a trust-policy update, and a
            // failing re-fetch here would escape before the failure-cleanup block below can
            // restore the trust policy, leaving the new document active despite a rolled-back
            // update.
            // Pass existingRoleId through so IamService re-verifies identity atomically with the
            // write, closing the gap between the check above and this call: a role deleted and
            // recreated under the same name in between would otherwise silently receive an update
            // meant for the role this stack actually owns.
            adopted = MAPPER.valueToTree(role);
            ownedTagKeys = ctx.leavesTags(r) ? null : Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            Set<String> touchedTagKeys = ownedTagKeys == null ? Set.of() : Ec2Tags.touched(ownedTagKeys, tags);
            // CloudFormation counts a resource whose rollback was skipped as updated, so this update goes back to
            // what it finds and not to what the skipped one replaced.
            String earlier = r.getAttributes().remove(DURATION_SNAPSHOT_ATTR);
            snapshot = takeSnapshot(r, role, touchedTagKeys);
            if (left.test("MaxSessionDuration") && left.test("MaxSigninSessionDuration")) {
                // The update leaves them, so its undo does too.
                snapshot.remove(List.of("duration", "signin"));
            }
            store(r, snapshot);
            priorPermissionsBoundary = role.getPermissionsBoundaryArn();
            priorMaxSessionDuration = role.getMaxSessionDuration();
            priorMaxSigninSessionDuration = role.getMaxSigninSessionDuration();
            String priorTrust = role.getAssumeRolePolicyDocument();
            String writtenTrust;
            try {
                writtenTrust = left.test("AssumeRolePolicyDocument") ? priorTrust
                        : iam.updateAssumeRolePolicy(resolvedRoleName, assumeDoc, existingRoleId);
            } catch (AwsException refused) {
                // The first write is refused before it changes the role, so what an earlier update left stays owed.
                if (earlier != null) {
                    r.getAttributes().put(DURATION_SNAPSHOT_ATTR, earlier);
                }
                throw refused;
            }
            if (!Objects.equals(writtenTrust, priorTrust)) {
                changedTrust = writtenTrust;
            }
        }

        r.setPhysicalId(resolvedRoleName);
        r.getAttributes().put("Arn", role.getArn());
        r.getAttributes().put("RoleId", role.getRoleId());

        // What the previous execution of this resource wrote, so an update can take out what the
        // template stopped declaring. Only these names are removed, which leaves inline policies and
        // attachments added out of band alone.
        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);

        JsonNode before = adopted;
        String roleId = role.getRoleId();
        Set<String> originalPolicyArns = new HashSet<>(role.getAttachedPolicyArns());
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashSet<String> attachedByThisAttempt = new LinkedHashSet<>();
        ObjectNode attachedPolicyIds = MAPPER.createObjectNode();
        // How this attempt puts a policy it detached back, which can be one that may no longer be attached by hand.
        Map<String, Runnable> detachedByThisAttempt = new LinkedHashMap<>();
        Map<String, String> originalInlinePolicies = new HashMap<>(role.getInlinePolicies());
        LinkedHashSet<String> inlineOfTheTemplate = new LinkedHashSet<>();
        // The documents this attempt changed, null for a policy it removed. One left as it was has nothing
        // to undo: its undo would take it away first, and may not be let put it back.
        Map<String, String> inlineChanges = new LinkedHashMap<>();
        Set<String> ownedTags = ownedTagKeys;
        boolean boundaryChangedByThisAttempt = false;
        String changedBoundary = null;
        boolean leavesManaged = !createdRole && left.test("ManagedPolicyArns");
        boolean leavesInline = !createdRole && left.test("Policies");
        try {
            if (!createdRole && updatedDescription != null && !left.test("Description")) {
                updateDescription(snapshot, resolvedRoleName, updatedDescription, roleId);
            }
            // The sign-in limit has no default to fall back to: a template that does not declare it
            // any more takes it off the role.
            int duration = left.test("MaxSessionDuration") ? priorMaxSessionDuration : maxSessionDuration;
            Integer signin = left.test("MaxSigninSessionDuration") ? priorMaxSigninSessionDuration : declaredSignin;
            if (!createdRole && (duration != priorMaxSessionDuration
                    || !Objects.equals(signin, priorMaxSigninSessionDuration))) {
                iam.updateRole(resolvedRoleName, null, duration, signin,
                        signin == null && priorMaxSigninSessionDuration != null, roleId);
            }
            // createRole() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the role has one and the template dropped it.
            // ID-verified like the trust-policy write, here and in the rollback restore.
            if (!createdRole && !leavesBoundary && !Objects.equals(permissionsBoundary, priorPermissionsBoundary)) {
                // Read before the write, so that nothing is left to fail once the role is changed.
                changedBoundary = permissionsBoundary == null ? null : iam.canonicalPolicyArn(permissionsBoundary);
                applyPermissionsBoundary(resolvedRoleName, permissionsBoundary, roleId);
                boundaryChangedByThisAttempt = true;
            }

            // Tags run inside the same protected block: on an update that adopts the role they are
            // driven to what the template declares, untagging only the keys the previous execution
            // recorded as the stack's, so a tag added outside the stack stays.
            if (ownedTags != null) {
                Map<String, String> given = createdRole ? tags : ctx.givenTags(r, tags);
                changeRole(resolvedRoleName, roleId, () -> reconcileTags(resolvedRoleName,
                        MovedTags.dropped(ownedTags, tags), given));
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iam.canonicalPolicyArn(policyArn);
                if (!leavesManaged) {
                    iam.withVerifiedRole(resolvedRoleName, roleId, current -> {
                        boolean alreadyAttached = current.getAttachedPolicyArns().contains(canonicalArn);
                        iam.attachRolePolicy(resolvedRoleName, canonicalArn);
                        if (!alreadyAttached && !originalPolicyArns.contains(canonicalArn)) {
                            attachedByThisAttempt.add(canonicalArn);
                            IamUpdateUndo.putPolicyIds(attachedPolicyIds, iam, List.of(canonicalArn), null);
                        }
                        return current;
                    });
                }
                canonicalPolicyArns.add(canonicalArn);
            }

            // Inline policies run inside the same protected block: a failure here used to leave
            // the created role, its managed attachments and any earlier inline writes behind,
            // because rollback only deletes resources that reached CREATE_COMPLETE.
            Map<String, String> desiredInlinePolicies = new LinkedHashMap<>();
            if (props != null && props.has("Policies")) {
                for (JsonNode policy : ctx.engine().resolvePropertyShape(props.get("Policies"))) {
                    String declaredName = ctx.resolveOptional(policy, "PolicyName");
                    if (declaredName == null || declaredName.isBlank()) {
                        // PolicyName is a required property of AWS::IAM::Role Policies. Generating
                        // one produced a fresh name on every execution, so an update accumulated
                        // copies of the same policy instead of replacing it.
                        throw new AwsException("ValidationError",
                                "An inline policy on role " + resolvedRoleName + " has no PolicyName.", 400);
                    }
                    final String policyName = declaredName;
                    JsonNode document = policy.get("PolicyDocument");
                    if (document == null || document.isNull()) {
                        // Skipping it and reporting CREATE_COMPLETE without the declared policy is
                        // the same class of bug as #1952 itself.
                        throw new AwsException("ValidationError",
                                "Inline policy '" + policyName + "' on role " + resolvedRoleName
                                + " has no PolicyDocument.", 400);
                    }
                    desiredInlinePolicies.put(policyName, ctx.engine().resolveJsonAttributeStrict(document));
                }
            }

            // Anything the previous execution wrote and this template no longer declares. Without
            // this the role keeps permissions the stack stopped declaring while the stack still
            // reports UPDATE_COMPLETE, which is the failure mode #1952 is about one level over.
            // A tracked policy that is already gone is skipped rather than deleted again. Both IAM
            // calls raise NoSuchEntity on an absent target, which would fail an update whose desired
            // end state, the policy not being on the role, already holds.
            for (String stale : previousInlineNames) {
                if (!leavesInline && !desiredInlinePolicies.containsKey(stale)
                        && originalInlinePolicies.containsKey(stale)) {
                    changeRole(resolvedRoleName, roleId, () -> iam.deleteRolePolicy(resolvedRoleName, stale));
                    inlineChanges.put(stale, null);
                }
            }
            // Free the quota held by renamed policies before writing their replacements.
            for (Map.Entry<String, String> policy : desiredInlinePolicies.entrySet()) {
                if (!leavesInline) {
                    changeRole(resolvedRoleName, roleId,
                            () -> iam.putRolePolicy(resolvedRoleName, policy.getKey(), policy.getValue()));
                }
                inlineOfTheTemplate.add(policy.getKey());
                if (!leavesInline && !policy.getValue().equals(originalInlinePolicies.get(policy.getKey()))) {
                    inlineChanges.put(policy.getKey(), policy.getValue());
                }
            }
            for (String stale : previousManagedArns) {
                if (!leavesManaged && !canonicalPolicyArns.contains(stale) && originalPolicyArns.contains(stale)) {
                    changeRole(resolvedRoleName, roleId, () -> detachedByThisAttempt.put(stale,
                            iam.detachRolePolicyWithRollback(resolvedRoleName, stale)));
                }
            }
        } catch (RuntimeException failure) {
            if (!createdRole && CfnRollback.leftAsFound(r, found, DURATION_SNAPSHOT_ATTR,
                    () -> before.equals(MAPPER.valueToTree(iam.getRole(resolvedRoleName))))) {
                throw failure;
            }
            // The sets are only written once an update succeeds, so a policy this attempt added that cannot
            // be taken off below would be missing from them, and an update after a skipped rollback would
            // leave it on the role. Record it with the previous names.
            if (!createdRole) {
                CfnTrackedSets.write(r, INLINE_NAMES_ATTR,
                        IamUpdateUndo.union(previousInlineNames, inlineOfTheTemplate));
                CfnTrackedSets.write(r, MANAGED_ARNS_ATTR,
                        IamUpdateUndo.union(previousManagedArns, canonicalPolicyArns));
            }
            recordChanges(snapshot, inlineChanges,
                    IamUpdateUndo.union(attachedByThisAttempt, detachedByThisAttempt.keySet()), attachedPolicyIds,
                    changedTrust, boundaryChangedByThisAttempt, changedBoundary);
            ObjectNode written = snapshot;
            boolean undone = CfnRollback.attemptIamCleanup(failure,
                    "undo the changes to role " + resolvedRoleName, () -> undoUpdate(written, detachedByThisAttempt));
            if (createdRole) {
                undone &= CfnRollback.attemptIamCleanup(failure, "delete role " + resolvedRoleName,
                        () -> iam.deleteRole(resolvedRoleName, roleId));
                if (undone) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            } else {
                if (undone) {
                    // Nothing is left for the stack rollback, which must not take a later edit for the update's.
                    snapshot.set("changes", MAPPER.createObjectNode());
                } else {
                    CfnHandlerWork.oweUndo(r);
                }
                store(r, snapshot);
            }
            throw failure;
        }

        if (!createdRole) {
            recordChanges(snapshot, inlineChanges,
                    IamUpdateUndo.union(attachedByThisAttempt, detachedByThisAttempt.keySet()), attachedPolicyIds,
                    changedTrust, boundaryChangedByThisAttempt, changedBoundary);
            store(r, snapshot);
        }

        // What the next execution compares its template against.
        CfnTrackedSets.write(r, INLINE_NAMES_ATTR,
                CfnTrackedSets.after(leavesInline, previousInlineNames, inlineOfTheTemplate));
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR,
                CfnTrackedSets.after(leavesManaged, previousManagedArns, canonicalPolicyArns));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** What {@code role} and its resource have before an update, for {@link #undoUpdate}. */
    private ObjectNode takeSnapshot(StackResource resource, IamRole role, Set<String> managedTagKeys) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", role.getRoleName());
        snapshot.put("id", role.getRoleId());
        snapshot.put("duration", role.getMaxSessionDuration());
        if (role.getMaxSigninSessionDuration() != null) {
            snapshot.put("signin", role.getMaxSigninSessionDuration());
        }
        snapshot.set("otherConfiguration", otherConfiguration(role));
        IamUpdateUndo.putPolicyIds(snapshot.putObject("policyIds"), iam, role.getAttachedPolicyArns(),
                role.getPermissionsBoundaryArn());
        CfnRollback.putTagSnapshot(snapshot, managedTagKeys, role.getTags());
        snapshot.set("attributes", MAPPER.valueToTree(resource.getAttributes()));
        return snapshot;
    }

    /** Runs a write to the role of this resource, refused when another role took its name since. */
    private void changeRole(String roleName, String roleId, Runnable write) {
        iam.withVerifiedRole(roleName, roleId, role -> {
            write.run();
            return role;
        });
    }

    /**
     * Adds what an update wrote to its snapshot, so the rollback undoes only that and can tell it
     * from a later write.
     */
    private void recordChanges(ObjectNode snapshot, Map<String, String> inline, Collection<String> changedArns,
                               ObjectNode attachedPolicyIds, String changedTrust, boolean boundaryChanged,
                               String boundary) {
        // Apart from the IDs from before the update, as it can attach the policy that was the boundary.
        snapshot.withObject("/attachedPolicyIds").setAll(attachedPolicyIds);
        ObjectNode changes = snapshot.withObject("/changes");
        ObjectNode inlineChanges = changes.withObject("/inline");
        inline.forEach((name, document) -> inlineChanges.put(name, document));
        changes.set("managed", MAPPER.valueToTree(new TreeSet<>(changedArns)));
        if (changedTrust != null) {
            changes.put("trust", changedTrust);
        }
        if (boundaryChanged) {
            changes.put("boundary", boundary);
        }
    }

    /**
     * Sets the description of the verified role and records in the update's snapshot what it wrote and what
     * it replaced.
     */
    private void updateDescription(ObjectNode snapshot, String roleName, String description, String roleId) {
        iam.withVerifiedRole(roleName, roleId, role -> {
            String prior = role.getDescription();
            if (description.equals(prior)) {
                return role;
            }
            iam.updateRole(roleName, description, 0, roleId);
            snapshot.put("description", prior);
            snapshot.withObject("/changes").put("description", description);
            return role;
        });
    }

    private void restoreDescription(String roleName, String prior, String written, String roleId) {
        iam.withVerifiedRole(roleName, roleId, role -> {
            if (IamUpdateUndo.needsRestore("role", roleName, "description", prior, written, role.getDescription())) {
                iam.restoreRoleDescription(roleName, prior, roleId);
            }
            return role;
        });
    }

    private static ObjectNode readSnapshot(StackResource resource) {
        try {
            return (ObjectNode) MAPPER.readTree(resource.getAttributes().get(DURATION_SNAPSHOT_ATTR));
        } catch (JacksonException | ClassCastException e) {
            throw new IllegalStateException("Invalid IAM role rollback snapshot", e);
        }
    }

    private static void store(StackResource resource, ObjectNode snapshot) {
        resource.getAttributes().put(DURATION_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Holds the template's tags to the constraints IAM's {@code TagRole} request shape declares, the
     * same reading a {@code TagRole} request gets: a key or value outside its pattern, or more tags
     * than the 50 the list allows, fails the resource before anything exists, the way
     * {@code CreateRole} fails the whole request when one tag is invalid. The per-role 50-tag quota
     * itself stays with {@code createRole} and {@code tagRole}, which count the tags the role
     * already carries.
     */
    private void checkTemplateTags(String roleName, Map<String, String> tags) {
        if (tags.isEmpty()) {
            return;
        }
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleName", roleName);
        int index = 1;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            String member = "Tags.member." + index;
            params.putSingle(member + ".Key", tag.getKey());
            params.putSingle(member + ".Value", tag.getValue());
            index++;
        }
        IamRequestShapes.check("TagRole", params);
    }

    /**
     * Drives a role's tags to {@code desired} through the role's own {@code UntagRole} and
     * {@code TagRole}: the one path an update and its rollback take. Only {@code managedKeys}
     * absent from {@code desired} are removed, so a tag added outside the stack stays.
     */
    private void reconcileTags(String roleName, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> iam.untagRole(roleName, dropped),
                added -> iam.tagRole(roleName, added));
    }

    private JsonNode otherConfiguration(IamRole role) {
        ObjectNode configuration = MAPPER.createObjectNode();
        configuration.put("trust", role.getAssumeRolePolicyDocument());
        configuration.put("boundary", role.getPermissionsBoundaryArn());
        configuration.set("inline", MAPPER.valueToTree(role.getInlinePolicies()));
        configuration.set("managed", MAPPER.valueToTree(new TreeSet<>(role.getAttachedPolicyArns())));
        return configuration;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (!retainsFailedUpdateState(resource)) {
            return false;
        }
        ObjectNode snapshot = readSnapshot(resource);
        boolean restored;
        try {
            restored = undoUpdate(snapshot, Map.of());
        } catch (RuntimeException failure) {
            // The undo notes which policies it took off, which a retry must not take for a later change.
            store(resource, snapshot);
            throw failure;
        }
        if (!restored) {
            return false;
        }
        resource.getAttributes().clear();
        snapshot.path("attributes").properties().forEach(attribute ->
                resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        return true;
    }

    /**
     * Undoes an update that finished or failed halfway, under one lock and only on the role it changed.
     * {@code reattach} says how to put a policy back that this very attempt detached. Returns whether nothing
     * the update may have changed is left.
     */
    private boolean undoUpdate(ObjectNode snapshot, Map<String, Runnable> reattach) {
        String roleName = JsonNodes.asText(snapshot.path("name"));
        String roleId = JsonNodes.asText(snapshot.path("id"));
        return iam.withVerifiedRole(roleName, roleId, role -> {
            IamUpdateUndo undo = new IamUpdateUndo(iam, "role", roleName, snapshot.path("otherConfiguration"),
                    snapshot.path("changes"), snapshot.path("policyIds"));
            // What decides who may assume the role and what it may do, its tags included, comes back before
            // its session limits.
            restoreConfiguration(undo, snapshot, role, reattach);
            undo.attempt("restore the session settings", () -> restoreSessionSettings(snapshot, roleName, roleId));
            undo.attempt("restore the description", () -> restoreDescription(snapshot, role));
            undo.throwFirstFailure();
            // A snapshot without the update's changes cannot tell them from a later edit, so any
            // difference that is left may be a change the rollback did not undo.
            return snapshot.has("changes")
                    || snapshot.path("otherConfiguration").equals(otherConfiguration(iam.getRole(roleName)));
        });
    }

    /**
     * Undoes what the update recorded that it wrote to the role besides its session limits: the trust
     * policy, the permissions boundary, the tags, the inline policies and the attached managed
     * policies. Each is compared with the role as it is now, and a failed one does not stop the others
     * in its stage, so a retry repeats only what is left. One that somebody else changed after the
     * update is not overwritten and counts as failed ({@link IamUpdateUndo#needsRestore}), and what the update did
     * not change is left alone.
     *
     * <p>Three stages, each only if the one before it worked, so the role never holds a policy the
     * update added under the trust policy, boundary or tags it had before the update. What the update
     * added comes off first: the inline policies it wrote or rewrote, the managed policies it attached
     * and the tags it added. Then the role's own configuration comes back one step after the other, so
     * it never ends in a mix of the update's and its own: a boundary the role had, then its trust
     * policy, then a boundary the update added goes. Only then the tags the role had return, and after
     * them the policies the update took away or rewrote.
     */
    private void restoreConfiguration(IamUpdateUndo undo, ObjectNode snapshot, IamRole role,
                                      Map<String, Runnable> reattach) {
        String roleName = role.getRoleName();
        String roleId = role.getRoleId();
        Set<String> liveArns = Set.copyOf(role.getAttachedPolicyArns());

        boolean removalsDone = takeOffInlinePolicies(undo, snapshot, role);
        removalsDone &= undo.removeAdded("managed", liveArns, policyArn -> {
            undo.requireSamePolicy(snapshot.path("attachedPolicyIds"), policyArn, "detach it from");
            iam.detachRolePolicy(roleName, policyArn);
        });
        // A tag the update added is part of what it added: under ABAC a leftover one grants.
        removalsDone &= undo.attempt("take the tags of the update off the tags",
                () -> CfnRollback.untagDropped(CfnRollback.snapshotTagKeys(snapshot),
                        CfnRollback.snapshotTags(snapshot), keys -> iam.untagRole(roleName, keys)));
        if (!removalsDone) {
            return;
        }

        boolean hadBoundary = CfnRollback.snapshotText(snapshot.path("otherConfiguration"), "boundary") != null;
        String liveBoundary = role.getPermissionsBoundaryArn();
        BooleanSupplier restoreBoundary = () -> undo.restoreBoundary(liveBoundary, snapshot.path("policyIds"),
                boundary -> restorePermissionsBoundary(roleName, boundary, roleId));
        String liveTrust = role.getAssumeRolePolicyDocument();
        // The tags the role had come back before the policies: a policy never returns under the tags of the update.
        boolean capBack = (!hadBoundary || restoreBoundary.getAsBoolean())
                && undo.restoreValue("trust", "trust policy", liveTrust,
                        trust -> iam.restoreAssumeRolePolicy(roleName, trust, roleId))
                && (hadBoundary || restoreBoundary.getAsBoolean())
                && undo.attempt("restore the tags", () -> CfnRollback.tagDesired(CfnRollback.snapshotTags(snapshot),
                        tags -> iam.tagRole(roleName, tags)));
        if (!capBack) {
            return;
        }

        putBackInlinePolicies(undo, snapshot, roleName);
        undo.addRemoved("managed", liveArns, policyArn -> reattach.getOrDefault(policyArn, () -> {
            undo.requireSamePolicy(policyArn, "restore it on");
            iam.attachRolePolicy(roleName, policyArn);
        }).run());
    }

    /** The description the update replaced comes back, and one it added goes; an older snapshot may not name it. */
    private void restoreDescription(JsonNode snapshot, IamRole role) {
        if (!snapshot.has("description")) {
            return;
        }
        JsonNode changes = snapshot.path("changes");
        // A snapshot stored before what the update wrote was recorded cannot tell a later description from it.
        String written = changes.has("description") ? CfnRollback.snapshotText(changes, "description")
                : role.getDescription();
        restoreDescription(role.getRoleName(), CfnRollback.snapshotText(snapshot, "description"), written,
                role.getRoleId());
    }

    /** The session limits the role had come back, and a sign-in limit the update gave it goes. */
    private void restoreSessionSettings(JsonNode snapshot, String roleName, String roleId) {
        if (!snapshot.has("duration")) {
            return;
        }
        IamRole current = iam.getRole(roleName);
        // The sign-in limit the role had comes back, and one the update gave a role without goes.
        Integer signin = snapshot.has("signin") ? JsonNodes.asInt(snapshot.path("signin"), 0) : null;
        iam.updateRole(roleName, null, JsonNodes.asInt(snapshot.path("duration"), 0), signin,
                signin == null && current.getMaxSigninSessionDuration() != null, roleId);
    }

    /**
     * What the update wrote goes first, so the role stays within its quota while the old ones return.
     * A policy the update added goes, and so does one it rewrote: the old document returns with the
     * other old policies once the trust policy and boundary are back, and a rewrite whose restore
     * fails leaves the policy off, not the update's version. Each removal is recorded as a change of
     * the update, so a retry knows that the policy it finds missing is not one somebody else took off.
     */
    private boolean takeOffInlinePolicies(IamUpdateUndo undo, ObjectNode snapshot, IamRole role) {
        if (!(snapshot.path("changes").path("inline") instanceof ObjectNode changes)) {
            return true;
        }
        String roleName = role.getRoleName();
        JsonNode prior = snapshot.path("otherConfiguration").path("inline");
        Map<String, String> live = new HashMap<>(role.getInlinePolicies());
        boolean removed = true;
        for (String name : List.copyOf(changes.propertyNames())) {
            removed &= undo.attempt("take " + name + " of the update off the inline policies", () -> {
                if (undo.needsRestore("inline policy " + name, CfnRollback.snapshotText(prior, name),
                        CfnRollback.snapshotText(changes, name), live.get(name)) && live.get(name) != null) {
                    iam.deleteRolePolicy(roleName, name);
                    changes.putNull(name);
                }
            });
        }
        return removed;
    }

    /** The first stage left each changed policy as it was before the update or off the role: those come back. */
    private void putBackInlinePolicies(IamUpdateUndo undo, JsonNode snapshot, String roleName) {
        JsonNode prior = snapshot.path("otherConfiguration").path("inline");
        Map<String, String> live = iam.getRole(roleName).getInlinePolicies();
        for (String name : snapshot.path("changes").path("inline").propertyNames()) {
            String document = CfnRollback.snapshotText(prior, name);
            if (document != null && !live.containsKey(name)) {
                undo.attempt("restore the inline policy " + name,
                        () -> iam.restoreRolePolicy(roleName, name, document));
            }
        }
    }

    private void applyPermissionsBoundary(String roleName, String boundaryArn, String roleId) {
        if (boundaryArn == null) {
            iam.deleteRolePermissionsBoundary(roleName, roleId);
        } else {
            iam.putRolePermissionsBoundary(roleName, boundaryArn, roleId);
        }
    }

    private void restorePermissionsBoundary(String roleName, String boundaryArn, String roleId) {
        if (boundaryArn == null) {
            iam.deleteRolePermissionsBoundary(roleName, roleId);
        } else {
            iam.restoreRolePermissionsBoundary(roleName, boundaryArn, roleId);
        }
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(DURATION_SNAPSHOT_ATTR);
    }

    /** Not where the snapshot is that of an update that succeeded and whose rollback was skipped. */
    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus()) && retainsFailedUpdateState(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(DURATION_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(DURATION_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Deletes the role this resource created. Another one that took its name since is left alone, and the
     * resource counts as deleted, as its own role is gone. A resource stored without a role ID goes by name,
     * and so does every Cloud Control delete, which has no logical ID: DeleteResource must not report
     * success while the role it names is still there.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String roleId = resource.getLogicalId() == null ? null : resource.getAttributes().get("RoleId");
        deleteRole(resource.getPhysicalId(), roleId == null || roleId.isBlank() ? null : roleId);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteRole(physicalId, null);
    }

    private void deleteRole(String roleName, String expectedRoleId) {
        try {
            iam.getRole(roleName);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM role already gone, treating as deleted: {0}", roleName);
            return;
        }
        // EntityAlreadyExists is how IamService refuses a role with another ID.
        CfnDeletes.safeDelete("IAM role", roleName,
                () -> iam.withVerifiedRole(roleName, expectedRoleId, role -> {
                    clearAndDelete(role, expectedRoleId);
                    return role;
                }), "EntityAlreadyExists");
    }

    private void clearAndDelete(IamRole role, String expectedRoleId) {
        String roleName = role.getRoleName();
        // Asked before anything is cleared: the delete can be refused for an instance profile
        // this stack does not own, and nothing takes a role out of one on the caller's behalf, so
        // detaching first would leave a role that is still there and no longer has its policies.
        iam.requireNotHeldByAnInstanceProfile(roleName);
        for (String policyArn : new ArrayList<>(role.getAttachedPolicyArns())) {
            iam.detachRolePolicy(roleName, policyArn);
        }
        for (String policyName : new ArrayList<>(role.getInlinePolicies().keySet())) {
            iam.deleteRolePolicy(roleName, policyName);
        }
        iam.deleteRole(roleName, expectedRoleId);
    }
}
