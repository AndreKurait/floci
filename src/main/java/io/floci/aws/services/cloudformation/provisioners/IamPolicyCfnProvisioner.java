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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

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
 * policy off a principal unless another resource of the stack puts a policy of that {@code PolicyName} on the
 * principal. A stack update that moves a principal to a new resource of the same {@code PolicyName} writes the new
 * one first, and the delete of the old resource must not take it off again.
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
            "InlineGroupTargets", CfnRollback.ROLLBACK_OWNED_ATTR, CfnWrittenPolicy.CLAIMS_ATTR,
            CfnRollback.STABLE_POLICIES_ATTR);
    /**
     * What a create overwrote: what a principal had under the name, none too, that another resource of the stack has a
     * policy for, as the entries of {@link #snapshotEntry}. The rollback of the create puts them back.
     */
    private static final String TAKEOVER_ATTR = "__FlociInlineTakeover";
    private static final String INLINE_CLEANUP_POLICY_NAME_ATTR = "__FlociInlineCleanupPolicyName";
    private static final String INLINE_CLEANUP_ROLE_TARGETS_ATTR = "__FlociInlineCleanupRoleTargets";
    private static final String INLINE_CLEANUP_USER_TARGETS_ATTR = "__FlociInlineCleanupUserTargets";
    private static final String INLINE_CLEANUP_GROUP_TARGETS_ATTR = "__FlociInlineCleanupGroupTargets";

    private final CfnIam iamService;

    @Inject
    public IamPolicyCfnProvisioner(CfnIam iamService) {
        this.iamService = iamService;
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
        ArrayNode overwrittenPolicies = MAPPER.createArrayNode();
        PolicyWrites writes = new PolicyWrites(r, ctx, peers);
        try {
            List<String> desiredRoles = resolveInlineTargets(props, "Roles", engine);
            List<String> desiredUsers = resolveInlineTargets(props, "Users", engine);
            List<String> desiredGroups = resolveInlineTargets(props, "Groups", engine);
            cleanupPendingInlinePolicies(r);
            if (!legacyManagedPolicy && previousPolicyName != null && !previousPolicyName.equals(name)) {
                removeRenamedInlinePolicies(previousRoleTargets, desiredRoles,
                        policyAccess("Role", previousPolicyName), writes, removedPolicies);
                removeRenamedInlinePolicies(previousUserTargets, desiredUsers,
                        policyAccess("User", previousPolicyName), writes, removedPolicies);
                removeRenamedInlinePolicies(previousGroupTargets, desiredGroups,
                        policyAccess("Group", previousPolicyName), writes, removedPolicies);
            }
            putInlinePolicy(desiredRoles, roleTargets, doc, policyAccess("Role", name),
                    writes, writtenPolicies, overwrittenPolicies);
            putInlinePolicy(desiredUsers, userTargets, doc, policyAccess("User", name),
                    writes, writtenPolicies, overwrittenPolicies);
            putInlinePolicy(desiredGroups, groupTargets, doc, policyAccess("Group", name),
                    writes, writtenPolicies, overwrittenPolicies);

            if (legacyManagedPolicy) {
                migrateLegacyManagedPolicy(r);
            } else {
                deleteRemovedInlinePolicies(previousRoleTargets, roleTargets, previousPolicyName,
                        policyAccess("Role", previousPolicyName), writes, removedPolicies);
                deleteRemovedInlinePolicies(previousUserTargets, userTargets, previousPolicyName,
                        policyAccess("User", previousPolicyName), writes, removedPolicies);
                deleteRemovedInlinePolicies(previousGroupTargets, groupTargets, previousPolicyName,
                        policyAccess("Group", previousPolicyName), writes, removedPolicies);
            }
        } catch (RuntimeException failure) {
            if (previousPolicyName == null) {
                r.setPhysicalId(policyName);
                recordInlinePolicyTargets(r, roleTargets, userTargets, groupTargets);
                claimInlinePolicyTargets(r, name, roleTargets, userTargets, groupTargets, doc);
                recordOverwrittenPolicies(r, overwrittenPolicies);
            } else {
                rollbackInlinePolicyUpdate(r, failure, previousAttributes, writtenPolicies, removedPolicies);
            }
            throw failure;
        }

        r.setPhysicalId(policyName);
        r.getAttributes().remove("Arn");
        recordInlinePolicyTargets(r, roleTargets, userTargets, groupTargets);
        claimInlinePolicyTargets(r, name, roleTargets, userTargets, groupTargets, doc);
        recordOverwrittenPolicies(r, overwrittenPolicies);
        if (previousPolicyName != null && !legacyManagedPolicy) {
            saveSnapshot(r, previousPolicyName, previousAttributes, writtenPolicies, removedPolicies, List.of());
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
        resource.getAttributes().remove(CfnRollback.STABLE_POLICIES_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts back what a principal had that another resource of the stack has a policy of the name for, none too, when
     * this resource's create overwrote it and is now rolled back. The delete that follows leaves such a principal the
     * policy it has. One that holds something other than what the create wrote is left to that delete. A restore that
     * fails stays recorded for the retry, after the others were tried. False: the resource is deleted for the rest.
     */
    @Override
    public boolean undoTakeover(StackResource resource, String region, Collection<StackResource> peers) {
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
                String key = claimKey(kind, principal, CfnRollback.snapshotText(entry, "policy"));
                if (CfnStablePolicies.isStillToPutBack(entry, key, peers) && holdsWhatTheResourceWrote(resource, kind,
                        principal, CfnRollback.snapshotText(entry, "policy"))) {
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
    public boolean undoTakeover(StackResource resource, String region) {
        return undoTakeover(resource, region, List.of());
    }

    @Override
    public String takeoverRecord() {
        return TAKEOVER_ATTR;
    }

    /** False: the resource is deleted, for the principals that it alone has a policy of the name for. */
    @Override
    public boolean putBackStableState(StackResource resource, String region, Collection<StackResource> peers) {
        Set<String> done = CfnStablePolicies.putBack(resource, peers,
                kept -> accessOf(kept).document().apply(kept.target()).orElse(null),
                kept -> restoreEntry(accessOf(kept).kind(), kept.target(), accessOf(kept).name(), kept.policy()))
                .stream().map(kept -> {
                    dropTarget(resource, accessOf(kept).kind(), kept.target());
                    return kept.key();
                }).collect(Collectors.toSet());
        JsonNode overwritten = CfnRollback.updateSnapshot(resource, TAKEOVER_ATTR);
        if (overwritten != null) {
            ArrayNode left = MAPPER.createArrayNode();
            overwritten.valueStream().filter(entry -> !done.contains(claimKey(CfnRollback.snapshotText(entry, "kind"),
                    CfnRollback.snapshotText(entry, "principal"), CfnRollback.snapshotText(entry, "policy"))))
                    .forEach(left::add);
            resource.getAttributes().put(TAKEOVER_ATTR, left.toString());
        }
        return false;
    }

    /** The policy that a {@link #claimKey} names. */
    private InlinePolicyAccess accessOf(CfnStablePolicies.Kept kept) {
        String[] parts = kept.key().split(":", 4);
        return policyAccess(parts[1], parts[3]);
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

    private static void recordOverwrittenPolicies(StackResource r, ArrayNode overwritten) {
        if (!overwritten.isEmpty()) {
            r.getAttributes().put(TAKEOVER_ATTR, overwritten.toString());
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
                    iamService.undoInlinePolicyChange(kind, principal, policyName, change);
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
                case "Role" -> iamService.restoreRolePolicy(principal, policyName, previousDocument);
                case "User" -> iamService.restoreUserPolicy(principal, policyName, previousDocument);
                case "Group" -> iamService.restoreGroupPolicy(principal, policyName, previousDocument);
                default -> throw new IllegalArgumentException(kind);
            }
            return;
        }
        try {
            switch (kind) {
                case "Role" -> iamService.deleteRolePolicy(principal, policyName);
                case "User" -> iamService.deleteUserPolicy(principal, policyName);
                case "Group" -> iamService.deleteGroupPolicy(principal, policyName);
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
                                     List<InlinePolicyUndo> written, List<InlinePolicyUndo> removed,
                                     List<InlinePolicyUndo> refused) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("priorId", priorPhysicalId);
        ObjectNode attributes = snapshot.putObject("attributes");
        previousAttributes.forEach(attributes::put);
        ArrayNode writtenEntries = snapshot.putArray("written");
        written.forEach(undo -> changeEntry(writtenEntries, undo, refused.contains(undo)));
        ArrayNode removedEntries = snapshot.putArray("removed");
        removed.forEach(undo -> changeEntry(removedEntries, undo, refused.contains(undo)));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
    }

    private static void changeEntry(ArrayNode into, InlinePolicyUndo undo, boolean refused) {
        InlinePolicyChange change = undo.change();
        snapshotEntry(into, undo.access(), undo.principal()).set("change", MAPPER.valueToTree(
                new StoredInlinePolicyChange(change.previousDocument(), undo.after(), change.previousSize(), refused)));
    }

    private static ObjectNode snapshotEntry(ArrayNode into, InlinePolicyAccess access, String principal) {
        return into.addObject()
                .put("kind", access.kind())
                .put("principal", principal)
                .put("policy", access.name());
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
        List<Map<String, String>> peerAttributes = CfnWrittenPolicy.attributesOf(peers);
        boolean off = true;
        for (String kind : List.of("Role", "User", "Group")) {
            off &= takeOffUnlessLastApplied(resource, policyAccess(kind, policyName), peerAttributes);
        }
        if (!off) {
            throw CfnExceptions.lastAppliedPolicy();
        }
    }

    /**
     * Takes the policy off the principals of one kind, unless another resource of the stack ({@code peers}) puts one
     * of its name on them. False where one of these holds the document of {@code resource}, which was put last then.
     */
    private boolean takeOffUnlessLastApplied(StackResource resource, InlinePolicyAccess access,
                                             Collection<Map<String, String>> peers) {
        AtomicBoolean off = new AtomicBoolean(true);
        detachInline(resource.getAttributes().get("Inline" + access.kind() + "Targets"), principal -> {
            if (!CfnWrittenPolicy.clearUnlessLastApplied("inline policy " + access.name() + " of", principal,
                    claimKey(access.kind(), principal, access.name()), resource.getAttributes(), peers,
                    () -> access.document().apply(principal).orElse(null),
                    () -> restoreEntry(access.kind(), principal, access.name(), null))) {
                off.set(false);
            }
        });
        return off.get();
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
     * Whether another policy resource of the stack ({@code peers}, the attributes of the others) puts a policy of the
     * name on the principal, which then keeps the one it has when this resource drops the principal or the name.
     */
    private static boolean claimedByPeer(InlinePolicyAccess access, String principal,
                                         Collection<Map<String, String>> peers) {
        boolean claimedByAPeer = CfnWrittenPolicy.isClaimed(peers, claimKey(access.kind(), principal, access.name()));
        if (claimedByAPeer) {
            LOG.debugv("{0} {1} keeps its inline policy {2}, as another resource of the stack has one for it",
                    access.kind(), principal, access.name());
        }
        return claimedByAPeer;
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

    /** What a write or removal of {@code resource} goes by. {@code peers} are the attributes of the others. */
    private record PolicyWrites(StackResource resource, ProvisionContext ctx, Collection<Map<String, String>> peers) {
    }

    /** {@code after} is the document the change put, null where it took the policy off. */
    private record InlinePolicyUndo(InlinePolicyAccess access, String principal, InlinePolicyChange change,
                                    String after) {
        void restore() {
            change.rollback().run();
        }
    }

    private InlinePolicyAccess policyAccess(String kind, String name) {
        return switch (kind) {
            case "Role" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iamService.putRolePolicy(principal, name, document),
                    (principal, document) -> iamService.putRolePolicyWithRollback(principal, name, document),
                    principal -> iamService.deleteRolePolicyWithRollback(principal, name),
                    principal -> iamService.getRolePolicyDocument(principal, name));
            case "User" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iamService.putUserPolicy(principal, name, document),
                    (principal, document) -> iamService.putUserPolicyWithRollback(principal, name, document),
                    principal -> iamService.deleteUserPolicyWithRollback(principal, name),
                    principal -> iamService.getUserPolicyDocument(principal, name));
            case "Group" -> new InlinePolicyAccess(kind, name,
                    (principal, document) -> iamService.putGroupPolicy(principal, name, document),
                    (principal, document) -> iamService.putGroupPolicyWithRollback(principal, name, document),
                    principal -> iamService.deleteGroupPolicyWithRollback(principal, name),
                    principal -> iamService.getGroupPolicyDocument(principal, name));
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
     * what a target held that another resource of the stack has a policy of the name for is added to
     * {@code overwrittenPolicies} as the create replaces it.
     */
    private void putInlinePolicy(List<String> targets, List<String> successfulTargets,
                                 String document, InlinePolicyAccess access, PolicyWrites writes,
                                 List<InlinePolicyUndo> writtenPolicies, ArrayNode overwrittenPolicies) {
        StackResource r = writes.resource();
        Map<String, String> given = CfnStablePolicies.toWrite(r, targets,
                name -> claimKey(access.kind(), name, access.name()), document, writes.peers(), writes.ctx());
        for (String name : targets) {
            String key = claimKey(access.kind(), name, access.name());
            if (writes.ctx().isUpdate()) {
                String after = given.get(name);
                if (after != null || given.containsKey(name) && access.document().apply(name).isPresent()) {
                    keepStable(access, name, writes);
                    InlinePolicyChange change = after == null ? access.remove().apply(name)
                            : access.update().apply(name, after);
                    writtenPolicies.add(new InlinePolicyUndo(access, name, change, after));
                    CfnStablePolicies.wrote(r, key, after);
                }
            } else {
                ObjectNode found = null;
                if (CfnWrittenPolicy.isClaimed(writes.peers(), key)) {
                    String held = access.document().apply(name).orElse(null);
                    found = CfnStablePolicies.found(r, key, held, writes.peers());
                    CfnStablePolicies.keep(r, key, name, held, writes.peers());
                }
                access.write().accept(name, document);
                CfnStablePolicies.wrote(r, key, document);
                if (found != null) {
                    snapshotEntry(overwrittenPolicies, access, name).setAll(found);
                }
            }
            successfulTargets.add(name);
        }
    }

    /** Has the resource keep what the principal has under the name before the first failed update changes it. */
    private static void keepStable(InlinePolicyAccess access, String principal, PolicyWrites writes) {
        if (!CfnStablePolicies.goesBack(writes.ctx())) {
            CfnStablePolicies.keep(writes.resource(), claimKey(access.kind(), principal, access.name()), principal,
                    access.document().apply(principal).orElse(null), writes.peers());
        }
    }

    private void removeRenamedInlinePolicies(String previousTargets, List<String> desiredTargets,
                                             InlinePolicyAccess access, PolicyWrites writes,
                                             List<InlinePolicyUndo> removedPolicies) {
        Set<String> retainedTargets = new HashSet<>(desiredTargets);
        detachInline(previousTargets, name -> {
            if (retainedTargets.contains(name)) {
                removeInlinePolicy(access, name, writes, removedPolicies);
            }
        });
    }

    /**
     * Takes off the policy of a principal or a name that the resource drops, unless another resource has one for it.
     * As RollbackStack takes the resource back, the principal gets what it had when the stack was last stable.
     */
    private static void removeInlinePolicy(InlinePolicyAccess access, String principal, PolicyWrites writes,
                                           List<InlinePolicyUndo> removedPolicies) {
        String key = claimKey(access.kind(), principal, access.name());
        Optional<CfnStablePolicies.Kept> kept =
                CfnStablePolicies.toLeave(writes.resource(), key, writes.peers(), writes.ctx());
        String after = kept.map(CfnStablePolicies.Kept::policy).orElse(null);
        keepStable(access, principal, writes);
        if (after != null) {
            removedPolicies.add(
                    new InlinePolicyUndo(access, principal, access.update().apply(principal, after), after));
        } else if (kept.isPresent() || !claimedByPeer(access, principal, writes.peers())) {
            removedPolicies.add(new InlinePolicyUndo(access, principal, access.remove().apply(principal), null));
        }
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
            saveSnapshot(resource, resource.getPhysicalId(), previousAttributes, writtenPolicies, removedPolicies,
                    refused);
        }
        String stable = previousAttributes.get(CfnRollback.STABLE_POLICIES_ATTR);
        if (stable == null) {
            resource.getAttributes().remove(CfnRollback.STABLE_POLICIES_ATTR);
        } else {
            resource.getAttributes().put(CfnRollback.STABLE_POLICIES_ATTR, stable);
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
                principal -> iamService.deleteRolePolicy(principal, policyName));
        detachInline(resource.getAttributes().get(INLINE_CLEANUP_USER_TARGETS_ATTR),
                principal -> iamService.deleteUserPolicy(principal, policyName));
        detachInline(resource.getAttributes().get(INLINE_CLEANUP_GROUP_TARGETS_ATTR),
                principal -> iamService.deleteGroupPolicy(principal, policyName));
        forgetPendingInlineCleanup(resource);
    }

    private void deleteRemovedInlinePolicies(String previousTargets, List<String> currentTargets,
                                             String previousPolicyName, InlinePolicyAccess access,
                                             PolicyWrites writes, List<InlinePolicyUndo> removedPolicies) {
        if (previousPolicyName == null) {
            return;
        }
        Set<String> retainedTargets = new HashSet<>(currentTargets);
        detachInline(previousTargets, name -> {
            if (!retainedTargets.contains(name)) {
                removeInlinePolicy(access, name, writes, removedPolicies);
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
            for (String roleName : IamManagedPolicyDeletes.roleTargets(iamService, resource)) {
                try {
                    iamService.detachRolePolicy(roleName, policyArn);
                    detachedRoles.add(roleName);
                } catch (AwsException e) {
                    if (!"NoSuchEntity".equals(e.getErrorCode())) {
                        throw e;
                    }
                }
            }
            IamManagedPolicyDeletes.deletePolicyTolerating(iamService, policyArn);
        } catch (RuntimeException failure) {
            Collections.reverse(detachedRoles);
            for (String roleName : detachedRoles) {
                String undo = "reattach legacy policy " + policyArn + " to role " + roleName;
                if (!CfnRollback.attemptIamCleanup(failure, undo,
                        () -> iamService.attachRolePolicy(roleName, policyArn))) {
                    Throwable[] undoFailures = failure.getSuppressed();
                    resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "Could not " + undo
                            + " after a failed update: " + undoFailures[undoFailures.length - 1].getMessage());
                }
            }
            throw failure;
        }
    }

    private void deleteLegacyManagedPolicy(StackResource resource) {
        IamManagedPolicyDeletes.detachAndDeletePolicy(iamService, resource);
    }
}
