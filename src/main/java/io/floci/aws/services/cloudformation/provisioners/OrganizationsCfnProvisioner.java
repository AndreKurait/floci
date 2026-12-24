package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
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

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private static final String SNAPSHOT = CfnRollback.ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR;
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
                case POLICY -> deletePolicy(caller, physicalId);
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
        String featureSet = ctx.resolveOptional(props, "FeatureSet");
        Organization organization;
        if (r.getPhysicalId() != null) {
            // UpdateStack re-invokes provision with the previous physical id. FeatureSet is the
            // only settable property, and the only legal transition is the one-way upgrade to ALL.
            organization = organizationsService.describeOrganization(ctx.accountId());
            if ("ALL".equals(featureSet) && !"ALL".equals(organization.getFeatureSet())) {
                organizationsService.enableAllFeatures(ctx.accountId());
                organization = organizationsService.describeOrganization(ctx.accountId());
            }
        } else {
            organization = organizationsService.createOrganization(ctx.accountId(), featureSet);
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

    // ──────────────────────────── Organizational unit ────────────────────────────

    private void provisionOrganizationalUnit(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        String parentId = ctx.resolveOptional(props, "ParentId");
        Map<String, String> tags = resolveTags(props, ctx);

        OrganizationalUnit unit;
        if (r.getPhysicalId() != null) {
            // ParentId is createOnly in the registry schema, so an update only renames.
            unit = organizationsService.updateOrganizationalUnit(ctx.accountId(), r.getPhysicalId(), name);
            replaceTags(ctx.accountId(), unit.getId(), tags);
        } else {
            unit = organizationsService.createOrganizationalUnit(ctx.accountId(), parentId, name, tags);
            // The OU is real once createOrganizationalUnit returns, so mark it stack-owned before
            // the Path lookup below gets a chance to throw. CloudFormationService only deletes a
            // CREATE_FAILED resource that is both marked owned and carries a physical id.
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }

        r.setPhysicalId(unit.getId());
        r.getAttributes().put("Id", unit.getId());
        r.getAttributes().put("Arn", unit.getArn());
        r.getAttributes().put("Path", organizationsService.organizationPath(ctx.accountId(), unit.getId()));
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
            // A property the template no longer declares is not left as it was: the tags are driven to
            // the template's, so none are left, and the account goes to the root, the parent a
            // template without ParentIds gets. One the template never declared is not touched.
            Map<String, String> wantedTags = tags != null ? tags
                    : changes.dropped().contains("Tags") ? Map.of() : null;
            String wantedParent = desiredParent != null ? desiredParent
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
        r.getAttributes().put("Paths",
                organizationsService.organizationPath(ctx.accountId(), account.getId()));
    }

    /**
     * Moves a kept account to {@code parent} from the one it is in now and drives its tags to
     * {@code tags}, each only when it differs; null leaves it as it is. What the account was is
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
        Map<String, String> previousTags = tags == null ? null : organizationsService.listTagsForResource(caller, id);
        boolean retags = tags != null && !tags.equals(previousTags);
        if (!moves && !retags) {
            return account;
        }
        if (moves) {
            requireMove(r, account, parent, ctx);
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreAccount(r), () -> {
            ObjectNode snapshot = MAPPER.createObjectNode().put("caller", caller);
            if (moves) {
                snapshot.put("parentId", previousParent);
            }
            if (retags) {
                previousTags.forEach(snapshot.putObject("tags")::put);
            }
            r.getAttributes().put(SNAPSHOT, snapshot.toString());
            if (moves) {
                organizationsService.moveAccount(caller, id, previousParent, parent);
            }
            if (retags) {
                replaceTags(caller, id, tags);
            }
        });
        return moves ? organizationsService.describeAccount(caller, id) : account;
    }

    /** Requires the move of the account to {@code parent}, which names the parent it is in too, as moving it back does. */
    private static void requireMove(StackResource r, OrganizationAccount account, String parent, ProvisionContext ctx) {
        ctx.requireCall(r, "organizations:MoveAccount", MAPPER.createObjectNode().put("AccountId", account.getId())
                .put("SourceParentId", account.getParentId()).put("DestinationParentId", parent));
    }

    /**
     * Puts an account back in the parent it was in and gives it the tags it had before an update
     * of it, and spends the snapshot of both. Nothing happens for an account no update changed. The
     * snapshot stays when a step fails, so a ContinueUpdateRollback tries again.
     */
    private void restoreAccount(StackResource r) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        String caller = CfnRollback.snapshotText(snapshot, "caller");
        String id = r.getPhysicalId();
        RuntimeException failure = null;
        try {
            String parentId = CfnRollback.snapshotText(snapshot, "parentId");
            if (parentId != null) {
                OrganizationAccount current = organizationsService.describeAccount(caller, id);
                if (!parentId.equals(current.getParentId())) {
                    organizationsService.moveAccount(caller, id, current.getParentId(), parentId);
                }
            }
        } catch (RuntimeException e) {
            failure = e;
        }
        try {
            JsonNode tags = snapshot.get("tags");
            if (tags != null && tags.isObject()) {
                Map<String, String> previous = new LinkedHashMap<>();
                tags.properties().forEach(tag -> previous.put(tag.getKey(), JsonNodes.asText(tag.getValue(), "")));
                replaceTags(caller, id, previous);
            }
        } catch (RuntimeException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
        r.getAttributes().remove(SNAPSHOT);
    }

    /**
     * The account an update moved or retagged is put back, even when the update that failed was of
     * another resource; every account is reported as restored, since one no update changed has
     * nothing to restore. The other types keep the default, which undoes a recorded replacement.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!ACCOUNT.equals(resource.getResourceType())) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        restoreAccount(resource);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if ("UPDATE_COMPLETE".equals(resource.getStatus())) {
            resource.getAttributes().remove(SNAPSHOT);
        }
        return CfnResourceProvisioner.super.completeUpdate(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        CfnResourceProvisioner.super.clearUpdate(resource);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus()) && resource.getAttributes().containsKey(SNAPSHOT);
    }

    /** Keeps the snapshot of an account whose own undo did not complete, for a ContinueUpdateRollback. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT);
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
        String description = ctx.resolveOptional(props, "Description");
        String content = resolveContent(props, ctx);
        Map<String, String> tags = resolveTags(props, ctx);
        Set<String> desiredTargets = new LinkedHashSet<>(ctx.resolveStringList(props, "TargetIds"));

        OrganizationPolicy policy;
        boolean made = r.getPhysicalId() == null;
        if (!made) {
            requireTargets(r, targets(ctx.accountId(), r.getPhysicalId()), desiredTargets, ctx);
            policy = organizationsService.updatePolicy(
                    ctx.accountId(), r.getPhysicalId(), name, description, content);
            replaceTags(ctx.accountId(), policy.getId(), tags);
        } else {
            policy = organizationsService.createPolicy(ctx.accountId(), content, description, name, type, tags);
            // As above: the policy is real once createPolicy returns, so mark it stack-owned before
            // reconcileTargets gets a chance to throw.
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        }
        // Same ordering as provisionAccount: the policy already exists once createPolicy returns,
        // so claim the id before reconcileTargets, whose attach/detach calls can throw.
        r.setPhysicalId(policy.getId());
        if (made) {
            requireTargets(r, List.of(), desiredTargets, ctx);
        }

        reconcileTargets(ctx.accountId(), policy, desiredTargets);

        r.getAttributes().put("Id", policy.getId());
        r.getAttributes().put("Arn", policy.getArn());
        r.getAttributes().put("AwsManaged", String.valueOf(policy.isAwsManaged()));
    }

    /** Requires each request {@link #reconcileTargets} is about to make, on the target it names. */
    private static void requireTargets(StackResource r, List<String> current, Set<String> desired,
                                       ProvisionContext ctx) {
        desired.stream().filter(target -> !current.contains(target)).forEach(target ->
                ctx.requireUpdateCall(r, "organizations:AttachPolicy", targetRequest(r.getPhysicalId(), target)));
        current.stream().filter(target -> !desired.contains(target)).forEach(target ->
                ctx.requireUpdateCall(r, "organizations:DetachPolicy", targetRequest(r.getPhysicalId(), target)));
    }

    private static ObjectNode targetRequest(String policyId, String target) {
        return MAPPER.createObjectNode().put("PolicyId", policyId).put("TargetId", target);
    }

    private List<String> targets(String caller, String policyId) {
        return organizationsService.listTargetsForPolicy(caller, policyId).stream()
                .map(OrganizationsService.PolicyTarget::targetId).toList();
    }

    /** Attaches targets the template added and detaches the ones it dropped. */
    private void reconcileTargets(String caller, OrganizationPolicy policy, Set<String> desired) {
        Set<String> current = new LinkedHashSet<>(policy.getTargets());
        for (String target : desired) {
            if (!current.contains(target)) {
                organizationsService.attachPolicy(caller, policy.getId(), target);
            }
        }
        for (String target : current) {
            if (!desired.contains(target)) {
                organizationsService.detachPolicy(caller, policy.getId(), target);
            }
        }
    }

    private void deletePolicy(String caller, String policyId) {
        // DeletePolicy refuses while the policy is still attached, so drop the attachments first.
        targets(caller, policyId).forEach(target -> organizationsService.detachPolicy(caller, policyId, target));
        organizationsService.deletePolicy(caller, policyId);
    }

    /** A policy is taken off each of its targets before it is deleted; one that is gone has none. */
    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        if (!POLICY.equals(resource.getResourceType())) {
            return Map.of();
        }
        ArrayNode requests = MAPPER.createArrayNode();
        try {
            targets(regionResolver.getAccountId(), resource.getPhysicalId())
                    .forEach(target -> requests.add(targetRequest(resource.getPhysicalId(), target)));
        } catch (AwsException e) {
            if (!isNotFound(e)) {
                throw e;
            }
        }
        return Map.of("organizations:DetachPolicy", requests);
    }

    // ──────────────────────────── Resource policy ────────────────────────────

    private void provisionResourcePolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        String content = resolveContent(props, ctx);
        Map<String, String> tags = resolveTags(props, ctx);

        OrganizationsService.ResourcePolicyView policy;
        if (ctx.isUpdate()) {
            // PutResourcePolicy applies Tags only when it creates the policy.
            policy = organizationsService.putResourcePolicy(ctx.accountId(), content, null);
            replaceTags(ctx.accountId(), policy.id(), tags);
        } else {
            policy = organizationsService.putResourcePolicy(ctx.accountId(), content, tags);
        }

        r.setPhysicalId(policy.id());
        r.getAttributes().put("Id", policy.id());
        r.getAttributes().put("Arn", policy.arn());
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
     * Makes the stored tags match the template on update: tag keys the template dropped are
     * removed rather than left behind from the previous revision.
     */
    private void replaceTags(String caller, String resourceId, Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        List<String> stale = organizationsService.listTagsForResource(caller, resourceId).keySet().stream()
                .filter(key -> !tags.containsKey(key))
                .toList();
        if (!stale.isEmpty()) {
            organizationsService.untagResource(caller, resourceId, stale);
        }
        if (!tags.isEmpty()) {
            organizationsService.tagResource(caller, resourceId, tags);
        }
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
