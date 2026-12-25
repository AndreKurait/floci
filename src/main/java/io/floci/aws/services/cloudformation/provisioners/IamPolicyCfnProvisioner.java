package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.IamService.StoredInlinePolicyChange;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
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
 * <p>The resource keeps a claim on each principal it put the document on (see {@link CfnWrittenPolicy}), and takes a
 * policy off a principal unless another {@code AWS::IAM::Policy} of the stack puts that {@code PolicyName} on the
 * principal and the principal holds the document it put. A stack update that moves a principal to a new resource of
 * the same {@code PolicyName} writes the new one first, and the delete of the old resource must not take it off again.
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
    private static final List<String> TRACKED_ATTRIBUTES = List.of("InlineRoleTargets", "InlineUserTargets",
            "InlineGroupTargets", CfnRollback.ROLLBACK_OWNED_ATTR, CfnWrittenPolicy.CLAIMS_ATTR);
    /**
     * What a create overwrote: the document another resource of the stack had written to a principal under the name,
     * as the entries of {@link #snapshotEntry}. The rollback of the create puts them back.
     */
    private static final String TAKEOVER_ATTR = "__FlociInlineTakeover";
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
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String previousPolicyName = r.getPhysicalId();
        String previousRoleTargets = r.getAttributes().get("InlineRoleTargets");
        String previousUserTargets = r.getAttributes().get("InlineUserTargets");
        String previousGroupTargets = r.getAttributes().get("InlineGroupTargets");
        List<Map<String, String>> peers = CfnWrittenPolicy.peersOf(ctx, r);
        Map<String, String> previousAttributes = new LinkedHashMap<>();
        for (String attribute : TRACKED_ATTRIBUTES) {
            String value = r.getAttributes().get(attribute);
            if (value != null) {
                previousAttributes.put(attribute, value);
            }
        }
        r.getAttributes().remove(SNAPSHOT);
        r.getAttributes().remove(TAKEOVER_ATTR);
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
        List<InlinePolicyUndo> overwrittenPolicies = new ArrayList<>();
        try {
            List<String> desiredRoles = resolveInlineTargets(props, "Roles", engine);
            List<String> desiredUsers = resolveInlineTargets(props, "Users", engine);
            List<String> desiredGroups = resolveInlineTargets(props, "Groups", engine);
            cleanupPendingInlinePolicies(r);
            if (!legacyManagedPolicy && previousPolicyName != null && !previousPolicyName.equals(name)) {
                removeRenamedInlinePolicies(previousRoleTargets, desiredRoles,
                        policyAccess("Role", previousPolicyName), peers, removedPolicies);
                removeRenamedInlinePolicies(previousUserTargets, desiredUsers,
                        policyAccess("User", previousPolicyName), peers, removedPolicies);
                removeRenamedInlinePolicies(previousGroupTargets, desiredGroups,
                        policyAccess("Group", previousPolicyName), peers, removedPolicies);
            }
            putInlinePolicy(desiredRoles, roleTargets, doc, policyAccess("Role", name),
                    previousPolicyName != null, writtenPolicies, peers, overwrittenPolicies);
            putInlinePolicy(desiredUsers, userTargets, doc, policyAccess("User", name),
                    previousPolicyName != null, writtenPolicies, peers, overwrittenPolicies);
            putInlinePolicy(desiredGroups, groupTargets, doc, policyAccess("Group", name),
                    previousPolicyName != null, writtenPolicies, peers, overwrittenPolicies);

            if (legacyManagedPolicy) {
                migrateLegacyManagedPolicy(r);
            } else {
                deleteRemovedInlinePolicies(previousRoleTargets, roleTargets, previousPolicyName,
                        policyAccess("Role", previousPolicyName), peers, removedPolicies);
                deleteRemovedInlinePolicies(previousUserTargets, userTargets, previousPolicyName,
                        policyAccess("User", previousPolicyName), peers, removedPolicies);
                deleteRemovedInlinePolicies(previousGroupTargets, groupTargets, previousPolicyName,
                        policyAccess("Group", previousPolicyName), peers, removedPolicies);
            }
        } catch (RuntimeException failure) {
            if (previousPolicyName == null) {
                r.setPhysicalId(policyName);
                recordInlinePolicyTargets(r, roleTargets, userTargets, groupTargets);
                claimInlinePolicyTargets(r, name, roleTargets, userTargets, groupTargets, doc);
                recordOverwrittenPolicies(r, overwrittenPolicies);
            } else {
                rollbackInlinePolicyUpdate(r, failure, doc, previousAttributes, writtenPolicies, removedPolicies);
            }
            throw failure;
        }

        r.setPhysicalId(policyName);
        r.getAttributes().remove("Arn");
        recordInlinePolicyTargets(r, roleTargets, userTargets, groupTargets);
        claimInlinePolicyTargets(r, name, roleTargets, userTargets, groupTargets, doc);
        recordOverwrittenPolicies(r, overwrittenPolicies);
        if (previousPolicyName != null && !legacyManagedPolicy) {
            saveSnapshot(r, previousPolicyName, previousAttributes, doc, writtenPolicies, removedPolicies, List.of());
        }
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        resource.getAttributes().remove(TAKEOVER_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        resource.getAttributes().remove(TAKEOVER_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts back the document another resource of the stack had written to a principal, when this resource's create
     * overwrote it and is now rolled back, so the delete that follows does not take that resource's policy off. A
     * principal that holds something other than what the create wrote is left to that delete. A restore that fails
     * stays recorded for the retry, after the others were tried. False: the resource is deleted for the rest.
     */
    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        JsonNode overwritten = CfnRollback.updateSnapshot(resource, TAKEOVER_ATTR);
        if (overwritten == null) {
            return false;
        }
        ArrayNode owed = MAPPER.createArrayNode();
        List<RuntimeException> failures = new ArrayList<>();
        for (JsonNode entry : overwritten) {
            try {
                String kind = CfnRollback.snapshotText(entry, "kind");
                String principal = CfnRollback.snapshotText(entry, "principal");
                if (holdsWhatTheResourceWrote(resource, kind, principal, CfnRollback.snapshotText(entry, "policy"))) {
                    restoreEntry(kind, principal, CfnRollback.snapshotText(entry, "policy"),
                            CfnRollback.snapshotText(entry, "previous"));
                    dropTarget(resource, kind, principal);
                }
            } catch (RuntimeException failure) {
                failures.add(failure);
                owed.add(entry);
            }
        }
        if (failures.isEmpty()) {
            resource.getAttributes().remove(TAKEOVER_ATTR);
            return false;
        }
        resource.getAttributes().put(TAKEOVER_ATTR, owed.toString());
        RuntimeException first = failures.get(0);
        failures.stream().skip(1).forEach(first::addSuppressed);
        throw first;
    }

    @Override
    public String takeoverRecord() {
        return TAKEOVER_ATTR;
    }

    /** Whether the principal holds a document this resource wrote under the name, as its claims say. */
    private boolean holdsWhatTheResourceWrote(StackResource resource, String kind, String principal,
                                              String policyName) {
        Set<String> wrote = CfnWrittenPolicy.claimed(List.of(resource.getAttributes()),
                claimKey(kind, principal, policyName));
        return policyAccess(kind, policyName).document().apply(principal)
                .map(document -> CfnWrittenPolicy.holdsClaimed(wrote, document)).orElse(false);
    }

    /** Takes the principal off the targets the resource takes the policy off when it is deleted. */
    private static void dropTarget(StackResource resource, String kind, String principal) {
        String attribute = "Inline" + kind + "Targets";
        String targets = resource.getAttributes().get(attribute);
        if (targets != null) {
            resource.getAttributes().put(attribute, String.join("\n",
                    targets.lines().filter(target -> !target.equals(principal)).toList()));
        }
    }

    private static void recordOverwrittenPolicies(StackResource r, List<InlinePolicyUndo> overwritten) {
        if (!overwritten.isEmpty()) {
            ArrayNode entries = MAPPER.createArrayNode();
            overwritten.forEach(undo -> snapshotEntry(entries, undo).put("previous", undo.change().previousDocument()));
            r.getAttributes().put(TAKEOVER_ATTR, entries.toString());
        }
    }

    /**
     * Puts every inline policy the update wrote or removed back to the document it held before, or takes it off a
     * principal that held none, and names the physical id and targets the resource had. One that somebody else
     * wrote since is kept and refused ({@link IamService#undoInlinePolicyChange}). A step that fails does not stop
     * the others and keeps the snapshot, so the rollback can be run again and does what is still owed.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        List<RuntimeException> failures = new ArrayList<>();
        Leftovers leftovers = new Leftovers();
        // The puts first, so a restored old name does not compete with this update's new names for quota.
        undoEntries(snapshot.path("written"), failures, leftovers);
        undoEntries(snapshot.path("removed"), failures, leftovers);
        // Also after a failure, so that a delete of the stack takes off the policies that are back. What the
        // update added and is still on is left to the pending cleanup.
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
        forgetPendingInlineCleanup(resource);
        recordPendingInlineCleanup(resource, leftovers);
        if (!failures.isEmpty()) {
            RuntimeException first = failures.get(0);
            failures.stream().skip(1).forEach(first::addSuppressed);
            throw first;
        }
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    private void undoEntries(JsonNode entries, List<RuntimeException> failures, Leftovers leftovers) {
        List<JsonNode> reversed = new ArrayList<>();
        entries.forEach(reversed::add);
        Collections.reverse(reversed);
        for (JsonNode entry : reversed) {
            String kind = CfnRollback.snapshotText(entry, "kind");
            String principal = CfnRollback.snapshotText(entry, "principal");
            String policyName = CfnRollback.snapshotText(entry, "policy");
            // A snapshot stored before the change was kept with it has the earlier document alone.
            StoredInlinePolicyChange change = entry.has("change")
                    ? MAPPER.convertValue(entry.path("change"), StoredInlinePolicyChange.class) : null;
            String before = change == null ? CfnRollback.snapshotText(entry, "previous") : change.before();
            try {
                if (change == null) {
                    restoreEntry(kind, principal, policyName, before);
                } else {
                    iam.undoInlinePolicyChange(kind, principal, policyName, change);
                }
            } catch (RuntimeException failure) {
                LOG.warnv("Could not roll back inline policy {0} on {1}: {2}", policyName, principal,
                        failure.getMessage());
                failures.add(failure);
                if (before == null && !writtenSince(failure)) {
                    leftovers.add(kind, principal, policyName);
                }
            }
        }
    }

    /** Whether an undo was refused because somebody else wrote the policy since, which is theirs then. */
    private static boolean writtenSince(Throwable failure) {
        return failure instanceof AwsException aws && "ConcurrentModification".equals(aws.getErrorCode());
    }

    /**
     * With the state the update started from, a ContinueUpdateRollback undoes what the undo of a failed update did
     * not, and a delete of the stack takes off what that update left on a principal.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT, INLINE_CLEANUP_POLICY_NAME_ATTR,
                INLINE_CLEANUP_ROLE_TARGETS_ATTR, INLINE_CLEANUP_USER_TARGETS_ATTR,
                INLINE_CLEANUP_GROUP_TARGETS_ATTR);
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

    /** {@code refused} are the changes whose undo found a later write already: a retry refuses them too. */
    private static void saveSnapshot(StackResource r, String priorPhysicalId, Map<String, String> previousAttributes,
                                     String document, List<InlinePolicyUndo> written,
                                     List<InlinePolicyUndo> removed, List<InlinePolicyUndo> refused) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("priorId", priorPhysicalId);
        ObjectNode attributes = snapshot.putObject("attributes");
        previousAttributes.forEach(attributes::put);
        ArrayNode writtenEntries = snapshot.putArray("written");
        written.forEach(undo -> changeEntry(writtenEntries, undo, document, refused.contains(undo)));
        ArrayNode removedEntries = snapshot.putArray("removed");
        removed.forEach(undo -> changeEntry(removedEntries, undo, null, refused.contains(undo)));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
    }

    private static void changeEntry(ArrayNode into, InlinePolicyUndo undo, String after, boolean refused) {
        InlinePolicyChange change = undo.change();
        snapshotEntry(into, undo).set("change", MAPPER.valueToTree(new StoredInlinePolicyChange(
                change.principalId(), change.previousDocument(), after, change.previousSize(), refused)));
    }

    private static ObjectNode snapshotEntry(ArrayNode into, InlinePolicyUndo undo) {
        return into.addObject()
                .put("kind", undo.access().kind())
                .put("principal", undo.principal())
                .put("policy", undo.access().name());
    }

    @Override
    public void delete(StackResource resource, String region) {
        delete(resource, region, List.of());
    }

    @Override
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        cleanupPendingInlinePolicies(resource);
        if (isIamManagedPolicyArn(resource.getPhysicalId())) {
            // Legacy representation from before AWS::IAM::Policy was modelled as inline: delete the
            // customer-managed policy it was persisted as.
            deleteLegacyManagedPolicy(resource);
            return;
        }
        String policyName = resource.getPhysicalId();
        // A principal that another AWS::IAM::Policy of the stack put the name on, with the document it holds now, is
        // the one a stack update moved the principal to: that policy is not this resource's to take off.
        List<Map<String, String>> peerAttributes = CfnWrittenPolicy.attributesOf(peers);
        InlinePolicyAccess roles = policyAccess("Role", policyName);
        InlinePolicyAccess users = policyAccess("User", policyName);
        InlinePolicyAccess groups = policyAccess("Group", policyName);
        detachInline(resource.getAttributes().get("InlineRoleTargets"), name -> {
            if (!claimedByPeer(roles, name, peerAttributes)) {
                iam.deleteRolePolicy(name, policyName);
            }
        });
        detachInline(resource.getAttributes().get("InlineUserTargets"), name -> {
            if (!claimedByPeer(users, name, peerAttributes)) {
                iam.deleteUserPolicy(name, policyName);
            }
        });
        detachInline(resource.getAttributes().get("InlineGroupTargets"), name -> {
            if (!claimedByPeer(groups, name, peerAttributes)) {
                iam.deleteGroupPolicy(name, policyName);
            }
        });
    }

    /** The physical ID is the policy's name alone. Whose policy a principal has is told by the claims. */
    @Override
    public boolean isSameEntity(StackResource one, StackResource other) {
        return false;
    }

    /** The key a policy resource claims a principal's inline policy by: the kind, the principal and the name. */
    private static String claimKey(String kind, String principal, String policyName) {
        return CfnWrittenPolicy.inlinePolicyKey(kind, principal, policyName);
    }

    /**
     * Whether another policy resource of the stack ({@code peers}, the attributes of the others) wrote the document
     * the principal holds under the name now. A principal with no policy of that name has nothing to leave.
     */
    private boolean claimedByPeer(InlinePolicyAccess access, String principal,
                                  Collection<Map<String, String>> peers) {
        boolean claimedByAPeer = documentPeerWrote(access, principal, peers).isPresent();
        if (claimedByAPeer) {
            LOG.debugv("{0} {1} holds inline policy {2} that another resource of the stack wrote, left as it is",
                    access.kind(), principal, access.name());
        }
        return claimedByAPeer;
    }

    /** The document the principal holds under the name when another resource of the stack ({@code peers}) wrote it. */
    private Optional<String> documentPeerWrote(InlinePolicyAccess access, String principal,
                                               Collection<Map<String, String>> peers) {
        Set<String> claimed = CfnWrittenPolicy.claimed(peers, claimKey(access.kind(), principal, access.name()));
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        return access.document().apply(principal).filter(document -> CfnWrittenPolicy.holdsClaimed(claimed, document));
    }

    /** Records that the resource put {@code document} under {@code policyName} on each principal it holds. */
    private static void claimInlinePolicyTargets(StackResource resource, String policyName, List<String> roleTargets,
                                                 List<String> userTargets, List<String> groupTargets,
                                                 String document) {
        List<String> keys = new ArrayList<>();
        roleTargets.forEach(principal -> keys.add(claimKey("Role", principal, policyName)));
        userTargets.forEach(principal -> keys.add(claimKey("User", principal, policyName)));
        groupTargets.forEach(principal -> keys.add(claimKey("Group", principal, policyName)));
        CfnWrittenPolicy.claim(resource.getAttributes(), keys, document);
    }

    private static boolean hasPrincipals(JsonNode props, String propName) {
        JsonNode node = props == null ? null : props.get(propName);
        return node != null && node.isArray() && !node.isEmpty();
    }

    /** {@code document} reads the policy a principal holds under the name, empty when it has none. */
    private record InlinePolicyAccess(String kind, String name, BiConsumer<String, String> write,
                                      BiFunction<String, String, InlinePolicyChange> update,
                                      Function<String, InlinePolicyChange> remove,
                                      Function<String, Optional<String>> document) {}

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
                    principal -> iam.getRolePolicyDocument(principal, name));
            case "User" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iam.putUserPolicy(principal, name, document),
                    (principal, document) -> iam.putUserPolicyWithRollback(principal, name, document),
                    principal -> iam.deleteUserPolicyWithRollback(principal, name),
                    principal -> iam.getUserPolicyDocument(principal, name));
            case "Group" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iam.putGroupPolicy(principal, name, document),
                    (principal, document) -> iam.putGroupPolicyWithRollback(principal, name, document),
                    principal -> iam.deleteGroupPolicyWithRollback(principal, name),
                    principal -> iam.getGroupPolicyDocument(principal, name));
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

    /**
     * Puts the document on each target. An update keeps what each held, to put back. A create has no such record, so
     * the document another resource of the stack ({@code peers}) wrote to a target is added to
     * {@code overwrittenPolicies} as the create replaces it.
     */
    private void putInlinePolicy(List<String> targets, List<String> successfulTargets,
                                 String document, InlinePolicyAccess access,
                                 boolean updating, List<InlinePolicyUndo> writtenPolicies,
                                 Collection<Map<String, String>> peers, List<InlinePolicyUndo> overwrittenPolicies) {
        for (String name : targets) {
            if (updating) {
                InlinePolicyChange change = access.update().apply(name, document);
                writtenPolicies.add(new InlinePolicyUndo(access, name, change));
            } else {
                Optional<String> peerDocument = documentPeerWrote(access, name, peers);
                access.write().accept(name, document);
                peerDocument.ifPresent(previous -> overwrittenPolicies.add(
                        new InlinePolicyUndo(access, name, new InlinePolicyChange(previous, null, 0, () -> { }))));
            }
            successfulTargets.add(name);
        }
    }

    private void removeRenamedInlinePolicies(String previousTargets, List<String> desiredTargets,
                                             InlinePolicyAccess access, Collection<Map<String, String>> peers,
                                             List<InlinePolicyUndo> removedPolicies) {
        Set<String> retainedTargets = new HashSet<>(desiredTargets);
        detachInline(previousTargets, name -> {
            if (retainedTargets.contains(name) && !claimedByPeer(access, name, peers)) {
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

    private void rollbackInlinePolicyUpdate(StackResource resource, RuntimeException failure, String document,
                                            Map<String, String> previousAttributes,
                                            List<InlinePolicyUndo> writtenPolicies,
                                            List<InlinePolicyUndo> removedPolicies) {
        Leftovers leftovers = new Leftovers();
        // Undo puts first so restored old names do not compete with this attempt's new names for quota.
        List<InlinePolicyUndo> rollback = new ArrayList<>(writtenPolicies.reversed());
        rollback.addAll(removedPolicies.reversed());
        List<InlinePolicyUndo> refused = new ArrayList<>();
        boolean restored = true;
        for (InlinePolicyUndo undo : rollback) {
            String description = "restore inline policy " + undo.access().name() + " on " + undo.principal();
            if (!CfnRollback.attemptIamCleanup(failure, description, undo::restore)) {
                restored = false;
                Throwable[] cleanupFailures = failure.getSuppressed();
                if (writtenSince(cleanupFailures[cleanupFailures.length - 1])) {
                    refused.add(undo);
                } else if (undo.change().previousDocument() == null) {
                    leftovers.add(undo.access().kind(), undo.principal(), undo.access().name());
                }
            }
        }
        if (!restored && !isIamManagedPolicyArn(resource.getPhysicalId())) {
            saveSnapshot(resource, resource.getPhysicalId(), previousAttributes, document, writtenPolicies,
                    removedPolicies, refused);
        }
        recordPendingInlineCleanup(resource, leftovers);
        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        if (restored) {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
        } else {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                    "Could not restore inline policies after failed update: " + failure.getMessage());
        }
    }

    /** The principals an undo could not take a policy off that the update added: they all hold the update's name. */
    private static final class Leftovers {
        private final Map<String, List<String>> principals = new HashMap<>();
        private String policyName;

        void add(String kind, String principal, String name) {
            principals.computeIfAbsent(kind, key -> new ArrayList<>()).add(principal);
            policyName = name;
        }

        String of(String kind) {
            return String.join("\n", principals.getOrDefault(kind, List.of()));
        }
    }

    private static void recordPendingInlineCleanup(StackResource resource, Leftovers leftovers) {
        if (leftovers.policyName == null) {
            return;
        }
        resource.getAttributes().put(INLINE_CLEANUP_POLICY_NAME_ATTR, leftovers.policyName);
        resource.getAttributes().put(INLINE_CLEANUP_ROLE_TARGETS_ATTR, leftovers.of("Role"));
        resource.getAttributes().put(INLINE_CLEANUP_USER_TARGETS_ATTR, leftovers.of("User"));
        resource.getAttributes().put(INLINE_CLEANUP_GROUP_TARGETS_ATTR, leftovers.of("Group"));
    }

    private static void forgetPendingInlineCleanup(StackResource resource) {
        resource.getAttributes().remove(INLINE_CLEANUP_POLICY_NAME_ATTR);
        resource.getAttributes().remove(INLINE_CLEANUP_ROLE_TARGETS_ATTR);
        resource.getAttributes().remove(INLINE_CLEANUP_USER_TARGETS_ATTR);
        resource.getAttributes().remove(INLINE_CLEANUP_GROUP_TARGETS_ATTR);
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
        forgetPendingInlineCleanup(resource);
    }

    private void deleteRemovedInlinePolicies(String previousTargets, List<String> currentTargets,
                                             String previousPolicyName, InlinePolicyAccess access,
                                             Collection<Map<String, String>> peers,
                                             List<InlinePolicyUndo> removedPolicies) {
        if (previousPolicyName == null) {
            return;
        }
        Set<String> retainedTargets = new HashSet<>(currentTargets);
        detachInline(previousTargets, name -> {
            if (!retainedTargets.contains(name) && !claimedByPeer(access, name, peers)) {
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
                String undo = "reattach legacy policy " + policyArn + " to role " + roleName;
                if (!CfnRollback.attemptIamCleanup(failure, undo, () -> iam.attachRolePolicy(roleName, policyArn))) {
                    Throwable[] undoFailures = failure.getSuppressed();
                    resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "Could not " + undo
                            + " after a failed update: " + undoFailures[undoFailures.length - 1].getMessage());
                }
            }
            throw failure;
        }
    }

    private void deleteLegacyManagedPolicy(StackResource resource) {
        IamManagedPolicyDeletes.detachAndDeletePolicy(iam, resource);
    }
}
