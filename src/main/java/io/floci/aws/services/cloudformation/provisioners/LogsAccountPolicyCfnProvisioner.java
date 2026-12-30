package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * Provisions {@code AWS::Logs::AccountPolicy} through PutAccountPolicy. {@code Ref} is
 * {@code <account>|<type>|<name>}, the schema's primary identifier.
 *
 * <p>A new {@code PolicyName} or {@code PolicyType} replaces the policy, and the old one is deleted before the new one
 * is made, as the schema's {@code delete_then_create} has it: an account has room for one policy of some types. So the
 * policy of before is kept in a snapshot until the stack commits, for an update in place as well.
 */
@ApplicationScoped
public class LogsAccountPolicyCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::Logs::AccountPolicy";
    private static final String SNAPSHOT_ATTR = "__FlociLogsAccountPolicyUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsCrossAccountService policies;

    public LogsAccountPolicyCfnProvisioner(CloudWatchLogsCrossAccountService policies) {
        this.policies = policies;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String region = ctx.region();
        AccountPolicy wanted = MAPPER.convertValue(request(props, ctx), AccountPolicy.class);
        String id = String.join("|", ctx.accountId(), wanted.getPolicyType(), wanted.getPolicyName());
        if (!ctx.isUpdate()) {
            create(r, id, wanted, region);
            return;
        }
        String priorId = ctx.priorPhysicalId();
        AccountPolicy prior = find(priorId, region);
        boolean inPlace = id.equals(priorId) && !ctx.changes(TYPE, props).requiresReplacement();
        if (inPlace && prior == null) {
            throw CfnExceptions.notFound(TYPE, priorId);
        }
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("physicalId", priorId);
        snapshot.set("policy", MAPPER.valueToTree(prior));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            if (inPlace) {
                put(wanted, region);
                return;
            }
            delete(TYPE, priorId, region);
            create(r, id, wanted, region);
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.put("created", id).toString());
        });
    }

    /** The properties of the template as the members of a PutAccountPolicy request. */
    private static JsonNode request(JsonNode props, ProvisionContext ctx) {
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        return CfnPropertyTypes.withApiNames(TYPE, given);
    }

    /** PutAccountPolicy writes over a policy that is there, and a create must not. */
    private void create(StackResource r, String id, AccountPolicy wanted, String region) {
        if (find(id, region) != null) {
            throw CfnExceptions.alreadyExists(TYPE, id);
        }
        put(wanted, region);
        r.setPhysicalId(id);
        r.getAttributes().put("AccountId", id.substring(0, id.indexOf('|')));
    }

    private void put(AccountPolicy policy, String region) {
        policies.putAccountPolicy(policy.getPolicyName(), policy.getPolicyDocument(), policy.getPolicyType(),
                policy.getSelectionCriteria(), policy.getScope(), region);
    }

    /** The policy with the identifier {@code id}, or null: the stub of an older stack identifies none. */
    private AccountPolicy find(String id, String region) {
        String[] parts = id.split("\\|", 3);
        if (parts.length < 3) {
            return null;
        }
        try {
            return policies.describeAccountPolicies(parts[1], parts[2], region).getFirst();
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] parts = physicalId.split("\\|", 3);
        if (parts.length == 3) {
            CfnDeletes.safeDelete(resourceType, physicalId,
                    () -> policies.deleteAccountPolicy(parts[2], parts[1], false, region), "ResourceNotFoundException");
        }
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** Deletes the policy that the update made, if it made one, and writes the one from before it again. */
    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = CfnRollback.snapshotText(snapshot, "region");
        if (snapshot.has("created")) {
            delete(TYPE, CfnRollback.snapshotText(snapshot, "created"), region);
        }
        if (snapshot.path("policy").isObject()) {
            put(MAPPER.convertValue(snapshot.path("policy"), AccountPolicy.class), region);
        }
        resource.setPhysicalId(CfnRollback.snapshotText(snapshot, "physicalId"));
    }
}
