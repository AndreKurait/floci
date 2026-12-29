package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.CustomerManagedPolicyReference;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssoadmin.model.PermissionSetProvisioningOperation;
import io.floci.aws.services.ssoadmin.model.PermissionsBoundary;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Provisions {@code AWS::SSO::PermissionSet}, as far as the stack's service role, or the caller of the operation, may
 * make the same requests of IAM Identity Center ({@link CfnResourceAccess}).
 *
 * <p>The permission set has the template's policies and boundary and no others. An update gives them to the accounts
 * that already have the permission set, as {@code sso:ProvisionPermissionSet} among the permissions of the type's
 * update handler says; an assignment gives them to a new one.
 */
@ApplicationScoped
public class SsoPermissionSetCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SSO::PermissionSet";
    private static final String SNAPSHOT_ATTR = "__FlociSsoPermissionSetUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociSsoPermissionSetTagKeys";
    private static final String REFERENCE = "CustomerManagedPolicyReference";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SsoAdminService sso;
    private final CfnResourceAccess access;

    @Inject
    public SsoPermissionSetCfnProvisioner(SsoAdminService sso, CfnResourceAccess access) {
        this.sso = sso;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean inPlace = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (inPlace && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        Settings settings = settings(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (inPlace) {
            update(r, settings, tags, ctx);
        } else {
            ctx.requireCreate(r, props);
            create(r, props, settings, tags, ctx);
        }
        SettledValues.record(r, digest);
    }

    private void create(StackResource r, JsonNode props, Settings settings, Map<String, String> tags,
                        ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "InstanceArn", ctx.resolveOptional(props, "InstanceArn"));
        put(request, "Name", ctx.resolveOptional(props, "Name"));
        put(request, "Description", settings.description());
        put(request, "SessionDuration", settings.sessionDuration());
        put(request, "RelayState", settings.relayState());
        if (!tags.isEmpty()) {
            request.set("Tags", tagList(tags));
        }
        access.require("sso:CreatePermissionSet", request, ctx.region());
        if (sso.describeInstance(request).accountInstance()) {
            throw new AwsException("AccessDeniedException",
                    "Permission sets are only available from an organization instance.", 400);
        }
        PermissionSet created = sso.createPermissionSet(request);

        Target target = new Target(JsonNodes.asText(request.path("InstanceArn")), created.arn(), ctx.region());
        r.setPhysicalId(target.id());
        r.getAttributes().put("PermissionSetArn", created.arn());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, target.id(), ctx.region()), () -> { },
                () -> settle(target, settings.orElse(created)));
    }

    private void update(StackResource r, Settings settings, Map<String, String> tags, ProvisionContext ctx) {
        Target target = Target.of(ctx.priorPhysicalId(), ctx.region());
        PermissionSet current = sso.getPermissionSet(target.instanceArn(), target.arn());
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region())
                .put("ownedTagKeys", r.getAttributes().get(TAG_KEYS_ATTR));
        snapshot.set("permissionSet", MAPPER.valueToTree(current));
        sso.accountsWithEarlierVersion(target.arn()).forEach(snapshot.putArray("waitingAccounts")::add);
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags), sso.storedTags(target.arn()));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r), () -> {
            settle(target, settings.orElse(current));
            if (!ctx.leavesTags(r)) {
                reconcileTags(target, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            provisionToAccounts(target, Set.of());
        });
    }

    /**
     * Brings the permission set to {@code desired}. What it loses goes first, a boundary it gets comes before the
     * policies it gets, and one it loses goes last, so that wherever this stops the permission set allows nothing that
     * neither the earlier nor the desired one does.
     */
    private void settle(Target target, Settings desired) {
        PermissionSet current = sso.getPermissionSet(target.instanceArn(), target.arn());
        Settings held = Settings.of(current);
        for (String policy : without(held.managedPolicies(), desired.managedPolicies())) {
            send("DetachManagedPolicyFromPermissionSet", target.request().put("ManagedPolicyArn", policy), target,
                    request -> sso.detachPolicy(target.instanceArn(), target.arn(), policy));
        }
        for (CustomerManagedPolicyReference policy : without(held.customerPolicies(), desired.customerPolicies())) {
            send("DetachCustomerManagedPolicyReferenceFromPermissionSet", withReference(target.request(), policy),
                    target, sso::detachCustomerManagedPolicyReference);
        }
        boolean otherBoundary = desired.boundary() != null && !desired.boundary().equals(held.boundary());
        boolean otherInlinePolicy = !Objects.equals(desired.inlinePolicy(), held.inlinePolicy());
        // The earlier policy under the new boundary could allow more than both, so it doesn't stay for the change.
        if (held.inlinePolicy() != null && otherInlinePolicy
                && (desired.inlinePolicy() == null || held.boundary() != null && otherBoundary)) {
            send("DeleteInlinePolicyFromPermissionSet", target.request(), target,
                    request -> sso.deleteInlinePolicy(target.instanceArn(), target.arn()));
        }
        if (otherBoundary) {
            ObjectNode request = target.request();
            putBoundary(request.putObject("PermissionsBoundary"), desired.boundary());
            send("PutPermissionsBoundaryToPermissionSet", request, target, sso::putPermissionsBoundary);
        }
        if (desired.inlinePolicy() != null && otherInlinePolicy) {
            send("PutInlinePolicyToPermissionSet", target.request().put("InlinePolicy", desired.inlinePolicy()), target,
                    request -> sso.putInlinePolicy(target.instanceArn(), target.arn(), desired.inlinePolicy()));
        }
        for (String policy : without(desired.managedPolicies(), held.managedPolicies())) {
            send("AttachManagedPolicyToPermissionSet", target.request().put("ManagedPolicyArn", policy), target,
                    request -> sso.attachPolicy(target.instanceArn(), target.arn(), policy));
        }
        for (CustomerManagedPolicyReference policy : without(desired.customerPolicies(), held.customerPolicies())) {
            send("AttachCustomerManagedPolicyReferenceToPermissionSet", withReference(target.request(), policy),
                    target, sso::attachCustomerManagedPolicyReference);
        }
        if (!Objects.equals(desired.description(), held.description())
                || !Objects.equals(desired.sessionDuration(), held.sessionDuration())
                || !Objects.equals(desired.relayState(), held.relayState())) {
            send("UpdatePermissionSet", target.request().put("Description", desired.description())
                    .put("SessionDuration", desired.sessionDuration()).put("RelayState", desired.relayState()),
                    target, sso::updatePermissionSet);
        }
        if (desired.boundary() == null && held.boundary() != null) {
            send("DeletePermissionsBoundaryFromPermissionSet", target.request(), target,
                    request -> sso.deletePermissionsBoundary(target.instanceArn(), target.arn()));
        }
    }

    /** Gives the permission set as it is now to the accounts that have an earlier one, {@code except} those. */
    private void provisionToAccounts(Target target, Set<String> except) {
        List<ObjectNode> requests = sso.accountsWithEarlierVersion(target.arn()).stream()
                .filter(account -> !except.contains(account))
                .map(account -> target.request().put("TargetType", "AWS_ACCOUNT").put("TargetId", account)).toList();
        requests.forEach(request -> access.require("sso:ProvisionPermissionSet", request, target.region()));
        for (ObjectNode request : requests) {
            PermissionSetProvisioningOperation operation = sso.provisionPermissionSet(request);
            if (operation.failureReason() != null) {
                throw new AwsException("NotStabilized", "The permission set could not be provisioned to the account "
                        + operation.accountId() + ": " + operation.failureReason(), 400);
            }
        }
    }

    private void reconcileTags(Target target, Collection<String> managed, Map<String, String> desired) {
        CfnRollback.reconcileTags(sso.storedTags(target.arn()), managed, desired, keys -> {
            ObjectNode request = target.tagging();
            keys.forEach(request.putArray("TagKeys")::add);
            send("UntagResource", request, target, sso::untagResource);
        }, tags -> {
            ObjectNode request = target.tagging();
            request.set("Tags", tagList(tags));
            send("TagResource", request, target, sso::tagResource);
        });
    }

    private void send(String operation, ObjectNode request, Target target, Consumer<JsonNode> service) {
        access.require("sso:" + operation, request, target.region());
        service.accept(request);
    }

    /** The access check comes first, as for the direct request, so a caller without the right learns nothing. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId.indexOf('|') < 0) {
            return;
        }
        Target target = Target.of(physicalId, region);
        CfnDeletes.safeDelete("permission set", physicalId, () -> send("DeletePermissionSet", target.request(), target,
                request -> sso.deletePermissionSet(target.instanceArn(), target.arn())), "ResourceNotFoundException");
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> {
            Target target = Target.of(resource.getPhysicalId(), CfnRollback.snapshotText(before, "region"));
            return before.set("permissionSet",
                    MAPPER.valueToTree(sso.getPermissionSet(target.instanceArn(), target.arn())));
        });
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            restore(resource);
        }
        return true;
    }

    /**
     * Puts the permission set back, and gives it to the accounts again. One that was still waiting for changes made
     * before the update, and that the update did not reach, goes on waiting: the rollback puts none of them in force.
     */
    private void restore(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        Target target = Target.of(resource.getPhysicalId(), CfnRollback.snapshotText(snapshot, "region"));
        PermissionSet earlier = MAPPER.treeToValue(snapshot.path("permissionSet"), PermissionSet.class);
        Set<String> waiting = new LinkedHashSet<>();
        snapshot.path("waitingAccounts").forEach(account -> waiting.add(JsonNodes.asText(account)));
        waiting.retainAll(sso.accountsWithEarlierVersion(target.arn()));

        settle(target, Settings.of(earlier));
        provisionToAccounts(target, waiting);
        reconcileTags(target, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        String ownedTagKeys = CfnRollback.snapshotText(snapshot, "ownedTagKeys");
        if (ownedTagKeys == null) {
            resource.getAttributes().remove(TAG_KEYS_ATTR);
        } else {
            resource.getAttributes().put(TAG_KEYS_ATTR, ownedTagKeys);
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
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
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }

    private static Settings settings(JsonNode props, ProvisionContext ctx) {
        Set<CustomerManagedPolicyReference> references = new LinkedHashSet<>();
        JsonNode list = ctx.engine().resolveNodeOmittingNoValue(props.path("CustomerManagedPolicyReferences"));
        if (list != null) {
            list.forEach(reference -> references.add(reference(reference)));
        }
        JsonNode boundary = ctx.engine().resolveNodeOmittingNoValue(props.path("PermissionsBoundary"));
        JsonNode inlinePolicy = ctx.engine().omitNoValue(props.path("InlinePolicy"));
        return new Settings(ctx.resolveOptional(props, "Description"), ctx.resolveOptional(props, "SessionDuration"),
                ctx.resolveOptional(props, "RelayStateType"),
                new LinkedHashSet<>(ctx.resolveStringList(props, "ManagedPolicies")), references,
                ctx.engine().resolveJsonAttributeStrict(inlinePolicy),
                boundary == null || boundary.isMissingNode() || boundary.isNull() ? null : new PermissionsBoundary(
                        boundary.has(REFERENCE) ? reference(boundary.path(REFERENCE)) : null,
                        text(boundary, "ManagedPolicyArn")));
    }

    private static CustomerManagedPolicyReference reference(JsonNode reference) {
        String path = text(reference, "Path");
        return new CustomerManagedPolicyReference(text(reference, "Name"), path == null ? "/" : path);
    }

    private static String text(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asText(node.path(member)) : null;
    }

    private static ObjectNode withReference(ObjectNode request, CustomerManagedPolicyReference reference) {
        put(request.putObject(REFERENCE), "Name", reference.name()).put("Path", reference.path());
        return request;
    }

    private static void putBoundary(ObjectNode node, PermissionsBoundary boundary) {
        if (boundary.customerManagedPolicyReference() != null) {
            withReference(node, boundary.customerManagedPolicyReference());
        }
        put(node, "ManagedPolicyArn", boundary.managedPolicyArn());
    }

    private static ObjectNode put(ObjectNode request, String member, String value) {
        return value == null ? request : request.put(member, value);
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    private static <T> Set<T> without(Set<T> values, Set<T> others) {
        Set<T> rest = new LinkedHashSet<>(values);
        rest.removeAll(others);
        return rest;
    }

    /** A permission set of an instance; the physical id is both, as AWS's page on the type has {@code Ref}. */
    private record Target(String instanceArn, String arn, String region) {

        static Target of(String physicalId, String region) {
            int separator = physicalId.indexOf('|');
            return new Target(physicalId.substring(separator + 1), physicalId.substring(0, separator), region);
        }

        String id() {
            return arn + "|" + instanceArn;
        }

        ObjectNode request() {
            return MAPPER.createObjectNode().put("InstanceArn", instanceArn).put("PermissionSetArn", arn);
        }

        ObjectNode tagging() {
            return MAPPER.createObjectNode().put("InstanceArn", instanceArn).put("ResourceArn", arn);
        }
    }

    private record Settings(String description, String sessionDuration, String relayState, Set<String> managedPolicies,
                            Set<CustomerManagedPolicyReference> customerPolicies, String inlinePolicy,
                            PermissionsBoundary boundary) {

        static Settings of(PermissionSet held) {
            return new Settings(held.description(), held.sessionDuration(), held.relayState(),
                    new LinkedHashSet<>(held.managedPolicies().keySet()),
                    new LinkedHashSet<>(held.customerManagedPolicies().values()), held.inlinePolicy(),
                    held.permissionsBoundary());
        }

        /** UpdatePermissionSet leaves what it isn't given as it is, so a template that drops it does too. */
        Settings orElse(PermissionSet held) {
            return new Settings(description == null ? held.description() : description,
                    sessionDuration == null ? held.sessionDuration() : sessionDuration,
                    relayState == null ? held.relayState() : relayState, managedPolicies, customerPolicies,
                    inlinePolicy, boundary);
        }
    }
}
