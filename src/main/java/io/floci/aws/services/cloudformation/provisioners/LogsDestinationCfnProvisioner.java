package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::Logs::Destination}; {@code Ref} is its name. Its policy lets other accounts send their logs
 * to the target, so writing one needs {@code logs:PutDestinationPolicy}, as a direct request does.
 */
@ApplicationScoped
public class LogsDestinationCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Logs::Destination";
    private static final String SNAPSHOT_ATTR = "__FlociLogsDestinationUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociLogsDestinationTagKeys";
    private static final int NAME_MAX = 512;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsCrossAccountService destinations;
    private final CfnResourceAccess access;

    @Inject
    public LogsDestinationCfnProvisioner(CloudWatchLogsCrossAccountService destinations, CfnResourceAccess access) {
        this.destinations = destinations;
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
        String name = ctx.resolveOptional(props, "DestinationName");
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        boolean replaces = ctx.changes(TYPE, props, name, r.getLogicalId(), NAME_MAX, false,
                UnaryOperator.identity(), stub).replaces();
        boolean update = ctx.isUpdate() && !stub && !replaces;
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        LogDestination wanted = new LogDestination();
        wanted.setDestinationName(name);
        wanted.setTargetArn(ctx.resolveOptional(props, "TargetArn"));
        wanted.setRoleArn(ctx.resolveOptional(props, "RoleArn"));
        wanted.setAccessPolicy(ctx.resolveOptional(props, "DestinationPolicy"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (update) {
            update(r, props, wanted, tags, ctx);
        } else {
            create(r, wanted, tags, ctx);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    private void create(StackResource r, LogDestination wanted, Map<String, String> tags, ProvisionContext ctx) {
        String name = wanted.getDestinationName();
        String region = ctx.region();
        // PutDestination takes over a destination that has the name; creating a resource does not.
        if (name != null && exists(arn(ctx, name), region)) {
            throw CfnExceptions.alreadyExists(TYPE, name);
        }
        requirePolicy(name, null, wanted.getAccessPolicy(), ctx);
        LogDestination made = destinations.putDestinationWithPolicy(name, wanted.getTargetArn(), wanted.getRoleArn(),
                wanted.getAccessPolicy(), tags, region);
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", made.getArn());
    }

    /** An update that drops the policy leaves it: Logs has no request that takes one away. */
    private void update(StackResource r, JsonNode props, LogDestination wanted, Map<String, String> tags,
                        ProvisionContext ctx) {
        String region = ctx.region();
        String arn = arn(ctx, wanted.getDestinationName());
        LogDestination held = destinations.resolveDestination(arn, region);
        if (wanted.getAccessPolicy() == null || ctx.leaves(TYPE, props, "DestinationPolicy")) {
            wanted.setAccessPolicy(held.getAccessPolicy());
        }
        if (ctx.leaves(TYPE, props, "RoleArn", "TargetArn")) {
            wanted.setRoleArn(held.getRoleArn());
            wanted.setTargetArn(held.getTargetArn());
        }
        requirePolicy(wanted.getDestinationName(), held.getAccessPolicy(), wanted.getAccessPolicy(), ctx);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = put(MAPPER.createObjectNode().put("arn", arn).put("region", region), held);
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags), held.getTags());
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r), () -> {
            settle(arn, wanted, region);
            if (!ctx.leavesTags(r)) {
                retag(arn, region, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
            }
        });
    }

    private void undo(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        String arn = CfnRollback.snapshotText(before, "arn");
        if (!CfnRollback.takeTagsAlone(before)) {
            LogDestination prior = new LogDestination();
            prior.setTargetArn(CfnRollback.snapshotText(before, "target"));
            prior.setRoleArn(CfnRollback.snapshotText(before, "role"));
            prior.setAccessPolicy(CfnRollback.snapshotText(before, "policy"));
            settle(arn, prior, region);
        }
        retag(arn, region, CfnRollback.snapshotTagKeys(before), CfnRollback.snapshotTags(before));
        r.getAttributes().put(TAG_KEYS_ATTR, before.path("ownedTagKeys").toString());
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void settle(String arn, LogDestination wanted, String region) {
        LogDestination held = destinations.resolveDestination(arn, region);
        if (!Objects.equals(held.getTargetArn(), wanted.getTargetArn())
                || !Objects.equals(held.getRoleArn(), wanted.getRoleArn())
                || !Objects.equals(held.getAccessPolicy(), wanted.getAccessPolicy())) {
            destinations.putDestinationWithPolicy(held.getDestinationName(), wanted.getTargetArn(),
                    wanted.getRoleArn(), wanted.getAccessPolicy(), null, region);
        }
    }

    /** A policy that the stack goes back to was taken before, so only the caller's right to put it is asked. */
    private void requirePolicy(String name, String held, String policy, ProvisionContext ctx) {
        if (policy != null && !policy.equals(held)) {
            access.require("logs:PutDestinationPolicy", MAPPER.createObjectNode().put("destinationName", name)
                    .put("accessPolicy", policy), ctx.region());
            if (!ctx.takesFormerValues()) {
                destinations.requireAccountGrants(policy);
            }
        }
    }

    private void retag(String arn, String region, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(destinations.listDestinationTags(arn, region), managed, tags,
                keys -> destinations.untagDestination(arn, keys, region),
                changed -> destinations.tagDestination(arn, changed, region));
    }

    private boolean exists(String arn, String region) {
        try {
            destinations.resolveDestination(arn, region);
            return true;
        } catch (AwsException absent) {
            if ("ResourceNotFoundException".equals(absent.getErrorCode())) {
                return false;
            }
            throw absent;
        }
    }

    private static String arn(ProvisionContext ctx, String name) {
        return new AwsArnUtils.Arn(AwsRegions.partitionFor(ctx.region()), "logs", ctx.region(), ctx.accountId(),
                CloudWatchLogsResourceType.DESTINATION.prefix() + name).toString();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("log destination", physicalId,
                () -> destinations.deleteDestination(physicalId, region), "ResourceNotFoundException");
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> put(before, destinations.resolveDestination(
                CfnRollback.snapshotText(before, "arn"), CfnRollback.snapshotText(before, "region"))));
    }

    private static ObjectNode put(ObjectNode snapshot, LogDestination held) {
        return snapshot.put("target", held.getTargetArn()).put("role", held.getRoleArn())
                .put("policy", held.getAccessPolicy());
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undo(resource);
        }
        return true;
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
}
