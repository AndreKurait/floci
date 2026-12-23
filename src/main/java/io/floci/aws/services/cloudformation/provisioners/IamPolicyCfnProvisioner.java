package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * CloudFormation provisioning for {@code AWS::IAM::Policy}, which in AWS is an <em>inline</em>
 * policy embedded in the named roles, users and groups (PutRolePolicy / PutUserPolicy /
 * PutGroupPolicy), not a standalone managed policy. {@code Ref} returns the policy name and the
 * resource exposes no ARN. Because an inline policy name is scoped to its owning principal, the
 * name is stable across updates unless the template changes it, and a failed update rolls back the
 * partially applied puts, recording anything it could not undo for the next provision to drain.
 *
 * <p>When a later resource fails the stack update, the writes this one already made are undone from
 * {@link CfnRollback#IAM_POLICY_UPDATE_SNAPSHOT_ATTR}: each principal gets back the document it held under
 * the name the update wrote or removed, or loses the policy the update added, and the resource gets back
 * the policy name and targets it had.
 *
 * <p>The resource keeps a record of the document it put (see {@link CfnWrittenPolicy}), and takes a policy off a
 * principal only while the principal still holds that document under the name. A stack update that moves a principal
 * to a new resource of the same {@code PolicyName} writes the new one first, and the delete of the old resource must
 * not take it off again.
 *
 * <p>A physical id that is a managed policy ARN is a pre-inline upgrade: those stacks persisted the
 * policy as a customer-managed policy, so the legacy representation is migrated (detached and
 * deleted) here and removed on delete.
 */
@ApplicationScoped
public class IamPolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamPolicyCfnProvisioner.class);

    private static final String TYPE = "AWS::IAM::Policy";
    private static final String SNAPSHOT = CfnRollback.IAM_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The {@link CfnWrittenPolicy#record} of the document the resource put on its principals. */
    private static final String WRITTEN_ATTR = "__FlociInlinePolicyWritten";
    private static final List<String> TRACKED_ATTRIBUTES = List.of("InlineRoleTargets", "InlineUserTargets",
            "InlineGroupTargets", CfnRollback.ROLLBACK_OWNED_ATTR, WRITTEN_ATTR);
    private static final String INLINE_CLEANUP_POLICY_NAME_ATTR = "__FlociInlineCleanupPolicyName";
    private static final String INLINE_CLEANUP_ROLE_TARGETS_ATTR = "__FlociInlineCleanupRoleTargets";
    private static final String INLINE_CLEANUP_USER_TARGETS_ATTR = "__FlociInlineCleanupUserTargets";
    private static final String INLINE_CLEANUP_GROUP_TARGETS_ATTR = "__FlociInlineCleanupGroupTargets";

    private final CfnIam iam;

    @Inject
    public IamPolicyCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String previousPolicyName = r.getPhysicalId();
        String previousRoleTargets = r.getAttributes().get("InlineRoleTargets");
        String previousUserTargets = r.getAttributes().get("InlineUserTargets");
        String previousGroupTargets = r.getAttributes().get("InlineGroupTargets");
        String previousWritten = r.getAttributes().get(WRITTEN_ATTR);
        Map<String, String> previousAttributes = new LinkedHashMap<>();
        for (String attribute : TRACKED_ATTRIBUTES) {
            String value = r.getAttributes().get(attribute);
            if (value != null) {
                previousAttributes.put(attribute, value);
            }
        }
        r.getAttributes().remove(SNAPSHOT);
        boolean legacyManagedPolicy = isIamManagedPolicyArn(previousPolicyName);
        String policyName = ctx.resolveOptional(props, "PolicyName");
        if (policyName == null || policyName.isBlank()) {
            // PolicyName is required for AWS::IAM::Policy (registry required set, and PutRolePolicy
            // demands it). A genuine first create has nothing to fall back to, so reject rather than
            // invent a name. An update keeps its prior: a normal one reuses the recorded name, and a
            // legacy managed-policy migration generates a fresh inline name because the prior id is
            // an ARN, not a usable policy name.
            if (previousPolicyName == null || previousPolicyName.isBlank()) {
                throw new AwsException("ValidationError",
                        "AWS::IAM::Policy " + r.getLogicalId() + " is missing the required PolicyName property", 400);
            }
            policyName = legacyManagedPolicy
                    ? ctx.generatePhysicalName(r.getLogicalId(), 128, false)
                    : previousPolicyName;
        }
        // An inline policy must attach to at least one principal; AWS rejects a Policy that names
        // none of Roles, Users or Groups.
        if (!hasPrincipals(props, "Roles") && !hasPrincipals(props, "Users") && !hasPrincipals(props, "Groups")) {
            throw new AwsException("ValidationError",
                    "AWS::IAM::Policy " + r.getLogicalId()
                            + " must specify at least one of Roles, Users or Groups", 400);
        }
        String document = ctx.resolvePolicyDocument(props);

        final String name = policyName;
        final String doc = document;
        List<String> roleTargets = new ArrayList<>();
        List<String> userTargets = new ArrayList<>();
        List<String> groupTargets = new ArrayList<>();
        List<InlinePolicyUndo> writtenPolicies = new ArrayList<>();
        List<InlinePolicyUndo> removedPolicies = new ArrayList<>();
        try {
            List<String> desiredRoles = resolveInlineTargets(props, "Roles", engine);
            List<String> desiredUsers = resolveInlineTargets(props, "Users", engine);
            List<String> desiredGroups = resolveInlineTargets(props, "Groups", engine);
            cleanupPendingInlinePolicies(r);
            if (!legacyManagedPolicy && previousPolicyName != null && !previousPolicyName.equals(name)) {
                removeRenamedInlinePolicies(previousRoleTargets, desiredRoles,
                        policyAccess("Role", previousPolicyName), previousWritten, removedPolicies);
                removeRenamedInlinePolicies(previousUserTargets, desiredUsers,
                        policyAccess("User", previousPolicyName), previousWritten, removedPolicies);
                removeRenamedInlinePolicies(previousGroupTargets, desiredGroups,
                        policyAccess("Group", previousPolicyName), previousWritten, removedPolicies);
            }
            putInlinePolicy(desiredRoles, roleTargets, doc,
                    policyAccess("Role", name), previousPolicyName != null, writtenPolicies);
            putInlinePolicy(desiredUsers, userTargets, doc,
                    policyAccess("User", name), previousPolicyName != null, writtenPolicies);
            putInlinePolicy(desiredGroups, groupTargets, doc,
                    policyAccess("Group", name), previousPolicyName != null, writtenPolicies);

            if (legacyManagedPolicy) {
                migrateLegacyManagedPolicy(r);
            } else {
                deleteRemovedInlinePolicies(previousRoleTargets, roleTargets, previousPolicyName,
                        policyAccess("Role", previousPolicyName), previousWritten, removedPolicies);
                deleteRemovedInlinePolicies(previousUserTargets, userTargets, previousPolicyName,
                        policyAccess("User", previousPolicyName), previousWritten, removedPolicies);
                deleteRemovedInlinePolicies(previousGroupTargets, groupTargets, previousPolicyName,
                        policyAccess("Group", previousPolicyName), previousWritten, removedPolicies);
            }
        } catch (RuntimeException failure) {
            if (previousPolicyName == null) {
                r.setPhysicalId(policyName);
                recordInlinePolicyTargets(r, roleTargets, userTargets, groupTargets);
                r.getAttributes().put(WRITTEN_ATTR, CfnWrittenPolicy.record(doc));
            } else {
                rollbackInlinePolicyUpdate(r, failure, policyName, writtenPolicies, removedPolicies);
            }
            throw failure;
        }

        r.setPhysicalId(policyName);
        r.getAttributes().remove("Arn");
        recordInlinePolicyTargets(r, roleTargets, userTargets, groupTargets);
        r.getAttributes().put(WRITTEN_ATTR, CfnWrittenPolicy.record(doc));
        if (previousPolicyName != null && !legacyManagedPolicy) {
            saveSnapshot(r, previousPolicyName, previousAttributes, writtenPolicies, removedPolicies);
        }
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
     * Puts every inline policy the update wrote or removed back to the document it held before, or takes
     * it off a principal that held none, then names the physical id and targets the resource had. A step
     * that fails does not stop the others and keeps the snapshot, so the rollback can be run again.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        List<RuntimeException> failures = new ArrayList<>();
        // The puts first, so a restored old name does not compete with this update's new names for quota.
        restoreEntries(snapshot.path("written"), failures);
        restoreEntries(snapshot.path("removed"), failures);
        if (!failures.isEmpty()) {
            RuntimeException first = failures.get(0);
            failures.stream().skip(1).forEach(first::addSuppressed);
            throw first;
        }
        resource.setPhysicalId(CfnRollback.snapshotText(snapshot, "priorId"));
        JsonNode attributes = snapshot.path("attributes");
        for (String attribute : TRACKED_ATTRIBUTES) {
            String value = CfnRollback.snapshotText(attributes, attribute);
            if (value == null) {
                resource.getAttributes().remove(attribute);
            } else {
                resource.getAttributes().put(attribute, value);
            }
        }
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    private void restoreEntries(JsonNode entries, List<RuntimeException> failures) {
        List<JsonNode> reversed = new ArrayList<>();
        entries.forEach(reversed::add);
        Collections.reverse(reversed);
        for (JsonNode entry : reversed) {
            try {
                restoreEntry(CfnRollback.snapshotText(entry, "kind"), CfnRollback.snapshotText(entry, "principal"),
                        CfnRollback.snapshotText(entry, "policy"), CfnRollback.snapshotText(entry, "previous"));
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
    }

    private void restoreEntry(String kind, String principal, String policyName, String previousDocument) {
        if (previousDocument != null) {
            switch (kind) {
                case "Role" -> iam.restoreRolePolicy(principal, policyName, previousDocument);
                case "User" -> iam.restoreUserPolicy(principal, policyName, previousDocument);
                case "Group" -> iam.restoreGroupPolicy(principal, policyName, previousDocument);
                default -> throw new IllegalArgumentException(kind);
            }
            return;
        }
        try {
            switch (kind) {
                case "Role" -> iam.deleteRolePolicy(principal, policyName);
                case "User" -> iam.deleteUserPolicy(principal, policyName);
                case "Group" -> iam.deleteGroupPolicy(principal, policyName);
                default -> throw new IllegalArgumentException(kind);
            }
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Inline policy {0} is already off {1} {2}", policyName, kind, principal);
        }
    }

    private static void saveSnapshot(StackResource r, String priorPhysicalId, Map<String, String> previousAttributes,
                                     List<InlinePolicyUndo> written, List<InlinePolicyUndo> removed) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("priorId", priorPhysicalId);
        ObjectNode attributes = snapshot.putObject("attributes");
        previousAttributes.forEach(attributes::put);
        snapshotEntries(snapshot.putArray("written"), written);
        snapshotEntries(snapshot.putArray("removed"), removed);
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
    }

    private static void snapshotEntries(ArrayNode into, List<InlinePolicyUndo> undos) {
        for (InlinePolicyUndo undo : undos) {
            ObjectNode entry = into.addObject()
                    .put("kind", undo.access().kind())
                    .put("principal", undo.principal())
                    .put("policy", undo.access().name());
            if (undo.change().previousDocument() != null) {
                entry.put("previous", undo.change().previousDocument());
            }
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        cleanupPendingInlinePolicies(resource);
        if (isIamManagedPolicyArn(resource.getPhysicalId())) {
            // Legacy representation from before AWS::IAM::Policy was modelled as inline: delete the
            // customer-managed policy it was persisted as.
            deleteLegacyManagedPolicy(resource);
            return;
        }
        String policyName = resource.getPhysicalId();
        // A principal now holding another document under the name had it put there after this resource wrote its own,
        // by the resource a stack update moved the principal to: that policy is not this resource's to take off.
        String written = resource.getAttributes().get(WRITTEN_ATTR);
        detachInline(resource.getAttributes().get("InlineRoleTargets"), name -> {
            if (iam.roleHoldsWritten(name, policyName, written)) {
                iam.deleteRolePolicy(name, policyName);
            }
        });
        detachInline(resource.getAttributes().get("InlineUserTargets"), name -> {
            if (iam.userHoldsWritten(name, policyName, written)) {
                iam.deleteUserPolicy(name, policyName);
            }
        });
        detachInline(resource.getAttributes().get("InlineGroupTargets"), name -> {
            if (iam.groupHoldsWritten(name, policyName, written)) {
                iam.deleteGroupPolicy(name, policyName);
            }
        });
    }

    private static boolean hasPrincipals(JsonNode props, String propName) {
        JsonNode node = props == null ? null : props.get(propName);
        return node != null && node.isArray() && !node.isEmpty();
    }

    /**
     * {@code holdsWritten} asks, of a principal and a {@link CfnWrittenPolicy#record}, whether the principal's
     * policy under the name is the one recorded.
     */
    private record InlinePolicyAccess(String kind, String name, BiConsumer<String, String> write,
                                      BiFunction<String, String, InlinePolicyChange> update,
                                      Function<String, InlinePolicyChange> remove,
                                      BiPredicate<String, String> holdsWritten) {}

    private record InlinePolicyUndo(InlinePolicyAccess access, String principal, InlinePolicyChange change) {
        void restore() {
            change.rollback().run();
        }
    }

    private InlinePolicyAccess policyAccess(String kind, String name) {
        return switch (kind) {
            case "Role" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iam.putRolePolicy(principal, name, document),
                    (principal, document) -> iam.putRolePolicyWithRollback(principal, name, document),
                    principal -> iam.deleteRolePolicyWithRollback(principal, name),
                    (principal, recorded) -> iam.roleHoldsWritten(principal, name, recorded));
            case "User" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iam.putUserPolicy(principal, name, document),
                    (principal, document) -> iam.putUserPolicyWithRollback(principal, name, document),
                    principal -> iam.deleteUserPolicyWithRollback(principal, name),
                    (principal, recorded) -> iam.userHoldsWritten(principal, name, recorded));
            case "Group" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iam.putGroupPolicy(principal, name, document),
                    (principal, document) -> iam.putGroupPolicyWithRollback(principal, name, document),
                    principal -> iam.deleteGroupPolicyWithRollback(principal, name),
                    (principal, recorded) -> iam.groupHoldsWritten(principal, name, recorded));
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private List<String> resolveInlineTargets(JsonNode props, String propName, CloudFormationTemplateEngine engine) {
        List<String> targets = new ArrayList<>();
        if (props != null && props.has(propName)) {
            for (JsonNode entry : props.get(propName)) {
                String name = engine.resolve(entry);
                if (name != null && !name.isBlank()) {
                    targets.add(name);
                }
            }
        }
        return targets;
    }

    private void putInlinePolicy(List<String> targets, List<String> successfulTargets,
                                 String document, InlinePolicyAccess access,
                                 boolean updating, List<InlinePolicyUndo> writtenPolicies) {
        for (String name : targets) {
            if (updating) {
                InlinePolicyChange change = access.update().apply(name, document);
                writtenPolicies.add(new InlinePolicyUndo(access, name, change));
            } else {
                access.write().accept(name, document);
            }
            successfulTargets.add(name);
        }
    }

    private void removeRenamedInlinePolicies(String previousTargets, List<String> desiredTargets,
                                             InlinePolicyAccess access, String previousWritten,
                                             List<InlinePolicyUndo> removedPolicies) {
        Set<String> retainedTargets = new HashSet<>(desiredTargets);
        detachInline(previousTargets, name -> {
            if (retainedTargets.contains(name) && access.holdsWritten().test(name, previousWritten)) {
                InlinePolicyChange change = access.remove().apply(name);
                removedPolicies.add(new InlinePolicyUndo(access, name, change));
            }
        });
    }

    private void recordInlinePolicyTargets(StackResource resource, List<String> roleTargets,
                                           List<String> userTargets, List<String> groupTargets) {
        // Newlines are unambiguous because IAM principal names allow commas but never newlines.
        resource.getAttributes().put("InlineRoleTargets", String.join("\n", roleTargets));
        resource.getAttributes().put("InlineUserTargets", String.join("\n", userTargets));
        resource.getAttributes().put("InlineGroupTargets", String.join("\n", groupTargets));
        if (!roleTargets.isEmpty() || !userTargets.isEmpty() || !groupTargets.isEmpty()) {
            resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
    }

    private void rollbackInlinePolicyUpdate(StackResource resource, RuntimeException failure,
                                            String currentPolicyName, List<InlinePolicyUndo> writtenPolicies,
                                            List<InlinePolicyUndo> removedPolicies) {
        List<String> pendingRoles = new ArrayList<>();
        List<String> pendingUsers = new ArrayList<>();
        List<String> pendingGroups = new ArrayList<>();
        // Undo puts first so restored old names do not compete with this attempt's new names for quota.
        List<InlinePolicyUndo> rollback = new ArrayList<>(writtenPolicies.reversed());
        rollback.addAll(removedPolicies.reversed());
        boolean restored = true;
        for (InlinePolicyUndo undo : rollback) {
            String description = "restore inline policy " + undo.access().name() + " on " + undo.principal();
            if (!CfnRollback.attemptIamCleanup(failure, description, undo::restore)) {
                restored = false;
                Throwable[] cleanupFailures = failure.getSuppressed();
                Throwable cleanupFailure = cleanupFailures[cleanupFailures.length - 1];
                boolean ownershipChanged = cleanupFailure instanceof AwsException aws
                        && "ConcurrentModification".equals(aws.getErrorCode());
                if (!ownershipChanged && undo.change().previousDocument() == null
                        && currentPolicyName.equals(undo.access().name())) {
                    switch (undo.access().kind()) {
                        case "Role" -> pendingRoles.add(undo.principal());
                        case "User" -> pendingUsers.add(undo.principal());
                        case "Group" -> pendingGroups.add(undo.principal());
                        default -> throw new IllegalArgumentException(undo.access().kind());
                    }
                }
            }
        }
        recordPendingInlineCleanup(resource, currentPolicyName, pendingRoles, pendingUsers, pendingGroups);
        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        if (restored) {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
        } else {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                    "Could not restore inline policies after failed update: " + failure.getMessage());
        }
    }

    private void recordPendingInlineCleanup(StackResource resource, String policyName,
                                            List<String> roleTargets, List<String> userTargets,
                                            List<String> groupTargets) {
        if (roleTargets.isEmpty() && userTargets.isEmpty() && groupTargets.isEmpty()) {
            return;
        }
        resource.getAttributes().put(INLINE_CLEANUP_POLICY_NAME_ATTR, policyName);
        resource.getAttributes().put(INLINE_CLEANUP_ROLE_TARGETS_ATTR, String.join("\n", roleTargets));
        resource.getAttributes().put(INLINE_CLEANUP_USER_TARGETS_ATTR, String.join("\n", userTargets));
        resource.getAttributes().put(INLINE_CLEANUP_GROUP_TARGETS_ATTR, String.join("\n", groupTargets));
    }

    private void cleanupPendingInlinePolicies(StackResource resource) {
        String policyName = resource.getAttributes().get(INLINE_CLEANUP_POLICY_NAME_ATTR);
        if (policyName == null || policyName.isBlank()) {
            return;
        }
        detachInline(resource.getAttributes().get(INLINE_CLEANUP_ROLE_TARGETS_ATTR),
                principal -> iam.deleteRolePolicy(principal, policyName));
        detachInline(resource.getAttributes().get(INLINE_CLEANUP_USER_TARGETS_ATTR),
                principal -> iam.deleteUserPolicy(principal, policyName));
        detachInline(resource.getAttributes().get(INLINE_CLEANUP_GROUP_TARGETS_ATTR),
                principal -> iam.deleteGroupPolicy(principal, policyName));
        resource.getAttributes().remove(INLINE_CLEANUP_POLICY_NAME_ATTR);
        resource.getAttributes().remove(INLINE_CLEANUP_ROLE_TARGETS_ATTR);
        resource.getAttributes().remove(INLINE_CLEANUP_USER_TARGETS_ATTR);
        resource.getAttributes().remove(INLINE_CLEANUP_GROUP_TARGETS_ATTR);
    }

    private void deleteRemovedInlinePolicies(String previousTargets, List<String> currentTargets,
                                             String previousPolicyName, InlinePolicyAccess access,
                                             String previousWritten, List<InlinePolicyUndo> removedPolicies) {
        if (previousPolicyName == null) {
            return;
        }
        Set<String> retainedTargets = new HashSet<>(currentTargets);
        detachInline(previousTargets, name -> {
            if (!retainedTargets.contains(name) && access.holdsWritten().test(name, previousWritten)) {
                InlinePolicyChange change = access.remove().apply(name);
                removedPolicies.add(new InlinePolicyUndo(access, name, change));
            }
        });
    }

    private static void detachInline(String targets, Consumer<String> op) {
        if (targets == null || targets.isBlank()) {
            return;
        }
        for (String name : targets.split("\n")) {
            if (!name.isBlank()) {
                try {
                    op.accept(name);
                } catch (AwsException e) {
                    // The principal may already be gone (deleted earlier in the same teardown),
                    // but permission and service failures must keep the stack in DELETE_FAILED.
                    if (!"NoSuchEntity".equals(e.getErrorCode())) {
                        throw e;
                    }
                    LOG.debugv("Inline policy principal already gone, treating as detached: {0}", name);
                }
            }
        }
    }

    private boolean isIamManagedPolicyArn(String physicalId) {
        return AwsArnUtils.isArn(physicalId)
                && physicalId.contains(":iam::")
                && physicalId.contains(":" + IamResourceType.POLICY.prefix());
    }

    // ── Legacy managed-policy representation (pre-inline upgrade path) ───────────

    private void migrateLegacyManagedPolicy(StackResource resource) {
        String policyArn = resource.getPhysicalId();
        List<String> detachedRoles = new ArrayList<>();
        try {
            for (String roleName : IamManagedPolicyDeletes.roleTargets(iam, resource)) {
                try {
                    iam.detachRolePolicy(roleName, policyArn);
                    detachedRoles.add(roleName);
                } catch (AwsException e) {
                    if (!"NoSuchEntity".equals(e.getErrorCode())) {
                        throw e;
                    }
                }
            }
            IamManagedPolicyDeletes.deletePolicyTolerating(iam, policyArn);
        } catch (RuntimeException failure) {
            Collections.reverse(detachedRoles);
            for (String roleName : detachedRoles) {
                CfnRollback.attemptIamCleanup(failure,
                        "reattach legacy policy " + policyArn + " to role " + roleName,
                        () -> iam.attachRolePolicy(roleName, policyArn));
            }
            throw failure;
        }
    }

    private void deleteLegacyManagedPolicy(StackResource resource) {
        IamManagedPolicyDeletes.detachAndDeletePolicy(iam, resource);
    }
}
