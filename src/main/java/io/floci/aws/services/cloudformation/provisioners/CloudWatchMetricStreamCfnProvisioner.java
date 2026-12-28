package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsJsonHandler;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Provisions {@code AWS::CloudWatch::MetricStream}, whose {@code Ref} is the stream's name. */
@ApplicationScoped
public class CloudWatchMetricStreamCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CloudWatch::MetricStream";
    private static final String SNAPSHOT_ATTR = "__FlociMetricStreamUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociMetricStreamTagKeys";
    private static final int NAME_MAX = 255;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchMetricStreamsService streams;

    @Inject
    public CloudWatchMetricStreamCfnProvisioner(CloudWatchMetricStreamsService streams) {
        this.streams = streams;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> streams.getMetricStream(id.getFirst(), region) != null);
    }

    /** {@code PutMetricStream} takes the whole definition, so an update clears what the template drops. */
    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "Name"), r.getLogicalId(), NAME_MAX,
                false, UnaryOperator.identity(), stub);
        boolean update = ctx.isUpdate() && !stub && !change.replaces();
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        MetricStream wanted = new MetricStream();
        wanted.setName(change.name());
        wanted.setFirehoseArn(ctx.resolveOptional(props, "FirehoseArn"));
        wanted.setRoleArn(ctx.resolveOptional(props, "RoleArn"));
        wanted.setOutputFormat(ctx.resolveOptional(props, "OutputFormat"));
        wanted.setIncludeLinkedAccountsMetrics(
                Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "IncludeLinkedAccountsMetrics")));
        wanted.setIncludeFilters(CloudWatchMetricsJsonHandler.parseStreamFiltersJson(
                ctx.engine().resolveNodeOmittingNoValue(props.path("IncludeFilters"))));
        wanted.setExcludeFilters(CloudWatchMetricsJsonHandler.parseStreamFiltersJson(
                ctx.engine().resolveNodeOmittingNoValue(props.path("ExcludeFilters"))));
        wanted.setStatisticsConfigurations(CloudWatchMetricsJsonHandler.parseStatisticsConfigurationsJson(
                ctx.engine().resolveNodeOmittingNoValue(props.path("StatisticsConfigurations"))));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String region = ctx.region();
        if (update) {
            update(r, wanted, tags, ctx);
        } else {
            if (exists(wanted.getName(), region)) {
                throw CfnExceptions.alreadyExists(TYPE, wanted.getName());
            }
            wanted.setTags(tags);
            publish(r, streams.putMetricStream(wanted, region));
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    private boolean exists(String name, String region) {
        try {
            streams.getMetricStream(name, region);
            return true;
        } catch (AwsException absent) {
            if ("ResourceNotFoundException".equals(absent.getErrorCode())) {
                return false;
            }
            throw absent;
        }
    }

    private void update(StackResource r, MetricStream wanted, Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        MetricStream held = streams.getMetricStream(wanted.getName(), region);
        String arn = held.getArn();
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("stream", MAPPER.valueToTree(held));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags),
                streams.listTagsForResource(arn, region));
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r), () -> {
            publish(r, ctx.changesTagsAlone(r) ? held : streams.putMetricStream(wanted, region));
            if (!ctx.leavesTags(r)) {
                retag(arn, region, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
            }
        });
    }

    private void undo(StackResource r) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        MetricStream before = MAPPER.convertValue(snapshot.path("stream"), MetricStream.class);
        before = CfnRollback.takeTagsAlone(snapshot) ? streams.getMetricStream(before.getName(), region)
                : streams.putMetricStream(before, region);
        publish(r, before);
        retag(before.getArn(), region, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private static void publish(StackResource r, MetricStream stream) {
        r.setPhysicalId(stream.getName());
        r.getAttributes().put("Arn", stream.getArn());
        r.getAttributes().put("CreationDate", Instant.ofEpochSecond(stream.getCreationDate()).toString());
        r.getAttributes().put("LastUpdateDate", Instant.ofEpochSecond(stream.getLastUpdateDate()).toString());
        r.getAttributes().put("State", stream.getState());
    }

    private void retag(String arn, String region, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(streams.listTagsForResource(arn, region), managed, tags,
                keys -> streams.untagResource(arn, keys, region), changed -> streams.tagResource(arn, changed, region));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        streams.deleteMetricStream(physicalId, region);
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
