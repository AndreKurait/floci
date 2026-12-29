package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.CreateAccountStatus;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationPolicy;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for AWS Organizations: {@code AWS::Organizations::Organization},
 * {@code OrganizationalUnit}, {@code Account}, {@code Policy} and {@code ResourcePolicy}.
 *
 * <p>Attribute names come from the registry schemas in
 * {@code aws-cloudformation-resource-providers-organizations} ({@code readOnlyProperties}), so
 * {@code Fn::GetAtt} resolves the same keys AWS publishes.
 */
@ApplicationScoped
public class OrganizationsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(OrganizationsCfnProvisioner.class);

    private static final String ORGANIZATION = "AWS::Organizations::Organization";
    private static final String ORGANIZATIONAL_UNIT = "AWS::Organizations::OrganizationalUnit";
    private static final String ACCOUNT = "AWS::Organizations::Account";
    private static final String POLICY = "AWS::Organizations::Policy";
    private static final String RESOURCE_POLICY = "AWS::Organizations::ResourcePolicy";
    private static final String ATTACH = "organizations:AttachPolicy";
    private static final String DETACH = "organizations:DetachPolicy";
    private static final String SNAPSHOT = CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR;
    /** The tag keys the last deployment gave the resource, as {@link Ec2Tags#recordKeys} writes them. */
    private static final String TAG_KEYS = "__FlociOrganizationsTagKeys";
    /**
     * The targets the last deployment of a policy names, by the ID of the policy: the ones the stack takes it off again.
     * Beside the resource's own policy it holds each one the resource still owes a delete.
     */
    private static final String TEMPLATE_TARGETS = "__FlociOrganizationsPolicyTargets";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final OrganizationsService organizationsService;
    private final RegionResolver regionResolver;

    @Inject
    public OrganizationsCfnProvisioner(OrganizationsService organizationsService, RegionResolver regionResolver) {
        this.organizationsService = organizationsService;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ORGANIZATION, ORGANIZATIONAL_UNIT, ACCOUNT, POLICY, RESOURCE_POLICY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case ORGANIZATION -> provisionOrganization(r, props, ctx);
            case ORGANIZATIONAL_UNIT -> provisionOrganizationalUnit(r, props, ctx);
            case ACCOUNT -> provisionAccount(r, props, ctx);
            case POLICY -> provisionPolicy(r, props, ctx);
            case RESOURCE_POLICY -> provisionResourcePolicy(r, props, ctx);
            default -> throw new IllegalStateException(
                    "OrganizationsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        delete(resourceType, physicalId, List.of());
    }

    @Override
    public void delete(StackResource resource, String region) {
        deleter(resource).delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    /** Deletes the resource, or what it owes a delete, taking a policy off the targets its template gave it. */
    private ReplacementCleanup.Deleter deleter(StackResource resource) {
        return (type, physicalId, region) -> delete(type, physicalId,
                texts(recordedTargets(resource).path(physicalId)));
    }

    /**
     * @param templateTargets the targets a policy is taken off first. As on AWS, one that is attached to another target
     *                        stays there and is not deleted.
     */
    private void delete(String resourceType, String physicalId, List<String> templateTargets) {
        String owner = organizationsService.findManagementAccountForResource(physicalId).orElse(null);
        String caller = regionResolver.getAccountId();
        // DeleteOrganization and DeleteResourcePolicy name no resource, so the id of another organization would
        // delete the caller's own. A member of an organization is refused below.
        if (owner == null || !owner.equals(caller) && organizationsService.isManagementAccount(caller)) {
            LOG.debugv("The organization of {0} has no {1} {2}; treating it as already deleted",
                    caller, resourceType, physicalId);
            return;
        }
        try {
            switch (resourceType) {
                case ORGANIZATION -> organizationsService.deleteOrganization(caller);
                case ORGANIZATIONAL_UNIT -> organizationsService.deleteOrganizationalUnit(caller, physicalId);
                case ACCOUNT -> organizationsService.removeAccountFromOrganization(caller, physicalId);
                case POLICY -> deletePolicy(caller, physicalId, templateTargets);
                case RESOURCE_POLICY -> organizationsService.deleteResourcePolicy(caller);
                default -> LOG.debugv("No Organizations delete for {0}", resourceType);
            }
        } catch (AwsException e) {
            // Deleting something already gone is tolerated; anything else is a real failure.
            if (!isNotFound(e)) {
                throw e;
            }
            LOG.debugv(e, "{0} {1} was already deleted", resourceType, physicalId);
        }
    }

    // ──────────────────────────── Organization ────────────────────────────

    private void provisionOrganization(StackResource r, JsonNode props, ProvisionContext ctx) {
        Organization organization;
        if (r.getPhysicalId() != null) {
            refuseFeatureSetChange(ctx.changes(ORGANIZATION, props), ctx);
            organization = organizationsService.describeOrganization(ctx.accountId());
        } else {
            organization = organizationsService.createOrganization(ctx.accountId(),
                    ctx.resolveOptional(props, "FeatureSet"));
        }

        // AWS documents Organization as a special case: Ref returns the management account id,
        // not the organization id. Fn::GetAtt Org.Id below still returns the organization id.
        r.setPhysicalId(organization.getMasterAccountId());
        r.getAttributes().put("Id", organization.getId());
        r.getAttributes().put("Arn", organization.getArn());
        r.getAttributes().put("ManagementAccountArn", organization.getMasterAccountArn());
        r.getAttributes().put("ManagementAccountId", organization.getMasterAccountId());
        r.getAttributes().put("ManagementAccountEmail", organization.getMasterAccountEmail());
        r.getAttributes().put("RootId", organization.getRoot().getId());
    }

    /**
     * {@code FeatureSet} is the one property an organization has, and AWS's handler fails an update that changes it
     * either way, so no update changes an organization. Without the previous template there is nothing to compare with.
     */
    private static void refuseFeatureSetChange(PropertyChanges changes, ProvisionContext ctx) {
        PropertyChanges.PropertyChange change = changes.byName().get("FeatureSet");
        if (ctx.priorProperties() != null && change != null
                && !featureSet(ctx.replacementEngine(), change.prior())
                .equals(featureSet(ctx.engine(), change.current()))) {
            throw new AwsException("ValidationError",
                    "Update between ALL and CONSOLIDATED_BILLING feature set mode is not supported.", 400);
        }
    }

    /** The feature set a template asks for, {@code ALL} when it names none. */
    private static String featureSet(CloudFormationTemplateEngine engine, JsonNode value) {
        return value == null ? "ALL" : Objects.requireNonNullElse(engine.resolve(value), "ALL");
    }

    // ──────────────────────────── Organizational unit ────────────────────────────

    private void provisionOrganizationalUnit(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        String parentId = ctx.resolveOptional(props, "ParentId");
        Map<String, String> tags = resolveTags(props, ctx);

        ReplacementCleanup.endRollbackRetry(r);
        OrganizationalUnit unit;
        PropertyChanges changes = ctx.changes(ORGANIZATIONAL_UNIT, props);
        boolean replaces = r.getPhysicalId() != null && changes.requiresReplacement();
        if (r.getPhysicalId() != null && !replaces) {
            String caller = ctx.accountId();
            String id = r.getPhysicalId();
            Map<String, String> wantedTags = wantedTags(r, tags, changes, ctx);
            unit = organizationsService.describeOrganizationalUnit(caller, id);
            ObjectNode snapshot = snapshot(r, ctx, id, wantedTags).put("name", unit.getName());
            updateInPlace(r, ctx, snapshot, () -> {
                if (!ctx.leaves(ORGANIZATIONAL_UNIT, props, "Name")) {
                    organizationsService.updateOrganizationalUnit(caller, id, name);
                }
                replaceTags(r, ctx, id, wantedTags);
            });
        } else {
            // No call moves a unit, so another ParentId makes a new one. The unit it replaces is deleted when the
            // stack update is through, and only when nothing is in it any more.
            unit = organizationsService.createOrganizationalUnit(ctx.accountId(), parentId, name, tags);
            // The OU is real once createOrganizationalUnit returns, so mark it stack-owned before
            // the Path lookup below gets a chance to throw. CloudFormationService only deletes a
            // CREATE_FAILED resource that is both marked owned and carries a physical id.
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }

        r.setPhysicalId(unit.getId());
        // The stack goes back to the previous unit when an update fails here, so its replacement is removed here, too,
        // and one that the update changed is put back.
        CfnRollback.guarded(r, ctx, replaces, () -> delete(r, ctx.region()), () -> restore(r), () -> {
            r.getAttributes().put("Id", unit.getId());
            r.getAttributes().put("Arn", unit.getArn());
            r.getAttributes().put("Path", organizationsService.organizationPath(ctx.accountId(), unit.getId()));
        });
        recordTags(r, tags);
    }

    // ──────────────────────────── Account ────────────────────────────

    private void provisionAccount(StackResource r, JsonNode props, ProvisionContext ctx) {
        String accountName = ctx.resolveOptional(props, "AccountName");
        String email = ctx.resolveOptional(props, "Email");
        Map<String, String> tags = resolveTags(props, ctx);
        // ParentIds is a list in the schema but AWS accepts at most one entry.
        List<String> parentIds = ctx.resolveStringList(props, "ParentIds");
        String desiredParent = parentIds.isEmpty() ? null : parentIds.get(0);

        OrganizationAccount account;
        if (r.getPhysicalId() != null) {
            PropertyChanges changes = ctx.changes(ACCOUNT, props);
            refuseFixedAccountSettings(changes, ctx.priorProperties() != null);
            account = organizationsService.describeAccount(ctx.accountId(), r.getPhysicalId());
            // ParentIds the template no longer declares are not left as they were: the account goes to the
            // root, the parent a template without them gets. Never declared, they are not touched.
            Map<String, String> wantedTags = wantedTags(r, tags, changes, ctx);
            String wantedParent = ctx.leaves(ACCOUNT, props, "ParentIds") ? null
                    : desiredParent != null ? desiredParent
                    : changed(changes, "ParentIds")
                    ? organizationsService.describeOrganization(ctx.accountId()).getRoot().getId() : null;
            account = updateAccount(r, ctx, account, wantedParent, wantedTags);
        } else {
            CreateAccountStatus status = organizationsService.createAccount(ctx.accountId(), email, accountName,
                    tags, ctx.resolveOptionalWritten(props, "RoleName"), false);
            if (!"SUCCEEDED".equals(status.getState())) {
                throw new AwsException("ConstraintViolationException",
                        "CreateAccount for " + accountName + " failed: " + status.getFailureReason(), 400);
            }
            // CreateAccount has already made this a real member of the organization, so claim it
            // for the stack before anything else can throw. CloudFormationService only deletes a
            // CREATE_FAILED resource that is both marked owned and carries a physical id, and the
            // move below raises DestinationParentNotFoundException whenever ParentIds names an OU
            // that isn't there — a broken Ref or a stale literal. Recording either marker later
            // would leave the account behind, unmanaged, after the stack reported its rollback.
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            r.setPhysicalId(status.getAccountId());
            account = organizationsService.describeAccount(ctx.accountId(), status.getAccountId());
            if (desiredParent != null && !desiredParent.equals(account.getParentId())) {
                ctx.requireUpdate(r, props);
                requireMove(r, account, desiredParent, ctx);
                organizationsService.moveAccount(
                        ctx.accountId(), account.getId(), account.getParentId(), desiredParent);
                account = organizationsService.describeAccount(ctx.accountId(), account.getId());
            }
        }

        r.getAttributes().put("AccountId", account.getId());
        r.getAttributes().put("Arn", account.getArn());
        r.getAttributes().put("Status", account.getStatus());
        r.getAttributes().put("State", OrganizationsService.accountState(account));
        r.getAttributes().put("JoinedMethod", account.getJoinedMethod());
        if (account.getJoinedTimestamp() != null) {
            r.getAttributes().put("JoinedTimestamp", account.getJoinedTimestamp().toString());
        }
        // Paths is a list in the schema, but an account has exactly one parent and so exactly one
        // path. Attributes are string-valued, and the engine's Fn::Select splits a comma-delimited
        // scalar back into a list, so a one-element list round-trips as itself. Read this after the
        // move above: the path has to name the parent the account actually ended up in.
        String accountId = account.getId();
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r), () -> r.getAttributes().put("Paths",
                organizationsService.organizationPath(ctx.accountId(), accountId)));
        recordTags(r, tags);
    }

    /**
     * Moves a kept account to {@code parent} from the one it is in now and gives it {@code tags} for
     * those of the previous template, each only when it differs; null leaves it as it is. What the account was is
     * recorded first, so a step that fails here, or a later resource that fails the stack update,
     * puts the parent and the tags back. The move changes which service control policies apply to
     * the account, and is made as the management account.
     */
    private OrganizationAccount updateAccount(StackResource r, ProvisionContext ctx, OrganizationAccount account,
                                              String parent, Map<String, String> tags) {
        String caller = ctx.accountId();
        String id = account.getId();
        String previousParent = account.getParentId();
        boolean moves = parent != null && !parent.equals(previousParent);
        boolean retags = tags != null && Ec2Tags.changesOwned(Ec2Tags.ownedKeys(r, TAG_KEYS, ctx), tags,
                organizationsService.listTagsForResource(caller, id));
        if (!moves && !retags) {
            return account;
        }
        if (moves) {
            requireMove(r, account, parent, ctx);
        }
        ObjectNode snapshot = snapshot(r, ctx, id, retags ? tags : null);
        if (moves) {
            snapshot.put("parentId", previousParent);
        }
        updateInPlace(r, ctx, snapshot, () -> {
            if (moves) {
                organizationsService.moveAccount(caller, id, previousParent, parent);
            }
            if (retags) {
                replaceTags(r, ctx, id, tags);
            }
        });
        return moves ? organizationsService.describeAccount(caller, id) : account;
    }

    /** Requires the move of the account to {@code parent}, which names the parent it is in too, as moving it back does. */
    private static void requireMove(StackResource r, OrganizationAccount account, String parent, ProvisionContext ctx) {
        ctx.requireCall(r, "organizations:MoveAccount", MAPPER.createObjectNode().put("AccountId", account.getId())
                .put("SourceParentId", account.getParentId()).put("DestinationParentId", parent));
    }

    /** What {@link #restore} puts back, so far the tags {@link #replaceTags} is about to change to {@code tags}. */
    private ObjectNode snapshot(StackResource r, ProvisionContext ctx, String id, Map<String, String> tags) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("caller", ctx.accountId());
        if (tags != null) {
            Ec2Tags.snapshotOwned(snapshot, Ec2Tags.ownedKeys(r, TAG_KEYS, ctx), tags,
                    organizationsService.listTagsForResource(ctx.accountId(), id), r.getAttributes().get(TAG_KEYS));
        }
        return snapshot;
    }

    /**
     * Runs the {@code steps} of an update with what they change recorded in {@code snapshot} first, so a step that
     * fails, or a later resource that fails the stack update, puts it back.
     */
    private void updateInPlace(StackResource r, ProvisionContext ctx, ObjectNode snapshot, Runnable steps) {
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r), () -> {
            r.getAttributes().put(SNAPSHOT, snapshot.toString());
            steps.run();
        });
    }

    /**
     * Puts back what an update of the resource recorded before it changed it, and spends the snapshot: an account's
     * parent, a unit's name, a policy's settings and targets, a resource policy's content, and the tags of each. Nothing
     * happens for a resource no update changed. The snapshot stays when a step fails, so a ContinueUpdateRollback tries again.
     */
    private void restore(StackResource r) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        String caller = CfnRollback.snapshotText(snapshot, "caller");
        String id = r.getPhysicalId();
        List<Runnable> steps = CfnRollback.takeTagsAlone(snapshot) ? List.of() : switch (r.getResourceType()) {
            case ORGANIZATIONAL_UNIT -> List.of(() -> organizationsService.updateOrganizationalUnit(
                    caller, id, CfnRollback.snapshotText(snapshot, "name")));
            case POLICY -> List.of(
                    () -> organizationsService.updatePolicy(caller, id, CfnRollback.snapshotText(snapshot, "name"),
                            CfnRollback.snapshotText(snapshot, "description"),
                            CfnRollback.snapshotText(snapshot, "content")),
                    () -> restoreTargets(r, caller, id, snapshot));
            case RESOURCE_POLICY -> List.of(() -> organizationsService.putResourcePolicy(
                    caller, CfnRollback.snapshotText(snapshot, "content"), null));
            default -> List.of(() -> restoreParent(caller, id, CfnRollback.snapshotText(snapshot, "parentId")));
        };
        RuntimeException failure = null;
        for (Runnable step : Stream.concat(steps.stream(), Stream.<Runnable>of(
                () -> restoreTags(r, caller, id, snapshot))).toList()) {
            try {
                step.run();
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        r.getAttributes().remove(SNAPSHOT);
    }

    private void restoreParent(String caller, String id, String parentId) {
        if (parentId != null) {
            OrganizationAccount current = organizationsService.describeAccount(caller, id);
            if (!parentId.equals(current.getParentId())) {
                organizationsService.moveAccount(caller, id, current.getParentId(), parentId);
            }
        }
    }

    private void restoreTags(StackResource r, String caller, String id, JsonNode snapshot) {
        if (snapshot.has("tags")) {
            // An older snapshot does not name the keys its update touched: it has every tag the resource had.
            Collection<String> touched = snapshot.has("touched") ? texts(snapshot.get("touched"))
                    : organizationsService.listTagsForResource(caller, id).keySet();
            reconcileTags(caller, id, touched, CfnRollback.snapshotTags(snapshot));
            Ec2Tags.restoreRecord(r, TAG_KEYS, snapshot);
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT, before -> {
            String caller = CfnRollback.snapshotText(before, "caller");
            if (POLICY.equals(resource.getResourceType())) {
                OrganizationPolicy held = organizationsService.describePolicy(caller, resource.getPhysicalId());
                before.put("name", held.getName()).put("content", held.getContent());
                if (before.has("description")) {
                    before.put("description", Objects.requireNonNullElse(held.getDescription(), ""));
                }
            } else if (RESOURCE_POLICY.equals(resource.getResourceType())) {
                before.put("content", organizationsService.describeResourcePolicy(caller).content());
            }
            return before;
        });
    }

    /**
     * A unit or policy an update replaced is the resource again and its replacement is deleted; what an update
     * changed is put back. That is so even when the update that failed was of another resource, and every resource is
     * reported as restored, since one no update changed, as an organization never is, has nothing to restore.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, deleter(resource))) {
            forgetTargets(resource);
        } else {
            restore(resource);
        }
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            resource.getAttributes().remove(SNAPSHOT);
        }
        return ReplacementCleanup.complete(resource, deleter(resource));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        CfnResourceProvisioner.super.clearUpdate(resource);
        forgetTargets(resource);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus()) && resource.getAttributes().containsKey(SNAPSHOT);
    }

    /**
     * Keeps the snapshot of a resource whose own undo did not complete, for a ContinueUpdateRollback, and the targets
     * of a policy the attempt made and could not delete.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT);
        recordedTargets(attempted).properties().stream()
                .filter(policy -> !recordedTargets(previous).has(policy.getKey()))
                .forEach(policy -> recordTargets(previous, policy.getKey(), policy.getValue()));
        forgetTargets(previous);
    }

    /**
     * Whether the resource is a policy from before its targets were recorded. Not one whose delete failed, which the
     * template may no longer have: a recovery fails for that.
     */
    @Override
    public boolean requiresOwnershipRecovery(StackResource resource) {
        return POLICY.equals(resource.getResourceType()) && resource.getPhysicalId() != null
                && !Set.of("DELETE_COMPLETE", "DELETE_FAILED").contains(String.valueOf(resource.getStatus()))
                && !recordedTargets(resource).has(resource.getPhysicalId());
    }

    /**
     * Records the targets the previous template gives a policy. None are recorded when it looks one up outside the
     * stack, which may have changed since: such a policy is deleted once it is attached nowhere.
     */
    @Override
    public void recoverOwnership(StackResource resource, JsonNode properties, ProvisionContext context) {
        try {
            List<String> targets = context.engine().resolveStringList(properties.path("TargetIds"));
            if (targets.stream().noneMatch(CfnDynamicReferences::holdsDynamicReference)) {
                recordTargets(resource, resource.getPhysicalId(), MAPPER.valueToTree(targets));
            }
        } catch (RuntimeException e) {
            LOG.warnv("The targets of policy {0} are not known from its template: {1}", resource.getPhysicalId(),
                    e.getMessage());
        }
    }

    /**
     * No Organizations call changes an account's access role, name or email, so AWS's handler fails an update
     * that changes one. Without the previous template there is nothing to compare with.
     */
    private static void refuseFixedAccountSettings(PropertyChanges changes, boolean priorKnown) {
        if (!priorKnown) {
            return;
        }
        if (changed(changes, "RoleName")) {
            throw new AwsException("ValidationError", "You cannot update IAM role name.", 400);
        }
        if (changed(changes, "AccountName") || changed(changes, "Email")) {
            throw new AwsException("ValidationError", "To modify the account name or account email attributes, you must "
                    + "sign in as the root user and modify the values on the account settings page in the AWS "
                    + "Management Console.", 400);
        }
    }

    private static boolean changed(PropertyChanges changes, String name) {
        PropertyChanges.Kind kind = changes.kindOf(name);
        return kind != null && kind != PropertyChanges.Kind.UNCHANGED;
    }

    // ──────────────────────────── Policy ────────────────────────────

    private void provisionPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        String type = ctx.resolveOptional(props, "Type");
        // As AWS's handler does it: a template without a description gives the policy an empty one.
        String description = Objects.requireNonNullElse(ctx.resolveOptional(props, "Description"), "");
        String content = resolveContent(props, ctx);
        Map<String, String> tags = resolveTags(props, ctx);
        Set<String> desiredTargets = new LinkedHashSet<>(ctx.resolveStringList(props, "TargetIds"));

        ReplacementCleanup.endRollbackRetry(r);
        OrganizationPolicy policy;
        PropertyChanges changes = ctx.changes(POLICY, props);
        boolean replaces = r.getPhysicalId() != null && changes.requiresReplacement();
        boolean made = r.getPhysicalId() == null || replaces;
        if (!made) {
            String caller = ctx.accountId();
            String id = r.getPhysicalId();
            policy = organizationsService.describePolicy(caller, id);
            boolean leavesTargets = ctx.leaves(POLICY, props, "TargetIds");
            TargetChange change = leavesTargets ? TargetChange.NONE
                    : TargetChange.between(templateTargets(r, ctx), desiredTargets, policy.getTargets());
            requireTargets(r, change, ctx);
            Map<String, String> wantedTags = wantedTags(r, tags, changes, ctx);
            ObjectNode snapshot = snapshot(r, ctx, id, wantedTags).put("name", policy.getName())
                    .put("content", policy.getContent())
                    .put("description", Objects.requireNonNullElse(policy.getDescription(), ""));
            change.attached().forEach(snapshot.putArray("attached")::add);
            change.detached().forEach(snapshot.putArray("detached")::add);
            snapshot.set("templateTargets", recordedTargets(r).get(id));
            JsonNode written = ctx.written(POLICY, props);
            updateInPlace(r, ctx, snapshot, () -> {
                // What the update leaves is not written again: it may have been changed outside the stack since.
                organizationsService.updatePolicy(caller, id, ctx.resolveOptional(written, "Name"),
                        ctx.leaves(POLICY, props, "Description") ? null : description, resolveContent(written, ctx));
                replaceTags(r, ctx, id, wantedTags);
                changeTargets(caller, id, change);
            });
            if (!leavesTargets) {
                recordTargets(r, id, MAPPER.valueToTree(desiredTargets));
            }
        } else {
            if (replaces) {
                leaveTargets(r, ctx);
            }
            policy = organizationsService.createPolicy(ctx.accountId(), content, description, name, type, tags);
            // As above: the policy is real once createPolicy returns, so mark it stack-owned before
            // changeTargets gets a chance to throw.
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
        // Same ordering as provisionAccount: the policy already exists once createPolicy returns,
        // so claim the id before changeTargets, whose attach calls can throw.
        r.setPhysicalId(policy.getId());
        if (made) {
            recordTargets(r, policy.getId(), MAPPER.valueToTree(desiredTargets));
            // The stack goes back to the previous policy when an update fails here, so its replacement is removed, too.
            CfnRollback.guarded(r, ctx, replaces, () -> delete(r, ctx.region()), () -> { }, () -> {
                TargetChange change = TargetChange.between(List.of(), desiredTargets, policy.getTargets());
                requireTargets(r, change, ctx);
                changeTargets(ctx.accountId(), policy.getId(), change);
            });
        }

        r.getAttributes().put("Id", policy.getId());
        r.getAttributes().put("Arn", policy.getArn());
        r.getAttributes().put("AwsManaged", String.valueOf(policy.isAwsManaged()));
        recordTags(r, tags);
    }

    /**
     * No call changes the type of a policy, so another {@code Type} makes a new one. The policy it replaces is taken
     * off the targets the previous template gave it and deleted when the stack update is through; taking it off is
     * asked for here, before anything is made. One that is attached elsewhere, too, was attached there outside the
     * template: as on AWS, it stays there and is not deleted.
     */
    private void leaveTargets(StackResource r, ProvisionContext ctx) {
        if ("Retain".equals(ctx.updateReplacePolicy())) {
            return;
        }
        String id = r.getPhysicalId();
        List<String> own = templateTargets(r, ctx);
        attached(ctx.accountId(), id).stream().filter(own::contains)
                .forEach(target -> ctx.requireUpdateCall(r, DETACH, targetRequest(id, target)));
        recordTargets(r, id, MAPPER.valueToTree(own));
    }

    /**
     * What an update does to the targets of a policy: it is attached to the ones the template added and detached from
     * the ones it dropped, each only where that is still to be done. As on AWS, a target in neither or in both
     * templates is left as it is, so what was attached or detached outside the template stays so.
     */
    private record TargetChange(List<String> attached, List<String> detached) {

        static final TargetChange NONE = new TargetChange(List.of(), List.of());

        static TargetChange between(Collection<String> previous, Collection<String> desired, Collection<String> live) {
            return new TargetChange(
                    desired.stream().filter(target -> !previous.contains(target) && !live.contains(target)).toList(),
                    previous.stream().filter(target -> !desired.contains(target) && live.contains(target)).toList());
        }
    }

    /**
     * The targets the last deployment recorded; for a policy it recorded none for, those of the previous template.
     * Recorded, because a target that template looks up outside the stack reads as it is now.
     */
    private static List<String> templateTargets(StackResource r, ProvisionContext ctx) {
        JsonNode recorded = recordedTargets(r).get(r.getPhysicalId());
        return recorded != null ? texts(recorded) : ctx.priorEngine().resolveStringList(
                ctx.priorProperties() == null ? null : ctx.priorProperties().get("TargetIds"));
    }

    private static ObjectNode recordedTargets(StackResource r) {
        JsonNode recorded = CfnRollback.updateSnapshot(r, TEMPLATE_TARGETS);
        return recorded instanceof ObjectNode targets ? targets : MAPPER.createObjectNode();
    }

    /** Records the {@code targets} of a policy, or that none are known for null. */
    private static void recordTargets(StackResource r, String policyId, JsonNode targets) {
        ObjectNode recorded = recordedTargets(r);
        if (targets == null || targets.isNull()) {
            recorded.remove(policyId);
        } else {
            recorded.set(policyId, targets);
        }
        r.getAttributes().put(TEMPLATE_TARGETS, recorded.toString());
    }

    /** Forgets the targets of each policy that is neither the resource nor owed a delete by it any more. */
    private static void forgetTargets(StackResource r) {
        ObjectNode recorded = recordedTargets(r);
        Set<String> kept = ReplacementCleanup.owedPhysicalIds(r);
        kept.add(r.getPhysicalId());
        recorded.retain(kept);
        if (recorded.isEmpty()) {
            r.getAttributes().remove(TEMPLATE_TARGETS);
        } else {
            r.getAttributes().put(TEMPLATE_TARGETS, recorded.toString());
        }
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNodes::asText).toList();
    }

    /**
     * Requires each request {@link #changeTargets} is about to make, on the target it names, and has a rollback ask
     * for the one that undoes it.
     */
    private static void requireTargets(StackResource r, TargetChange change, ProvisionContext ctx) {
        change.attached().forEach(
                target -> requireTarget(r, ATTACH, DETACH, targetRequest(r.getPhysicalId(), target), ctx));
        change.detached().forEach(
                target -> requireTarget(r, DETACH, ATTACH, targetRequest(r.getPhysicalId(), target), ctx));
    }

    private static void requireTarget(StackResource r, String operation, String undo, JsonNode request,
                                      ProvisionContext ctx) {
        ctx.requireUpdateCall(r, operation, request);
        ctx.undoneBy(r, undo, request);
    }

    private static ObjectNode targetRequest(String policyId, String target) {
        return MAPPER.createObjectNode().put("PolicyId", policyId).put("TargetId", target);
    }

    private List<String> targets(String caller, String policyId) {
        return organizationsService.listTargetsForPolicy(caller, policyId).stream()
                .map(OrganizationsService.PolicyTarget::targetId).toList();
    }

    private void changeTargets(String caller, String policyId, TargetChange change) {
        change.attached().forEach(target -> organizationsService.attachPolicy(caller, policyId, target));
        change.detached().forEach(target -> organizationsService.detachPolicy(caller, policyId, target));
    }

    /** Attaches the policy where the update detached it and detaches it where the update attached it. */
    private void restoreTargets(StackResource r, String caller, String policyId, JsonNode snapshot) {
        List<String> live = targets(caller, policyId);
        // An older snapshot does not say what its update changed: it has every target the policy had.
        changeTargets(caller, policyId, snapshot.has("targets")
                ? TargetChange.between(live, texts(snapshot.get("targets")), live)
                : TargetChange.between(texts(snapshot.path("attached")), texts(snapshot.path("detached")), live));
        recordTargets(r, policyId, snapshot.get("templateTargets"));
    }

    /** The targets of a policy; one that is gone has none. */
    private List<String> attached(String caller, String policyId) {
        try {
            return targets(caller, policyId);
        } catch (AwsException e) {
            if (!isNotFound(e)) {
                throw e;
            }
            return List.of();
        }
    }

    private void deletePolicy(String caller, String policyId, List<String> templateTargets) {
        // DeletePolicy refuses while the policy is still attached, so drop the attachments of the template first.
        targets(caller, policyId).stream().filter(templateTargets::contains)
                .forEach(target -> organizationsService.detachPolicy(caller, policyId, target));
        organizationsService.deletePolicy(caller, policyId);
    }

    /** A policy is taken off the targets its template gave it before it is deleted; one that is gone has none. */
    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        if (!POLICY.equals(resource.getResourceType())) {
            return Map.of();
        }
        ArrayNode requests = MAPPER.createArrayNode();
        List<String> own = texts(recordedTargets(resource).path(resource.getPhysicalId()));
        attached(regionResolver.getAccountId(), resource.getPhysicalId()).stream().filter(own::contains)
                .forEach(target -> requests.add(targetRequest(resource.getPhysicalId(), target)));
        return Map.of(DETACH, requests);
    }

    // ──────────────────────────── Resource policy ────────────────────────────

    private void provisionResourcePolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        String content = resolveContent(props, ctx);
        Map<String, String> tags = resolveTags(props, ctx);

        OrganizationsService.ResourcePolicyView policy;
        if (ctx.isUpdate()) {
            String caller = ctx.accountId();
            policy = organizationsService.describeResourcePolicy(caller);
            String id = policy.id();
            Map<String, String> wantedTags = wantedTags(r, tags, ctx.changes(RESOURCE_POLICY, props), ctx);
            ObjectNode snapshot = snapshot(r, ctx, id, wantedTags).put("content", policy.content());
            updateInPlace(r, ctx, snapshot, () -> {
                if (!ctx.leaves(RESOURCE_POLICY, props, "Content")) {
                    // PutResourcePolicy applies Tags only when it creates the policy.
                    organizationsService.putResourcePolicy(caller, content, null);
                }
                replaceTags(r, ctx, id, wantedTags);
            });
        } else {
            policy = organizationsService.putResourcePolicy(ctx.accountId(), content, tags);
        }

        r.setPhysicalId(policy.id());
        r.getAttributes().put("Id", policy.id());
        r.getAttributes().put("Arn", policy.arn());
        recordTags(r, tags);
    }

    // ──────────────────────────── Helpers ────────────────────────────

    /**
     * {@code Content} is a policy document that templates write either as an inline JSON object or
     * as a string built with {@code Fn::Sub}/{@code Fn::Join}. Both have to reach the service as
     * the serialized string it stores.
     */
    private String resolveContent(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("Content") || props.get("Content").isNull()) {
            return null;
        }
        return ctx.engine().resolveJsonAttribute(props.get("Content"));
    }

    /** CloudFormation tags are a list of {@code {Key, Value}} objects. */
    private Map<String, String> resolveTags(JsonNode props, ProvisionContext ctx) {
        JsonNode tagsNode = props != null ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (tagsNode == null || !tagsNode.isArray()) {
            return null;
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : tagsNode) {
            String key = JsonNodes.asText(tag.path("Key"), null);
            if (key != null && !key.isBlank()) {
                tags.put(key, JsonNodes.asText(tag.path("Value"), ""));
            }
        }
        return tags;
    }

    /**
     * The tags an update gives the resource: those of the template, none when it no longer declares {@code Tags}, or
     * null, which leaves them, when it never did or the update does not change them.
     */
    private static Map<String, String> wantedTags(StackResource r, Map<String, String> tags, PropertyChanges changes,
                                                  ProvisionContext ctx) {
        return ctx.leavesTags(r) ? null : tags != null ? tags : changes.dropped().contains("Tags") ? Map.of() : null;
    }

    /**
     * Gives the resource {@code tags} for those the last deployment gave it; null leaves them. As on AWS, a tag
     * put on the resource outside the template stays.
     */
    private void replaceTags(StackResource r, ProvisionContext ctx, String id, Map<String, String> tags) {
        if (tags != null) {
            reconcileTags(ctx.accountId(), id, MovedTags.dropped(Ec2Tags.ownedKeys(r, TAG_KEYS, ctx), tags),
                    ctx.givenTags(r, tags));
        }
    }

    private void reconcileTags(String caller, String id, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(managed, tags, keys -> organizationsService.untagResource(caller, id, keys),
                values -> organizationsService.tagResource(caller, id, values));
    }

    private static void recordTags(StackResource r, Map<String, String> tags) {
        Ec2Tags.recordKeys(r, TAG_KEYS, tags == null ? Map.of() : tags);
    }

    private static boolean isNotFound(AwsException e) {
        return switch (e.getErrorCode()) {
            case "AWSOrganizationsNotInUseException", "AccountNotFoundException",
                 "OrganizationalUnitNotFoundException", "PolicyNotFoundException",
                 "ResourcePolicyNotFoundException" -> true;
            default -> false;
        };
    }
}
