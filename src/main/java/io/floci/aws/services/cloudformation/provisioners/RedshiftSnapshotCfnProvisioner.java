package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftResourceType;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Snapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Redshift's manual snapshots, their copy grants and their schedules. */
@ApplicationScoped
public class RedshiftSnapshotCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String SNAPSHOT = "AWS::Redshift::Snapshot";
    private static final String GRANT = "AWS::Redshift::SnapshotCopyGrant";
    private static final String SCHEDULE = "AWS::Redshift::SnapshotSchedule";

    private final RedshiftService redshift;
    private final CfnOperationCaller operationCaller;
    private final RedshiftKeyAccess keyAccess;

    @Inject
    public RedshiftSnapshotCfnProvisioner(RedshiftService redshift, CfnOperationCaller operationCaller,
                                          RedshiftKeyAccess keyAccess) {
        this.redshift = redshift;
        this.operationCaller = operationCaller;
        this.keyAccess = keyAccess;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SNAPSHOT, GRANT, SCHEDULE);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(SNAPSHOT, Set.of("Port"), SCHEDULE, Set.of("AssociatedClusterCount"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case SNAPSHOT -> snapshot(r, values, tags, creates, ctx);
            case GRANT -> grant(r, values, tags, creates, ctx);
            case SCHEDULE -> schedule(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void snapshot(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String name = text(values, "SnapshotIdentifier");
        Integer retention = number(values, "ManualSnapshotRetentionPeriod");
        if (creates) {
            create(SNAPSHOT, name, "ClusterSnapshotAlreadyExists", () -> r.setPhysicalId(
                    redshift.createSnapshot(name, text(values, "ClusterIdentifier"), tags).getSnapshotArn()));
            redshift.modifyClusterSnapshot(name, retention);
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> redshift.modifyClusterSnapshot(name, retention));
        }
        Snapshot now = described(name);
        r.getAttributes().put("SnapshotArn", now.getSnapshotArn());
        r.getAttributes().put("Status", now.getStatus());
        r.getAttributes().put("SnapshotType", now.getSnapshotType());
        r.getAttributes().put("SnapshotCreateTime", Objects.toString(now.getSnapshotCreateTime(), ""));
        r.getAttributes().put("Port", String.valueOf(now.getPort()));
        r.getAttributes().put("MasterUsername", now.getMasterUsername());
        r.getAttributes().put("OwnerAccount", AwsArnUtils.parse(now.getSnapshotArn()).accountId());
    }

    private Snapshot described(String name) {
        return redshift.describeSnapshots(name, null).getFirst();
    }

    private void grant(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        String name = text(values, "SnapshotCopyGrantName");
        if (creates) {
            keyAccess.requireForCopyGrant(operationCaller.caller(ctx.region()), name, text(values, "KmsKeyId"),
                    ctx.region());
            create(GRANT, name, "SnapshotCopyGrantAlreadyExistsFault",
                    () -> redshift.createSnapshotCopyGrant(name, text(values, "KmsKeyId"), tags));
            r.setPhysicalId(arn(RedshiftResourceType.SNAPSHOT_COPY_GRANT, name, ctx));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    private void schedule(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String id = text(values, "ScheduleIdentifier");
        List<String> definitions = texts(values, "ScheduleDefinitions");
        if (creates) {
            create(SCHEDULE, id, "SnapshotScheduleAlreadyExists", () -> redshift.createSnapshotSchedule(id,
                    text(values, "ScheduleDescription"), definitions, tags));
            r.setPhysicalId(arn(RedshiftResourceType.SNAPSHOT_SCHEDULE, id, ctx));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> redshift.modifySnapshotSchedule(id, definitions));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("AssociatedClusterCount",
                String.valueOf(redshift.clustersUsingSnapshotSchedule(id).size()));
    }

    private static String arn(RedshiftResourceType type, String name, ProvisionContext ctx) {
        return AwsArnUtils.Arn.of("redshift", ctx.region(), ctx.accountId(), type.resource(name)).toString();
    }

    /** The name in {@code physicalId}, the ARN of a grant, a schedule or, after its cluster's, a snapshot. */
    private static String name(String resourceType, String physicalId) {
        String resource = AwsArnUtils.parse(physicalId).resource();
        String name = resource.substring(resource.indexOf(':') + 1);
        return SNAPSHOT.equals(resourceType) ? AwsArnUtils.afterLastSlash(name) : name;
    }

    private static String cluster(String snapshotArn) {
        String resource = AwsArnUtils.parse(snapshotArn).resource();
        return resource.substring(resource.indexOf(':') + 1, resource.lastIndexOf('/'));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case SNAPSHOT -> Map.of("retention",
                    described(name(resourceType, physicalId)).getManualSnapshotRetentionPeriod());
            case SCHEDULE -> Map.of("definitions", redshift.describeSnapshotSchedules(name(resourceType, physicalId),
                    null, null, null, null, null).items().getFirst().getScheduleDefinitions());
            default -> null;
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case SNAPSHOT -> redshift.modifyClusterSnapshot(name(resourceType, physicalId), number(held, "retention"));
            case SCHEDULE -> redshift.modifySnapshotSchedule(name(resourceType, physicalId),
                    texts(held, "definitions"));
            default -> { }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return redshift.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        redshift.createTags(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        redshift.deleteTags(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case SNAPSHOT -> redshift.deleteSnapshot(name(resourceType, physicalId), cluster(physicalId));
                case GRANT -> redshift.deleteSnapshotCopyGrant(name(resourceType, physicalId));
                default -> redshift.deleteSnapshotSchedule(name(resourceType, physicalId));
            }
        }, "ClusterSnapshotNotFound", "SnapshotCopyGrantNotFoundFault", "SnapshotScheduleNotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
