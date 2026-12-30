package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code AWS::EC2::Snapshot}, whose {@code Ref} is the snapshot's ARN. Only its tags change in place: another volume or
 * description takes a new snapshot.
 */
@ApplicationScoped
public class Ec2SnapshotCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::EC2::Snapshot";
    private static final String UPDATE_SNAPSHOT = "__FlociEc2SnapshotUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2SnapshotTagKeys";
    /** How long the copy of a volume's data may take. */
    private static final Duration COPY_TIMEOUT = Duration.ofMinutes(15);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    @Inject
    public Ec2SnapshotCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(UPDATE_SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<Tag> newTags = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(newTags);
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            retag(r, tags, ctx);
        } else {
            take(r, given, newTags, ctx);
        }
        publish(r, find(ctx.region(), id(r.getPhysicalId())));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void take(StackResource r, JsonNode given, List<Tag> tags, ProvisionContext ctx) {
        String region = ctx.region();
        Snapshot taken = ec2.createSnapshot(region, JsonNodes.asText(given.path("VolumeId")),
                JsonNodes.asText(given.path("Description"), null), tags, false);
        String id = taken.getSnapshotId();
        r.setPhysicalId(AwsArnUtils.Arn.of("ec2", region, taken.getOwnerId(), "snapshot/" + id).toString());
        CfnRollback.guarded(r, ctx, true, () -> ec2.deleteSnapshot(region, id, false), () -> { },
                () -> awaitCompleted(region, id));
    }

    private void retag(StackResource r, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String id = id(r.getPhysicalId());
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = Ec2Tags.current(ec2, region, id);
        ObjectNode former = MAPPER.createObjectNode().put("region", region);
        Ec2Tags.snapshotOwned(former, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(UPDATE_SNAPSHOT, former.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r),
                () -> Ec2Tags.reconcileOwned(ec2, region, id, owned, tags, current));
    }

    /** A volume can be made from a snapshot only once it is completed, so the create ends then. */
    private void awaitCompleted(String region, String id) {
        Instant deadline = Instant.now().plus(COPY_TIMEOUT);
        String state = find(region, id).getState();
        while (!"completed".equals(state)) {
            if ("error".equals(state) || Instant.now().isAfter(deadline)) {
                throw new AwsException("NotStabilized", "Resource of type '" + TYPE + "' with identifier '" + id
                        + "' did not stabilize: it is " + state + ".", 400);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the snapshot " + id, e);
            }
            state = find(region, id).getState();
        }
    }

    private Snapshot find(String region, String id) {
        return ec2.describeSnapshots(region, List.of(id), List.of(), Map.of()).getFirst();
    }

    /** The snapshot an ARN names. The ID of a stub is no ARN and stays as it is: EC2 has no such snapshot. */
    private static String id(String physicalId) {
        return AwsArnUtils.resourceIfArnFor(physicalId, "ec2", "snapshot").orElse(physicalId);
    }

    private static void publish(StackResource r, Snapshot snapshot) {
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("SnapshotId", snapshot.getSnapshotId());
        r.getAttributes().put("VolumeSize", String.valueOf(snapshot.getVolumeSize()));
        r.getAttributes().put("Encrypted", String.valueOf(snapshot.isEncrypted()));
        r.getAttributes().put("OwnerId", snapshot.getOwnerId());
        r.getAttributes().put("Progress", snapshot.getProgress());
        r.getAttributes().put("StartTime", snapshot.getStartTime().toString());
        r.getAttributes().put("State", snapshot.getState());
        r.getAttributes().put("StorageTier", "standard");
    }

    /** A snapshot that a registered AMI uses is not deleted, and the delete fails. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("snapshot", physicalId, () -> ec2.deleteSnapshot(region, id(physicalId), false),
                "InvalidSnapshot.NotFound");
    }

    @Override
    public String snapshotAttribute() {
        return UPDATE_SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode former) {
        Ec2Tags.restoreOwned(ec2, CfnRollback.snapshotText(former, "region"), id(resource.getPhysicalId()), resource,
                TAG_KEYS_ATTR, former);
    }
}
