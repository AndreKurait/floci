package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftResourceType;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.ScheduledAction;
import io.floci.aws.services.redshift.model.Snapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Redshift's manual snapshots, their copy grants and schedules, and the actions that pause and resume a cluster. */
@ApplicationScoped
public class RedshiftSnapshotCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String ACTION = "AWS::Redshift::ScheduledAction";
    private static final String SNAPSHOT = "AWS::Redshift::Snapshot";
    private static final String GRANT = "AWS::Redshift::SnapshotCopyGrant";
    private static final String SCHEDULE = "AWS::Redshift::SnapshotSchedule";
    /** How many of an action's next runs DescribeScheduledActions gives. */
    private static final int NEXT_INVOCATIONS = 5;

    private final RedshiftService redshift;
    private final RedshiftScheduledActionService actions;
    private final CfnResourceAccess access;

    @Inject
    public RedshiftSnapshotCfnProvisioner(RedshiftService redshift, RedshiftScheduledActionService actions,
                                          CfnResourceAccess access) {
        this.redshift = redshift;
        this.actions = actions;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ACTION, SNAPSHOT, GRANT, SCHEDULE);
    }

    @Override
    public Map<String, Set<String>> listAttributes() {
        return Map.of(ACTION, Set.of("NextInvocations"));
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
            case ACTION -> action(r, values, creates, ctx);
            case SNAPSHOT -> snapshot(r, values, tags, creates, ctx);
            case GRANT -> grant(r, values, tags, creates, ctx);
            case SCHEDULE -> schedule(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void action(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        ScheduledAction action = new ScheduledAction();
        action.setScheduledActionName(text(values, "ScheduledActionName"));
        action.setIamRole(text(values, "IamRole"));
        action.setSchedule(text(values, "Schedule"));
        action.setDescription(text(values, "ScheduledActionDescription"));
        action.setStartTime(time(values, "StartTime"));
        action.setEndTime(time(values, "EndTime"));
        target(action, values.path("TargetAction"));
        requireTarget(action, creates ? null : actions.getScheduledAction(r.getPhysicalId()), ctx.region());
        Boolean enable = flag(values, "Enable");
        if (creates) {
            action.setEnabled(!Boolean.FALSE.equals(enable));
            create(ACTION, action.getScheduledActionName(), "ScheduledActionAlreadyExists",
                    () -> actions.createScheduledAction(action));
            r.setPhysicalId(action.getScheduledActionName());
        } else {
            change(r, null, Map.of(), ctx, () -> actions.modifyScheduledAction(action, enable));
        }
        ScheduledAction now = actions.getScheduledAction(r.getPhysicalId());
        r.getAttributes().put("State", now.isEnabled() ? "ACTIVE" : "DISABLED");
        r.getAttributes().put("NextInvocations", actions.upcomingInvocations(now, NEXT_INVOCATIONS).stream()
                .map(Instant::toString).collect(Collectors.joining(",")));
    }

    /** Redshift takes one operation, of which a cluster that is resized on a schedule is not supported here. */
    private static void target(ScheduledAction action, JsonNode target) {
        if (target.isEmpty()) {
            return;
        }
        String type = target.propertyNames().iterator().next();
        if (target.size() > 1) {
            throw new AwsException("InvalidScheduledAction", "TargetAction must set exactly one member.", 400);
        }
        if (!ScheduledAction.PAUSE_CLUSTER.equals(type) && !ScheduledAction.RESUME_CLUSTER.equals(type)) {
            throw new AwsException("ScheduledActionTypeUnsupported",
                    "Scheduled " + type + " actions are not supported.", 400);
        }
        action.setTargetActionType(type);
        action.setClusterIdentifier(text(target.path(type), "ClusterIdentifier"));
    }

    /**
     * Requires the operation that {@code action} runs on its cluster, as CreateScheduledAction and
     * ModifyScheduledAction need it of their caller. An update that leaves both as {@code held} has them needs none.
     */
    private void requireTarget(ScheduledAction action, ScheduledAction held, String region) {
        if (action.getTargetActionType() == null || held != null
                && action.getTargetActionType().equals(held.getTargetActionType())
                && Objects.equals(action.getClusterIdentifier(), held.getClusterIdentifier())) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.putObject("TargetAction").putObject(action.getTargetActionType())
                .put("ClusterIdentifier", action.getClusterIdentifier());
        access.requireAction("redshift:" + action.getTargetActionType(), held == null
                ? "redshift:CreateScheduledAction" : "redshift:ModifyScheduledAction", request, region);
    }

    private static Instant time(JsonNode values, String name) {
        String time = text(values, name);
        if (time == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(time).toInstant();
        } catch (DateTimeParseException e) {
            throw new AwsException("InvalidParameterValue", name + " must be an ISO 8601 timestamp.", 400);
        }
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
            case ACTION -> actions.getScheduledAction(physicalId);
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
            case ACTION -> {
                ScheduledAction action = MAPPER.convertValue(held, ScheduledAction.class);
                requireTarget(action, actions.getScheduledAction(physicalId), region);
                actions.restoreScheduledAction(action);
            }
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
                case ACTION -> actions.deleteScheduledAction(physicalId);
                case SNAPSHOT -> redshift.deleteSnapshot(name(resourceType, physicalId), cluster(physicalId));
                case GRANT -> redshift.deleteSnapshotCopyGrant(name(resourceType, physicalId));
                default -> redshift.deleteSnapshotSchedule(name(resourceType, physicalId));
            }
        }, "ScheduledActionNotFound", "ClusterSnapshotNotFound", "SnapshotCopyGrantNotFoundFault",
                "SnapshotScheduleNotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
