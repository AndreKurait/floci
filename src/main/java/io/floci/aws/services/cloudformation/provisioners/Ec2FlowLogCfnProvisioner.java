package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.FlowLogExtras;
import io.floci.aws.services.ec2.model.FlowLogTagFieldSpecification;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::EC2::FlowLog}, backed by {@link FlowLogService}.
 * Ref and {@code Fn::GetAtt [Flow, Id]} both yield the {@code fl-} id, matching AWS. {@code Tags}
 * live in the EC2 tag store, as a {@code CreateFlowLogs} TagSpecification's do, and an update
 * reconciles the keys the template owns on the reused log, keeping tags added outside the stack, as
 * AWS does. What an update changes is recorded in {@link CfnRollback#FLOW_LOG_UPDATE_SNAPSHOT_ATTR},
 * so a stack update that fails on a later resource puts the touched keys back. Every other property is
 * create-only: a change makes another log, and the old one is deleted once the stack update is done.
 */
@ApplicationScoped
public class Ec2FlowLogCfnProvisioner implements CfnResourceProvisioner {

    /** AWS's default when MaxAggregationInterval is omitted (10 minutes). */
    private static final int DEFAULT_MAX_AGGREGATION_INTERVAL = 600;

    /** The defaults createFlowLog applies when the template omits these, kept in step with it. */
    private static final String DEFAULT_RESOURCE_TYPE = "VPC";
    private static final String DEFAULT_TRAFFIC_TYPE = "ALL";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT_ATTR = CfnRollback.FLOW_LOG_UPDATE_SNAPSHOT_ATTR;

    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociEc2FlowLogTagKeys";

    private final FlowLogService flowLogService;
    private final Ec2Service ec2Service;
    private final CfnResourceAccess access;

    @Inject
    public Ec2FlowLogCfnProvisioner(FlowLogService flowLogService, Ec2Service ec2Service, CfnResourceAccess access) {
        this.flowLogService = flowLogService;
        this.ec2Service = ec2Service;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::FlowLog");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        // An update re-invokes provision with the prior physical id. Creating unconditionally
        // would leave a second flow log on every update and orphan the first, which then outlives
        // the stack, since delete only knows the id recorded last.
        String region = ctx.region();
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        // Every tag rule CreateTags applies (reserved keys, lengths, the count limit) is checked
        // before anything is created, so a bad tag fails the resource before a log exists.
        Ec2Service.validateNewResourceTags(Ec2Tags.validatedTags(desiredTags));
        // The ownership record this deployment replaces, kept in the rollback snapshot, since the
        // rollback walker keeps the attempted resource's attributes.
        String priorTagKeys = r.getAttributes().get(TAG_KEYS_ATTR);
        String existingId = r.getPhysicalId();
        boolean standing = false;
        if (existingId != null && !existingId.isBlank()) {
            FlowLog existing = flowLogService.describeFlowLogs(ctx.region(), List.of(existingId))
                    .stream().findFirst().orElse(null);
            standing = existing != null;
            // Every property except Tags is createOnly, so only the tags change on the reused log.
            if (existing != null && isAsDeclared(existing, props, ctx)) {
                r.getAttributes().put("Id", existingId);
                // Only the keys the last deployment wrote are the stack's to remove.
                Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
                CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
                    snapshotTags(r, region, existingId, owned, desiredTags, priorTagKeys);
                    Ec2Tags.reconcileOwned(ec2Service, region, existingId, MovedTags.dropped(owned, desiredTags),
                            ctx.givenTags(r, desiredTags));
                });
                Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
                return;
            }
        }
        JsonNode options = destinationOptionsBlock(props, ctx);
        String deliverLogsPermissionArn = ctx.resolveOptional(props, "DeliverLogsPermissionArn");
        ctx.requireCreate(r, props, standing);
        if (access.enforces() && FlowLogService.isLogDelivery(FlowLogService.effectiveLogDestinationType(
                ctx.resolveOptional(props, "LogDestinationType"), ctx.resolveOptional(props, "LogDestination"),
                ctx.resolveOptional(props, "LogGroupName")))) {
            access.requireAllowed(FlowLogService.CREATE_LOG_DELIVERY, "*", Map.of(), region);
        }
        FlowLog fl = flowLogService.createFlowLog(ctx.region(),
                ctx.resolveOptional(props, "ResourceId"),
                ctx.resolveOptional(props, "ResourceType"),
                ctx.resolveOptional(props, "TrafficType"),
                ctx.resolveOptional(props, "LogDestinationType"),
                ctx.resolveOptional(props, "LogDestination"),
                ctx.resolveOptional(props, "LogGroupName"),
                deliverLogsPermissionArn,
                ctx.resolveOptional(props, "LogFormat"),
                maxAggregationInterval(props, ctx),
                ctx.resolveOptional(options, "FileFormat"),
                ctx.resolveOptionalBoolean(options, "HiveCompatiblePartitions"),
                ctx.resolveOptionalBoolean(options, "PerHourPartition"),
                new FlowLogExtras(ctx.resolveOptional(props, "DeliverCrossAccountRole"),
                        tagFieldSpecifications(props, ctx)),
                (action, bucketArn) -> access.requireAllowed(action, bucketArn, Map.of(), region));
        String flowLogId = fl.getFlowLogId();
        r.setPhysicalId(flowLogId);
        r.getAttributes().put("Id", flowLogId);
        // A tag write that still fails deletes the new log rather than leaving it outside the stack.
        CfnRollback.guarded(r, ctx, true, () -> flowLogService.deleteFlowLogs(region, List.of(flowLogId)),
                () -> { }, () -> Ec2Tags.reconcileOwned(ec2Service, region, flowLogId, Set.of(), desiredTags));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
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

    /**
     * Undoes what the failed update recorded: deletes the log it made, or puts back the tag keys
     * it touched on the reused one. Without a snapshot the update changed nothing.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undoInPlace(resource);
        }
        return true;
    }

    /**
     * Records what the update is about to change on a reused log, only when a value or the owned key
     * set changes, so an unchanged reuse leaves no snapshot.
     */
    private void snapshotTags(StackResource r, String region, String flowLogId, Set<String> owned,
                              Map<String, String> desiredTags, String priorTagKeys) {
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, flowLogId);
        if (!Ec2Tags.changesOwned(owned, desiredTags, currentTags)) {
            return;
        }
        ObjectNode prior = MAPPER.createObjectNode();
        prior.put("region", region);
        prior.put("flowLogId", flowLogId);
        Ec2Tags.snapshotOwned(prior, owned, desiredTags, currentTags, priorTagKeys);
        r.getAttributes().put(SNAPSHOT_ATTR, prior.toString());
    }

    /**
     * Puts the touched keys of a reused log and its ownership record back from the snapshot. The
     * snapshot is removed only after the restore succeeds, so a failed one keeps it for the rollback
     * walker's retry.
     */
    private void undoInPlace(StackResource r) {
        JsonNode prior = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (prior == null) {
            return;
        }
        Ec2Tags.restoreOwned(ec2Service, JsonNodes.asText(prior.path("region")), JsonNodes.asText(prior.path("flowLogId")), r,
                TAG_KEYS_ATTR, prior);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    /**
     * Whether the stored log is the one the template describes. Compared as effective values on both sides:
     * createFlowLog defaults ResourceType, TrafficType and LogDestinationType when the template omits them, so an
     * unchanged template reads null here against a stored default. Other properties without a create-time default
     * stay null on both sides.
     */
    private static boolean isAsDeclared(FlowLog existing, JsonNode props, ProvisionContext ctx) {
        String destination = ctx.resolveOptional(props, "LogDestination");
        String groupName = ctx.resolveOptional(props, "LogGroupName");
        return isSame(existing.getResourceId(), ctx.resolveOptional(props, "ResourceId"))
                && isSame(existing.getResourceType(),
                        orDefault(ctx.resolveOptional(props, "ResourceType"), DEFAULT_RESOURCE_TYPE))
                && isSame(existing.getTrafficType(),
                        orDefault(ctx.resolveOptional(props, "TrafficType"), DEFAULT_TRAFFIC_TYPE))
                && isSame(existing.getLogDestinationType(), FlowLogService.effectiveLogDestinationType(
                        ctx.resolveOptional(props, "LogDestinationType"), destination, groupName))
                && isSame(existing.getLogDestination(), destination)
                && isSame(FlowLogService.effectiveLogGroupName(existing.getLogDestination(), existing.getLogGroupName()),
                        FlowLogService.effectiveLogGroupName(destination, groupName))
                && isSame(existing.getDeliverLogsPermissionArn(),
                        ctx.resolveOptional(props, "DeliverLogsPermissionArn"))
                && isSame(existing.getLogFormat(), ctx.resolveOptional(props, "LogFormat"))
                && isSame(existing.getDeliverCrossAccountRole(),
                        ctx.resolveOptional(props, "DeliverCrossAccountRole"))
                && isSame(describe(existing.getTagFieldSpecifications()), describe(tagFieldSpecifications(props, ctx)))
                && hasDeclaredOptions(existing, destinationOptionsBlock(props, ctx), ctx)
                && hasDeclaredInterval(existing, maxAggregationInterval(props, ctx));
    }

    /**
     * Only an s3 log stored before its options were kept has none to compare, so any template reuses it. A non-s3
     * log stores none unless sent, so its absence is a real default.
     */
    private static boolean hasDeclaredOptions(FlowLog existing, JsonNode options, ProvisionContext ctx) {
        return "s3".equals(existing.getLogDestinationType()) && existing.getDestinationFileFormat() == null
                || destinationOptions(existing.getDestinationFileFormat(), existing.getHiveCompatiblePartitions(),
                        existing.getPerHourPartition()).equals(destinationOptions(
                                ctx.resolveOptional(options, "FileFormat"),
                                ctx.resolveOptionalBoolean(options, "HiveCompatiblePartitions"),
                                ctx.resolveOptionalBoolean(options, "PerHourPartition")));
    }

    /**
     * A log stored with 0, never a valid interval, was created before an intrinsic was resolved here, so there is
     * no interval to compare.
     */
    private static boolean hasDeclaredInterval(FlowLog existing, int requested) {
        return existing.getMaxAggregationInterval() == 0 || existing.getMaxAggregationInterval() == requested;
    }

    private static int maxAggregationInterval(JsonNode props, ProvisionContext ctx) {
        Integer interval = ctx.resolveOptionalInt(props, "MaxAggregationInterval");
        return interval != null ? interval : DEFAULT_MAX_AGGREGATION_INTERVAL;
    }

    /** The DestinationOptions block, resolved whole first because an intrinsic such as Fn::If can supply it. */
    private static JsonNode destinationOptionsBlock(JsonNode props, ProvisionContext ctx) {
        JsonNode block = ctx.engine().resolvePropertyShape(props == null ? null : props.get("DestinationOptions"));
        if (block != null && !block.isNull() && !block.isMissingNode()) {
            // A call left unresolved, such as a Ref to a String parameter, is judged by what it yields.
            if (CloudFormationTemplateEngine.callsIntrinsic(block)) {
                block = ctx.engine().resolveNode(block);
            }
            CfnPropertyTypes.requireType("DestinationOptions", block, JsonNodeType.OBJECT);
        }
        return block;
    }

    /** The TagFieldSpecifications list, resolved whole first because an intrinsic such as Fn::If can supply it. */
    private static List<FlowLogTagFieldSpecification> tagFieldSpecifications(JsonNode props, ProvisionContext ctx) {
        JsonNode block = ctx.engine().resolvePropertyShape(props == null ? null : props.get("TagFieldSpecifications"));
        List<FlowLogTagFieldSpecification> specifications = new ArrayList<>();
        if (block == null || block.isNull() || block.isMissingNode()) {
            return specifications;
        }
        if (CloudFormationTemplateEngine.callsIntrinsic(block)) {
            block = ctx.engine().resolveNode(block);
        }
        CfnPropertyTypes.requireType("TagFieldSpecifications", block, JsonNodeType.ARRAY);
        for (JsonNode item : block) {
            CfnPropertyTypes.requireType("TagFieldSpecifications", item, JsonNodeType.OBJECT);
            specifications.add(new FlowLogTagFieldSpecification(ctx.resolveOptional(item, "ResourceType"),
                    ctx.resolveStringList(item, "TagKeys")));
        }
        return specifications;
    }

    /** The specifications as one string, so a stored list and a requested one compare as the template wrote them. */
    private static String describe(List<FlowLogTagFieldSpecification> specifications) {
        StringBuilder described = new StringBuilder();
        if (specifications != null) {
            for (FlowLogTagFieldSpecification specification : specifications) {
                described.append(specification.getResourceType()).append(':')
                        .append(String.join(",", specification.getTagKeys())).append(';');
            }
        }
        return described.toString();
    }

    /** The three options with createFlowLog's defaults applied, so omitted and default compare equal. */
    private static String destinationOptions(String fileFormat, Boolean hive, Boolean perHour) {
        return FlowLogService.effectiveFileFormat(fileFormat) + "/" + Boolean.TRUE.equals(hive) + "/"
                + Boolean.TRUE.equals(perHour);
    }

    private static String orDefault(String requested, String fallback) {
        return requested == null || requested.isBlank() ? fallback : requested;
    }

    /** An absent and a blank value are the same; adding a property, dropping one and altering one are changes. */
    private static boolean isSame(String existing, String requested) {
        return Objects.equals(existing == null || existing.isBlank() ? null : existing,
                requested == null || requested.isBlank() ? null : requested);
    }

    /**
     * Without this the flow log outlives its stack and keeps showing up in DescribeFlowLogs. Ending the delivery of
     * one to Amazon S3 or Amazon Data Firehose needs the right its own DeleteFlowLogs asks its caller for.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        if (access.enforces() && flowLogService.describeFlowLogs(region, List.of(physicalId)).stream()
                .anyMatch(log -> FlowLogService.isLogDelivery(log.getLogDestinationType()))) {
            access.requireAllowed(FlowLogService.DELETE_LOG_DELIVERY, "*", Map.of(), region);
        }
        flowLogService.deleteFlowLogs(region, List.of(physicalId));
    }
}
