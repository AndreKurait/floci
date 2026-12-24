package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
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
 * CloudFormation provisioning for {@code AWS::IAM::Role}, moved out of the
 * former CloudFormation monolith's switch. The other IAM types (User, AccessKey, Policy,
 * ManagedPolicy, InstanceProfile) still live there and share {@link CfnRollback} with this class.
 */
@ApplicationScoped
public class IamRoleCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamRoleCfnProvisioner.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DURATION_SNAPSHOT_ATTR = "__FlociRoleDurationSnapshot";

    private static final String INLINE_NAMES_ATTR = "__FlociInlinePolicyNames";
    private static final String MANAGED_ARNS_ATTR = "__FlociManagedPolicyArns";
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
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String existingRoleName = r.getPhysicalId();
        String roleName = ctx.resolveOptional(props, "RoleName");
        if (roleName == null || roleName.isBlank()) {
            roleName = existingRoleName != null && !existingRoleName.isBlank()
                    ? existingRoleName
                    : ctx.generatePhysicalName(r.getLogicalId(), 64, false);
        }
        final String resolvedRoleName = roleName;
        if (existingRoleName != null && !existingRoleName.equals(resolvedRoleName)) {
            throw new AwsException("ValidationError",
                    "Updating RoleName requires resource replacement, which is not supported.", 400);
        }
        JsonNode assumeDocNode = props != null ? props.get("AssumeRolePolicyDocument") : null;
        String resolvedAssumeDoc = assumeDocNode != null ? ctx.engine().resolveJsonAttributeStrict(assumeDocNode) : null;
        String assumeDoc = resolvedAssumeDoc != null
                ? resolvedAssumeDoc
                : "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        String path = ctx.resolveOptional(props, "Path");
        if (path == null) {
            path = "/";
        }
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
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        checkTemplateTags(resolvedRoleName, tags);

        IamRole role;
        boolean createdRole = false;
        // Set only on the adoption path, to the tag state as it was before this attempt touched it:
        // the keys the previous deployment recorded as the stack's, and the values the role held for
        // them. Lets a later failure put them back, and drives the update to the template's tags.
        Set<String> ownedTagKeys = null;
        Map<String, String> priorRoleTags = null;
        // Set only on the adoption path, to the role's trust policy (and verified RoleId) as they
        // were before this attempt touched them. Lets a later failure (e.g. bad ManagedPolicyArns)
        // restore the trust policy below, so a rolled-back update doesn't leave it changed despite
        // UPDATE_ROLLBACK_COMPLETE - and restore it onto the *same verified role*, not onto a
        // replacement that took the name in the meantime.
        String priorAssumeRolePolicyDocument = null;
        String priorAssumeRoleId = null;
        // The adopted role's boundary before this attempt, restored on failure like the trust policy.
        String priorPermissionsBoundary = null;
        int priorMaxSessionDuration = 3600;
        // The adopted role's console sign-in limit before this attempt, null where it had none.
        Integer priorMaxSigninSessionDuration = null;
        // The trust policy as the role holds it after this attempt wrote it, principals bound to their IDs.
        String writtenAssumeRolePolicyDocument = null;
        try {
            role = iam.createRole(resolvedRoleName.equals(existingRoleName), resolvedRoleName, path, assumeDoc,
                    description, maxSessionDuration, declaredSignin, tags, permissionsBoundary);
            createdRole = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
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
            ownedTagKeys = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            priorRoleTags = new LinkedHashMap<>(role.getTags());
            snapshotDuration(r, role, Ec2Tags.touched(ownedTagKeys, tags), priorRoleTags);
            priorAssumeRolePolicyDocument = role.getAssumeRolePolicyDocument();
            priorAssumeRoleId = existingRoleId;
            priorPermissionsBoundary = role.getPermissionsBoundaryArn();
            priorMaxSessionDuration = role.getMaxSessionDuration();
            priorMaxSigninSessionDuration = role.getMaxSigninSessionDuration();
            writtenAssumeRolePolicyDocument = iam.updateAssumeRolePolicy(resolvedRoleName, assumeDoc, existingRoleId);
        }

        r.setPhysicalId(resolvedRoleName);
        r.getAttributes().put("Arn", role.getArn());
        r.getAttributes().put("RoleId", role.getRoleId());

        // What the previous execution of this resource wrote, so an update can take out what the
        // template stopped declaring. Only these names are removed, which leaves inline policies and
        // attachments added out of band alone.
        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);

        Set<String> originalPolicyArns = new HashSet<>(role.getAttachedPolicyArns());
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashSet<String> attachedByThisAttempt = new LinkedHashSet<>();
        Map<String, Runnable> detachedByThisAttempt = new LinkedHashMap<>();
        // What the inline policies looked like before this attempt, so a partial write can be put
        // back. On an update that adopts an existing role these are the values to restore; for a
        // name this attempt introduced there is no prior value and the policy is removed instead.
        Map<String, String> originalInlinePolicies = new HashMap<>(role.getInlinePolicies());
        LinkedHashSet<String> inlineWrittenByThisAttempt = new LinkedHashSet<>();
        // The documents this attempt changed, null for a policy it removed. One left as it was has nothing
        // to undo: its undo would take it away first, and may not be let put it back.
        Map<String, String> inlineChanges = new LinkedHashMap<>();
        final String documentToRestore = priorAssumeRolePolicyDocument;
        final String changedTrust = Objects.equals(writtenAssumeRolePolicyDocument, documentToRestore)
                ? null : writtenAssumeRolePolicyDocument;
        final String roleIdToRestore = priorAssumeRoleId;
        final String boundaryToRestore = priorPermissionsBoundary;
        final int durationToRestore = priorMaxSessionDuration;
        final Integer signinToRestore = priorMaxSigninSessionDuration;
        Set<String> ownedTags = ownedTagKeys;
        Map<String, String> tagsToRestore = ownedTags == null
                ? null : CfnRollback.valuesOf(priorRoleTags, Ec2Tags.touched(ownedTags, tags));
        boolean boundaryChangedByThisAttempt = false;
        boolean limitsChangedByThisAttempt = false;
        String descriptionToRestore = null;
        try {
            if (!createdRole && updatedDescription != null) {
                descriptionToRestore = updateDescription(r, resolvedRoleName, updatedDescription, roleIdToRestore);
            }
            // The sign-in limit has no default to fall back to: a template that does not declare one
            // takes it off the role, also one set outside the stack.
            if (!createdRole && (maxSessionDuration != durationToRestore
                    || !Objects.equals(declaredSignin, signinToRestore))) {
                iam.updateRole(resolvedRoleName, null, maxSessionDuration, declaredSignin,
                        declaredSignin == null && signinToRestore != null, roleIdToRestore);
                limitsChangedByThisAttempt = true;
            }
            // createRole() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the role has one and the template dropped it.
            // ID-verified like the trust-policy write, here and in the rollback restore.
            if (!createdRole && !Objects.equals(permissionsBoundary, boundaryToRestore)) {
                applyPermissionsBoundary(resolvedRoleName, permissionsBoundary, roleIdToRestore);
                boundaryChangedByThisAttempt = true;
            }

            // Tags run inside the same protected block: on an update that adopts the role they are
            // driven to what the template declares, untagging only the keys the previous execution
            // recorded as the stack's, so a tag added outside the stack stays.
            if (ownedTags != null) {
                reconcileTags(resolvedRoleName, ownedTags, tags);
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iam.canonicalPolicyArn(policyArn);
                iam.attachRolePolicy(resolvedRoleName, canonicalArn);
                canonicalPolicyArns.add(canonicalArn);
                if (!originalPolicyArns.contains(canonicalArn)) {
                    attachedByThisAttempt.add(canonicalArn);
                }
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
                if (!desiredInlinePolicies.containsKey(stale)
                        && originalInlinePolicies.containsKey(stale)) {
                    iam.deleteRolePolicy(resolvedRoleName, stale);
                    inlineChanges.put(stale, null);
                }
            }
            // Free the quota held by renamed policies before writing their replacements.
            for (Map.Entry<String, String> policy : desiredInlinePolicies.entrySet()) {
                iam.putRolePolicy(resolvedRoleName, policy.getKey(), policy.getValue());
                inlineWrittenByThisAttempt.add(policy.getKey());
                if (!policy.getValue().equals(originalInlinePolicies.get(policy.getKey()))) {
                    inlineChanges.put(policy.getKey(), policy.getValue());
                }
            }
            for (String stale : previousManagedArns) {
                if (!canonicalPolicyArns.contains(stale) && originalPolicyArns.contains(stale)) {
                    detachedByThisAttempt.put(stale,
                            iam.detachRolePolicyWithRollback(resolvedRoleName, stale));
                }
            }
        } catch (RuntimeException failure) {
            // The sets are only written once an update succeeds, so a policy this attempt added that cannot
            // be taken off below would be missing from them, and an update after a skipped rollback would
            // leave it on the role. Record it with the previous names.
            if (!createdRole) {
                CfnTrackedSets.write(r, INLINE_NAMES_ATTR, union(previousInlineNames, inlineWrittenByThisAttempt));
                CfnTrackedSets.write(r, MANAGED_ARNS_ATTR, union(previousManagedArns, canonicalPolicyArns));
            }
            // A failed update is taken apart in three stages, each only if the one before it worked.
            // What the update added comes off first, its tags included. Then what the role had before
            // decides who may assume it and what caps it, one step after the other: a boundary it held,
            // then its trust policy, then a boundary the update added goes. Only then do the old tags and
            // policies go back. The role never holds a policy the update added under the trust policy
            // or boundary it had before the update. If a removal or a step fails, what is left of the
            // update stays in place and nothing later is put back; where the update changed a held
            // boundary and the trust write fails, the old boundary, which only caps the role further,
            // then stands next to the update's trust policy. The trust policy is ID-verified, same as
            // the primary write above:
            // if the role was deleted and recreated under this name in between, this must not write
            // the restored document onto the replacement.
            boolean removalsDone = true;
            List<String> inlineRollback = new ArrayList<>(inlineChanges.keySet());
            inlineRollback.removeIf(policyName -> inlineChanges.get(policyName) == null);
            Collections.reverse(inlineRollback);
            for (String policyName : inlineRollback) {
                if (!CfnRollback.attemptIamCleanup(failure,
                        "remove inline policy " + policyName + " on role " + resolvedRoleName,
                        () -> iam.deleteRolePolicy(resolvedRoleName, policyName))) {
                    removalsDone = false;
                } else {
                    // Until the restore below succeeds, this attempt has left the role without it.
                    inlineChanges.put(policyName, null);
                }
            }
            List<String> rollbackArns = new ArrayList<>(attachedByThisAttempt);
            Collections.reverse(rollbackArns);
            for (String policyArn : rollbackArns) {
                String cleanupDescription = "detach policy " + policyArn + " from role " + resolvedRoleName;
                if (!CfnRollback.attemptIamCleanup(failure, cleanupDescription,
                        () -> iam.detachRolePolicy(resolvedRoleName, policyArn))) {
                    removalsDone = false;
                }
            }
            // The tags the update added are part of what it added: under ABAC a leftover one grants.
            if (ownedTags != null && !CfnRollback.attemptIamCleanup(failure,
                    "take the tags the update added off role " + resolvedRoleName,
                    () -> CfnRollback.untagDropped(Ec2Tags.touched(ownedTags, tags), tagsToRestore,
                            dropped -> iam.untagRole(resolvedRoleName, dropped)))) {
                removalsDone = false;
            }

            boolean boundaryBack = false;
            boolean trustBack = false;
            boolean capBack = false;
            if (removalsDone) {
                boundaryBack = !boundaryChangedByThisAttempt || boundaryToRestore == null
                        || CfnRollback.attemptIamCleanup(failure,
                                "restore prior permissions boundary on role " + resolvedRoleName,
                                () -> applyPermissionsBoundary(resolvedRoleName, boundaryToRestore, roleIdToRestore));
                trustBack = boundaryBack && (documentToRestore == null || CfnRollback.attemptIamCleanup(
                        failure, "restore prior trust policy on role " + resolvedRoleName,
                        () -> iam.restoreAssumeRolePolicy(resolvedRoleName, documentToRestore, roleIdToRestore)));
                capBack = trustBack && (!boundaryChangedByThisAttempt || boundaryToRestore != null
                        || CfnRollback.attemptIamCleanup(failure,
                                "remove the permissions boundary the update added to role " + resolvedRoleName,
                                () -> applyPermissionsBoundary(resolvedRoleName, null, roleIdToRestore)));
            }
            boolean cleanupSucceeded = removalsDone && capBack;

            // The tags the role had come back with the policies, and before them: a policy never returns
            // under the tags of the update.
            boolean tagsBack = capBack;
            if (capBack && ownedTags != null) {
                tagsBack = CfnRollback.attemptIamCleanup(failure,
                        "restore prior tags on role " + resolvedRoleName,
                        () -> CfnRollback.tagDesired(tagsToRestore, added -> iam.tagRole(resolvedRoleName, added)));
                if (!tagsBack) {
                    cleanupSucceeded = false;
                }
            }
            if (tagsBack) {
                for (Map.Entry<String, Runnable> detached : detachedByThisAttempt.entrySet()) {
                    String policyArn = detached.getKey();
                    if (!CfnRollback.attemptIamCleanup(failure,
                            "reattach policy " + policyArn + " to role " + resolvedRoleName,
                            detached.getValue())) {
                        cleanupSucceeded = false;
                    }
                }
                for (String policyName : List.copyOf(inlineChanges.keySet())) {
                    String prior = originalInlinePolicies.get(policyName);
                    if (prior == null) {
                        continue;
                    }
                    if (CfnRollback.attemptIamCleanup(failure,
                            "restore inline policy " + policyName + " on role " + resolvedRoleName,
                            () -> iam.restoreRolePolicy(resolvedRoleName, policyName, prior))) {
                        inlineChanges.remove(policyName);
                    } else {
                        cleanupSucceeded = false;
                    }
                }
            } else {
                LOG.warnv("Not putting policies back on role {0}: what the update added was not all taken off, "
                        + "or its trust policy, permissions boundary or tags were not put back", resolvedRoleName);
            }

            if (limitsChangedByThisAttempt) {
                if (!CfnRollback.attemptIamCleanup(failure,
                        "restore prior session duration on role " + resolvedRoleName,
                        () -> iam.updateRole(resolvedRoleName, null, durationToRestore,
                                signinToRestore, signinToRestore == null && declaredSignin != null,
                                roleIdToRestore))) {
                    cleanupSucceeded = false;
                }
            }
            if (descriptionToRestore != null) {
                String priorDescription = descriptionToRestore;
                if (!CfnRollback.attemptIamCleanup(failure,
                        "restore prior description on role " + resolvedRoleName,
                        () -> restoreDescription(resolvedRoleName, priorDescription, updatedDescription,
                                roleIdToRestore))) {
                    cleanupSucceeded = false;
                } else {
                    // A snapshot a skipped rollback left can hold an older description than this one.
                    recordDescription(r, priorDescription, priorDescription);
                }
            }
            if (createdRole) {
                if (!CfnRollback.attemptIamCleanup(failure, "delete role " + resolvedRoleName,
                        () -> iam.deleteRole(resolvedRoleName))) {
                    cleanupSucceeded = false;
                }
                if (cleanupSucceeded) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            } else {
                // Only what is left of the attempt: what was put back above is as it was before it.
                boolean boundaryLeft = boundaryChangedByThisAttempt
                        && !(boundaryToRestore == null ? capBack : boundaryBack);
                recordChanges(r, inlineChanges, union(attachedByThisAttempt, detachedByThisAttempt.keySet()),
                        trustBack ? null : changedTrust, boundaryLeft, permissionsBoundary);
            }
            throw failure;
        }

        if (!createdRole) {
            recordChanges(r, inlineChanges, union(attachedByThisAttempt, detachedByThisAttempt.keySet()),
                    changedTrust, boundaryChangedByThisAttempt, permissionsBoundary);
        }

        // What the next execution compares its template against.
        CfnTrackedSets.write(r, INLINE_NAMES_ATTR, inlineWrittenByThisAttempt);
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR, canonicalPolicyArns);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void snapshotDuration(StackResource resource, IamRole role, Set<String> managedTagKeys,
                                  Map<String, String> currentTags) {
        if (requiresUpdateRecovery(resource)) {
            return;
        }
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", role.getRoleName());
        snapshot.put("id", role.getRoleId());
        snapshot.put("duration", role.getMaxSessionDuration());
        if (role.getMaxSigninSessionDuration() != null) {
            snapshot.put("signin", role.getMaxSigninSessionDuration());
        }
        snapshot.set("otherConfiguration", otherConfiguration(role));
        ObjectNode policyIds = snapshot.putObject("policyIds");
        Set<String> policyArns = new TreeSet<>(role.getAttachedPolicyArns());
        if (role.getPermissionsBoundaryArn() != null) {
            policyArns.add(role.getPermissionsBoundaryArn());
        }
        policyArns.forEach(arn -> iam.getCustomerPolicyId(arn).ifPresent(id -> policyIds.put(arn, id)));
        CfnRollback.putTagSnapshot(snapshot, managedTagKeys, currentTags);
        snapshot.set("attributes", MAPPER.valueToTree(resource.getAttributes()));
        store(resource, snapshot);
    }

    /**
     * Adds what an update wrote to its snapshot, so the rollback undoes only that and can tell it
     * from a later write. A snapshot a skipped rollback left keeps the changes it already lists.
     */
    private void recordChanges(StackResource resource, Map<String, String> inline, Collection<String> changedArns,
                               String changedTrust, boolean boundaryChanged, String boundary) {
        ObjectNode snapshot = readSnapshot(resource);
        ObjectNode changes = snapshot.withObject("/changes");
        ObjectNode inlineChanges = changes.withObject("/inline");
        inline.forEach((name, document) -> inlineChanges.put(name, document));
        Set<String> managed = new TreeSet<>(changedArns);
        managed.addAll(names(changes.path("managed")));
        changes.set("managed", MAPPER.valueToTree(managed));
        if (changedTrust != null) {
            changes.put("trust", changedTrust);
        }
        if (boundaryChanged) {
            changes.put("boundary", boundary == null ? null : iam.canonicalPolicyArn(boundary));
        }
        store(resource, snapshot);
    }

    /**
     * Sets the description of the verified role and records in the update's snapshot what it replaced
     * and wrote. Returns the prior description, or null when the role already had this one. IAM can only
     * clear a description to the empty string, so a role without one counts as having an empty one.
     */
    private String updateDescription(StackResource resource, String roleName, String description, String roleId) {
        return iam.withVerifiedRole(roleName, roleId, role -> {
            if (description.equals(role.getDescription())) {
                return null;
            }
            String prior = Objects.requireNonNullElse(role.getDescription(), "");
            iam.updateRole(roleName, description, 0, roleId);
            recordDescription(resource, prior, description);
            return prior;
        });
    }

    /** Records what the update left as the description, and {@code prior} unless the snapshot has an older one. */
    private static void recordDescription(StackResource resource, String prior, String written) {
        ObjectNode snapshot = readSnapshot(resource);
        if (!snapshot.has("description")) {
            snapshot.put("description", prior);
        }
        snapshot.withObject("/changes").put("description", written);
        store(resource, snapshot);
    }

    private void restoreDescription(String roleName, String prior, String written, String roleId) {
        iam.withVerifiedRole(roleName, roleId, role -> {
            if (needsRestore("description", roleName, prior, written,
                    Objects.requireNonNullElse(role.getDescription(), ""))) {
                iam.updateRole(roleName, prior, 0, roleId);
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
        if (!requiresUpdateRecovery(resource)) {
            return false;
        }
        ObjectNode snapshot = readSnapshot(resource);
        String roleName = JsonNodes.asText(snapshot.path("name"));
        String roleId = JsonNodes.asText(snapshot.path("id"));
        boolean restored = iam.withVerifiedRole(roleName, roleId, role -> {
            IllegalStateException failure = new IllegalStateException(
                    "Could not restore role " + roleName + " to the state before the update");
            // What decides who may assume the role and what it may do, its tags included, comes back before
            // its session limits.
            boolean done = restoreConfiguration(resource, snapshot, role, failure);
            done &= CfnRollback.attemptIamCleanup(failure, "restore the session settings of role " + roleName,
                    () -> restoreSessionSettings(snapshot, roleName, roleId));
            done &= CfnRollback.attemptIamCleanup(failure, "restore the description of role " + roleName,
                    () -> restoreDescription(snapshot, role));
            if (!done) {
                throw CfnRollback.firstFailure(failure);
            }
            // A snapshot without the update's changes cannot tell them from a later edit, so any
            // difference that is left may be a change the rollback did not undo.
            return snapshot.has("changes")
                    || snapshot.path("otherConfiguration").equals(otherConfiguration(iam.getRole(roleName)));
        });
        if (!restored) {
            return false;
        }
        resource.getAttributes().clear();
        snapshot.path("attributes").properties().forEach(attribute ->
                resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        return true;
    }

    /**
     * Undoes what the update recorded that it wrote to the role besides its session limits: the trust
     * policy, the permissions boundary, the tags, the inline policies and the attached managed
     * policies. Each is compared with the role as it is now, and a failed one does not stop the others
     * in its stage, so a retry repeats only what is left. One that somebody else changed after the
     * update is not overwritten and counts as failed ({@link #needsRestore}), and what the update did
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
    private boolean restoreConfiguration(StackResource resource, ObjectNode snapshot, IamRole role,
                                         IllegalStateException failure) {
        String roleName = role.getRoleName();
        String roleId = role.getRoleId();
        JsonNode prior = snapshot.path("otherConfiguration");
        JsonNode changes = snapshot.path("changes");
        Set<String> priorArns = names(prior.path("managed"));
        Set<String> changedArns = names(changes.path("managed"));
        Set<String> liveArns = Set.copyOf(role.getAttachedPolicyArns());

        boolean removalsDone = takeOffInlinePolicies(resource, snapshot, role, failure);
        for (String policyArn : changedArns) {
            if (liveArns.contains(policyArn) && !priorArns.contains(policyArn)) {
                removalsDone &= CfnRollback.attemptIamCleanup(failure,
                        "detach policy " + policyArn + " of the update from role " + roleName,
                        () -> iam.detachRolePolicy(roleName, policyArn));
            }
        }
        // A tag the update added is part of what it added: under ABAC a leftover one grants.
        removalsDone &= CfnRollback.attemptIamCleanup(failure,
                "take the tags the update added off role " + roleName,
                () -> CfnRollback.untagDropped(CfnRollback.snapshotTagKeys(snapshot),
                        CfnRollback.snapshotTags(snapshot), keys -> iam.untagRole(roleName, keys)));
        if (!removalsDone) {
            return false;
        }

        String boundary = CfnRollback.snapshotText(prior, "boundary");
        String liveBoundary = role.getPermissionsBoundaryArn();
        Runnable restoreBoundary = () -> {
            if (changes.has("boundary") && needsRestore("permissions boundary", roleName, boundary,
                    CfnRollback.snapshotText(changes, "boundary"), liveBoundary)) {
                requireSamePolicy(snapshot, boundary, roleName);
                applyPermissionsBoundary(roleName, boundary, roleId);
            }
        };
        String trust = CfnRollback.snapshotText(prior, "trust");
        String liveTrust = role.getAssumeRolePolicyDocument();
        // The tags the role had come back before the policies: a policy never returns under the tags of the update.
        boolean capBack = (boundary == null || CfnRollback.attemptIamCleanup(failure,
                        "restore the permissions boundary of role " + roleName, restoreBoundary))
                && CfnRollback.attemptIamCleanup(failure, "restore the trust policy of role " + roleName, () -> {
                    if (changes.has("trust") && needsRestore("trust policy", roleName, trust,
                            CfnRollback.snapshotText(changes, "trust"), liveTrust)) {
                        iam.restoreAssumeRolePolicy(roleName, trust, roleId);
                    }
                })
                && (boundary != null || CfnRollback.attemptIamCleanup(failure,
                        "remove the permissions boundary the update added to role " + roleName, restoreBoundary))
                && CfnRollback.attemptIamCleanup(failure, "restore the tags of role " + roleName,
                        () -> CfnRollback.tagDesired(CfnRollback.snapshotTags(snapshot),
                                tags -> iam.tagRole(roleName, tags)));
        if (!capBack) {
            return false;
        }

        boolean restored = putBackInlinePolicies(snapshot, roleName, failure);
        for (String policyArn : changedArns) {
            if (!liveArns.contains(policyArn) && priorArns.contains(policyArn)) {
                restored &= CfnRollback.attemptIamCleanup(failure,
                        "reattach policy " + policyArn + " to role " + roleName, () -> {
                            requireSamePolicy(snapshot, policyArn, roleName);
                            iam.attachRolePolicy(roleName, policyArn);
                        });
            }
        }
        return restored;
    }

    /** The description the update replaced comes back; a snapshot without one leaves the role's own. */
    private void restoreDescription(JsonNode snapshot, IamRole role) {
        if (!snapshot.has("description")) {
            return;
        }
        JsonNode changes = snapshot.path("changes");
        // A snapshot stored before what the update wrote was recorded cannot tell a later description from it.
        String written = changes.has("description") ? CfnRollback.snapshotText(changes, "description")
                : Objects.requireNonNullElse(role.getDescription(), "");
        restoreDescription(role.getRoleName(), CfnRollback.snapshotText(snapshot, "description"), written,
                role.getRoleId());
    }

    /** The session limits the role had come back, and a sign-in limit the update gave it goes. */
    private void restoreSessionSettings(JsonNode snapshot, String roleName, String roleId) {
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
    private boolean takeOffInlinePolicies(StackResource resource, ObjectNode snapshot, IamRole role,
                                          IllegalStateException failure) {
        if (!(snapshot.path("changes").path("inline") instanceof ObjectNode changes)) {
            return true;
        }
        String roleName = role.getRoleName();
        JsonNode prior = snapshot.path("otherConfiguration").path("inline");
        Map<String, String> live = new HashMap<>(role.getInlinePolicies());
        boolean removed = true;
        for (String name : List.copyOf(changes.propertyNames())) {
            removed &= CfnRollback.attemptIamCleanup(failure,
                    "take inline policy " + name + " of the update off role " + roleName, () -> {
                        if (needsRestore("inline policy " + name, roleName, CfnRollback.snapshotText(prior, name),
                                CfnRollback.snapshotText(changes, name), live.get(name)) && live.get(name) != null) {
                            iam.deleteRolePolicy(roleName, name);
                            changes.putNull(name);
                            store(resource, snapshot);
                        }
                    });
        }
        return removed;
    }

    /** The first stage left each changed policy as it was before the update or off the role: those come back. */
    private boolean putBackInlinePolicies(JsonNode snapshot, String roleName, IllegalStateException failure) {
        JsonNode prior = snapshot.path("otherConfiguration").path("inline");
        Map<String, String> live = iam.getRole(roleName).getInlinePolicies();
        boolean restored = true;
        for (String name : snapshot.path("changes").path("inline").propertyNames()) {
            String document = CfnRollback.snapshotText(prior, name);
            if (document != null && !live.containsKey(name)) {
                restored &= CfnRollback.attemptIamCleanup(failure,
                        "restore inline policy " + name + " of role " + roleName,
                        () -> iam.restoreRolePolicy(roleName, name, document));
            }
        }
        return restored;
    }

    /**
     * Whether a value the update wrote still has to be put back. One that is neither what the update
     * wrote nor what it replaced was changed by someone else since, and is not overwritten.
     */
    private static boolean needsRestore(String what, String roleName, String prior, String written, String live) {
        if (Objects.equals(live, prior)) {
            return false;
        }
        if (!Objects.equals(live, written)) {
            throw new AwsException("ConcurrentModification", "Cannot restore the " + what + " of role " + roleName
                    + " because it was changed after the update.", 409);
        }
        return true;
    }

    /**
     * Refuses to put back a policy that was deleted and recreated under its ARN since the snapshot:
     * the new one can grant what the role never had. A snapshot stored without IDs is not checked.
     */
    private void requireSamePolicy(JsonNode snapshot, String policyArn, String roleName) {
        String priorId = policyArn == null ? null : CfnRollback.snapshotText(snapshot.path("policyIds"), policyArn);
        if (priorId == null) {
            return;
        }
        iam.getCustomerPolicyId(policyArn).filter(id -> !id.equals(priorId)).ifPresent(id -> {
            throw new AwsException("EntityAlreadyExists", "Policy " + policyArn
                    + " was replaced by a different policy of the same ARN; refusing to restore it on role "
                    + roleName + ".", 409);
        });
    }

    private static Set<String> union(Collection<String> first, Collection<String> second) {
        Set<String> union = new LinkedHashSet<>(first);
        union.addAll(second);
        return union;
    }

    private static Set<String> names(JsonNode array) {
        Set<String> names = new LinkedHashSet<>();
        array.forEach(name -> names.add(JsonNodes.asText(name)));
        return names;
    }

    private void applyPermissionsBoundary(String roleName, String boundaryArn, String roleId) {
        if (boundaryArn == null) {
            iam.deleteRolePermissionsBoundary(roleName, roleId);
        } else {
            iam.putRolePermissionsBoundary(roleName, boundaryArn, roleId);
        }
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return requiresUpdateRecovery(resource);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return resource.getAttributes().containsKey(DURATION_SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        clearUpdate(resource);
        return UpdateCleanupResult.notApplicable();
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(DURATION_SNAPSHOT_ATTR);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        IamRole role;
        try {
            role = iam.getRole(physicalId);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM role already gone, treating as deleted: {0}", physicalId);
            return;
        }
        // Asked before anything is cleared: the delete can be refused for an instance profile
        // this stack does not own, and nothing takes a role out of one on the caller's behalf, so
        // detaching first would leave a role that is still there and no longer has its policies.
        iam.requireNotHeldByAnInstanceProfile(physicalId);
        for (String policyArn : new ArrayList<>(role.getAttachedPolicyArns())) {
            iam.detachRolePolicy(physicalId, policyArn);
        }
        for (String policyName : new ArrayList<>(role.getInlinePolicies().keySet())) {
            iam.deleteRolePolicy(physicalId, policyName);
        }
        iam.deleteRole(physicalId);
    }
}
