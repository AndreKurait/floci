package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions {@code AWS::Logs::AccountPolicy}; {@code Ref} is {@code <account>|<type>|<name>}, the parts AWS's schema
 * identifies one by. An account has room for a single policy of some types, so a replacement deletes the earlier
 * policy first, as the schema's {@code delete_then_create} says, and a rollback puts it back.
 */
@ApplicationScoped
public class LogsAccountPolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Logs::AccountPolicy";
    private static final String SNAPSHOT_ATTR = "__FlociLogsAccountPolicyUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsCrossAccountService policies;

    @Inject
    public LogsAccountPolicyCfnProvisioner(CloudWatchLogsCrossAccountService policies) {
        this.policies = policies;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        Map<String, String> before = new HashMap<>(r.getAttributes());
        boolean update = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), before);
        boolean replaces = ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (update && !replaces && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        AccountPolicy wanted = new AccountPolicy();
        wanted.setPolicyName(ctx.resolveOptional(props, "PolicyName"));
        wanted.setPolicyType(ctx.resolveOptional(props, "PolicyType"));
        JsonNode document = props == null ? null : props.get("PolicyDocument");
        wanted.setPolicyDocument(document == null ? null : ctx.engine().resolveJsonAttributeStrict(document));
        wanted.setSelectionCriteria(ctx.resolveOptional(props, "SelectionCriteria"));
        wanted.setScope(ctx.resolveOptional(props, "Scope"));
        String region = ctx.region();
        String id = String.join("|", ctx.accountId(), wanted.getPolicyType(), wanted.getPolicyName());
        boolean keeps = update && !replaces && id.equals(ctx.priorPhysicalId());
        if (!keeps && find(id, region).isPresent()) {
            throw CfnExceptions.alreadyExists(TYPE, id);
        }
        AccountPolicy held = update ? find(ctx.priorPhysicalId(), region).orElse(null) : null;
        if (keeps && held == null) {
            throw new AwsException("NotFound", "Resource of type '" + TYPE + "' with identifier '" + id
                    + "' was not found.", 404);
        }
        boolean removes = held != null && !keeps && !"Retain".equals(r.getUpdateReplacePolicy());
        if (removes) {
            ctx.requireDelete(r);
        }
        if (keeps || removes) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
            snapshot.put("removed", removes ? ctx.priorPhysicalId() : null);
            snapshot.set("policy", MAPPER.valueToTree(held));
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> putBack(r, CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR)),
                () -> {
                    if (removes) {
                        delete(TYPE, ctx.priorPhysicalId(), region);
                    }
                    put(wanted, region);
                });
        r.setPhysicalId(id);
        r.getAttributes().put("AccountId", ctx.accountId());
        SettledValues.record(r, digest);
        ReplacementCleanup.record(r, ctx, before, update && !keeps);
    }

    private void put(AccountPolicy policy, String region) {
        policies.putAccountPolicy(policy.getPolicyName(), policy.getPolicyDocument(), policy.getPolicyType(),
                policy.getSelectionCriteria(), policy.getScope(), region);
    }

    private void putBack(StackResource r, JsonNode snapshot) {
        if (snapshot != null) {
            put(MAPPER.convertValue(snapshot.get("policy"), AccountPolicy.class),
                    CfnRollback.snapshotText(snapshot, "region"));
            r.getAttributes().remove(SNAPSHOT_ATTR);
        }
    }

    private Optional<AccountPolicy> find(String id, String region) {
        String[] parts = id.split("\\|", 3);
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            return policies.describeAccountPolicies(parts[1], parts[2], region).stream()
                    .filter(policy -> parts[0].equals(policy.getAccountId())).findFirst();
        } catch (AwsException absent) {
            if ("ResourceNotFoundException".equals(absent.getErrorCode())) {
                return Optional.empty();
            }
            throw absent;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        find(physicalId, region).ifPresent(policy -> CfnDeletes.safeDelete("log account policy", physicalId,
                () -> policies.deleteAccountPolicy(policy.getPolicyName(), policy.getPolicyType(), region),
                "ResourceNotFoundException"));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        ReplacementCleanup.rollback(resource, this::delete);
        putBack(resource, snapshot);
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    /** The policy a replacement deleted is gone; one with its name by now is another resource's. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        String gone = snapshot == null ? null : CfnRollback.snapshotText(snapshot, "removed");
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (type, id, region) -> {
            if (!id.equals(gone)) {
                delete(type, id, region);
            }
        });
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
