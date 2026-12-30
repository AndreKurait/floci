package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsDeliveryService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsRequestShapes;
import io.floci.aws.services.cloudwatch.logs.model.Delivery;
import io.floci.aws.services.cloudwatch.logs.model.DeliveryDestination;
import io.floci.aws.services.cloudwatch.logs.model.DeliverySource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::Logs::DeliverySource} and {@code DeliveryDestination}, whose {@code Ref} is the name, and
 * the {@code AWS::Logs::Delivery} between the two, whose {@code Ref} is its ID.
 */
@ApplicationScoped
public class LogsDeliveryCfnProvisioner implements CfnResourceProvisioner {

    private static final String SOURCE = "AWS::Logs::DeliverySource";
    private static final String DESTINATION = "AWS::Logs::DeliveryDestination";
    private static final String DELIVERY = "AWS::Logs::Delivery";
    private static final String SNAPSHOT_ATTR = "__FlociLogsDeliveryUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociLogsDeliveryTagKeys";
    private static final int NAME_MAX = 60;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsDeliveryService deliveries;

    @Inject
    public LogsDeliveryCfnProvisioner(CloudWatchLogsDeliveryService deliveries) {
        this.deliveries = deliveries;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SOURCE, DESTINATION, DELIVERY);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(SOURCE, Set.of("ResourceArns"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = updates(r, props, ctx);
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case SOURCE -> source(r, sourceRequest(props, ctx), tags, update, ctx);
            case DESTINATION -> destination(r, destinationRequest(props, ctx), tags, update, ctx);
            case DELIVERY -> delivery(r, deliveryRequest(props, ctx), tags, update, ctx);
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    private static boolean updates(StackResource r, JsonNode props, ProvisionContext ctx) {
        String type = r.getResourceType();
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        boolean replaces = DELIVERY.equals(type) ? ctx.changes(type, props).requiresReplacement()
                : ctx.changes(type, props, ctx.resolveOptional(props, "Name"), r.getLogicalId(), NAME_MAX, false,
                        UnaryOperator.identity(), stub).replaces();
        return ctx.isUpdate() && !stub && !replaces;
    }

    private static ObjectNode sourceRequest(JsonNode props, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "name", ctx.resolveOptional(props, "Name"));
        put(request, "resourceArn", ctx.resolveOptional(props, "ResourceArn"));
        put(request, "logType", ctx.resolveOptional(props, "LogType"));
        JsonNode configuration = props == null ? null
                : ctx.engine().resolveNodeOmittingNoValue(props.get("DeliverySourceConfiguration"));
        if (configuration != null && !configuration.isEmpty()) {
            ObjectNode settings = request.putObject("deliverySourceConfiguration");
            configuration.properties().forEach(entry ->
                    settings.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        // PutDeliverySource requires a log type; the type needs one only where the resource sends several.
        CloudWatchLogsRequestShapes.check("PutDeliverySource",
                request.has("logType") ? request : request.deepCopy().put("logType", "-"));
        return request;
    }

    private static ObjectNode destinationRequest(JsonNode props, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "name", ctx.resolveOptional(props, "Name"));
        put(request, "outputFormat", ctx.resolveOptional(props, "OutputFormat"));
        put(request, "deliveryDestinationType", ctx.resolveOptional(props, "DeliveryDestinationType"));
        String resource = ctx.resolveOptional(props, "DestinationResourceArn");
        if (resource != null) {
            request.putObject("deliveryDestinationConfiguration").put("destinationResourceArn", resource);
        }
        CloudWatchLogsRequestShapes.check("PutDeliveryDestination", request);
        return request;
    }

    private static ObjectNode deliveryRequest(JsonNode props, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "deliverySourceName", ctx.resolveOptional(props, "DeliverySourceName"));
        put(request, "deliveryDestinationArn", ctx.resolveOptional(props, "DeliveryDestinationArn"));
        List<String> fields = ctx.resolveStringList(props, "RecordFields");
        if (!fields.isEmpty()) {
            fields.forEach(request.putArray("recordFields")::add);
        }
        put(request, "fieldDelimiter", ctx.resolveOptional(props, "FieldDelimiter"));
        ObjectNode s3 = MAPPER.createObjectNode();
        put(s3, "suffixPath", ctx.resolveOptional(props, "S3SuffixPath"));
        Boolean hive = ctx.resolveOptionalBoolean(props, "S3EnableHiveCompatiblePath");
        if (hive != null) {
            s3.put("enableHiveCompatiblePath", hive);
        }
        if (!s3.isEmpty()) {
            request.set("s3DeliveryConfiguration", s3);
        }
        CloudWatchLogsRequestShapes.check("CreateDelivery", request);
        return request;
    }

    private static void put(ObjectNode target, String member, String value) {
        if (value != null) {
            target.put(member, value);
        }
    }

    private void source(StackResource r, ObjectNode request, Map<String, String> tags, boolean update,
                        ProvisionContext ctx) {
        String name = text(request, "name");
        if (!update) {
            requireFree(SOURCE, name, () -> deliveries.getDeliverySource(name, ctx.region()));
            publishSource(r, putSource(request, tags, ctx.region()));
            return;
        }
        DeliverySource held = deliveries.getDeliverySource(name, ctx.region());
        ObjectNode before = MAPPER.createObjectNode().put("name", name)
                .put("resourceArn", held.getResourceArns().getFirst()).put("logType", held.getLogType());
        before.set("deliverySourceConfiguration", MAPPER.valueToTree(held.getDeliverySourceConfiguration()));
        inPlace(r, held.getArn(), before, tags, ctx,
                () -> publishSource(r, putSource(request, null, ctx.region())));
    }

    /** Null {@code tags} leave the source the ones it has. */
    private DeliverySource putSource(JsonNode request, Map<String, String> tags, String region) {
        Map<String, String> configuration = new LinkedHashMap<>();
        request.path("deliverySourceConfiguration").properties().forEach(entry ->
                configuration.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return deliveries.putDeliverySource(text(request, "name"), text(request, "resourceArn"),
                text(request, "logType"), configuration, tags, region);
    }

    private static void publishSource(StackResource r, DeliverySource source) {
        r.setPhysicalId(source.getName());
        r.getAttributes().put("Arn", source.getArn());
        r.getAttributes().put("ResourceArns", String.join(",", source.getResourceArns()));
        r.getAttributes().put("Service", source.getService());
    }

    /** Only the tags of a destination change in place. */
    private void destination(StackResource r, ObjectNode request, Map<String, String> tags, boolean update,
                             ProvisionContext ctx) {
        String name = text(request, "name");
        if (update) {
            inPlace(r, deliveries.getDeliveryDestination(name, ctx.region()).getArn(), MAPPER.createObjectNode(),
                    tags, ctx, () -> { });
            return;
        }
        requireFree(DESTINATION, name, () -> deliveries.getDeliveryDestination(name, ctx.region()));
        DeliveryDestination made = deliveries.putDeliveryDestination(name, text(request, "outputFormat"),
                text(request.path("deliveryDestinationConfiguration"), "destinationResourceArn"),
                text(request, "deliveryDestinationType"), tags, ctx.region());
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", made.getArn());
    }

    /** An update leaves a setting it drops as it is: {@code UpdateDeliveryConfiguration} has no way to unset one. */
    private void delivery(StackResource r, ObjectNode request, Map<String, String> tags, boolean update,
                          ProvisionContext ctx) {
        String region = ctx.region();
        JsonNode s3 = request.path("s3DeliveryConfiguration");
        List<String> fields = request.has("recordFields") ? fields(request) : null;
        if (!update) {
            Delivery made = deliveries.createDelivery(text(request, "deliverySourceName"),
                    text(request, "deliveryDestinationArn"), fields, text(request, "fieldDelimiter"), hive(s3),
                    text(s3, "suffixPath"), tags, region);
            r.setPhysicalId(made.getId());
            r.getAttributes().put("DeliveryId", made.getId());
            r.getAttributes().put("Arn", made.getArn());
            r.getAttributes().put("DeliveryDestinationType", made.getDeliveryDestinationType());
            return;
        }
        String id = ctx.priorPhysicalId();
        Delivery held = deliveries.getDelivery(id, region);
        ObjectNode before = MAPPER.createObjectNode().put("fieldDelimiter", held.getFieldDelimiter())
                .put("suffixPath", held.getSuffixPath())
                .put("enableHiveCompatiblePath", held.getEnableHiveCompatiblePath());
        held.getRecordFields().forEach(before.putArray("recordFields")::add);
        inPlace(r, held.getArn(), before, tags, ctx, () -> deliveries.updateDeliveryConfiguration(id, fields,
                text(request, "fieldDelimiter"), hive(s3), text(s3, "suffixPath"), region));
    }

    private static List<String> fields(JsonNode request) {
        return request.path("recordFields").valueStream().map(JsonNodes::asText).toList();
    }

    private static Boolean hive(JsonNode settings) {
        String value = text(settings, "enableHiveCompatiblePath");
        return value == null ? null : Boolean.valueOf(value);
    }

    private static String text(JsonNode node, String member) {
        return CfnRollback.snapshotText(node, member);
    }

    /** The {@code Put} operations take over what has the name; creating a resource does not. */
    private static void requireFree(String type, String name, Runnable read) {
        try {
            read.run();
        } catch (AwsException absent) {
            if ("ResourceNotFoundException".equals(absent.getErrorCode())) {
                return;
            }
            throw absent;
        }
        throw CfnExceptions.alreadyExists(type, name);
    }

    private void inPlace(StackResource r, String arn, ObjectNode before, Map<String, String> tags,
                         ProvisionContext ctx, Runnable write) {
        String region = ctx.region();
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("arn", arn).put("region", region);
        snapshot.set("before", before);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags), deliveries.listTags(arn, region));
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r), () -> {
            if (!ctx.changesTagsAlone(r)) {
                write.run();
            }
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
        String region = text(snapshot, "region");
        JsonNode before = snapshot.path("before");
        boolean tagsAlone = CfnRollback.takeTagsAlone(snapshot);
        if (!tagsAlone && SOURCE.equals(r.getResourceType())) {
            publishSource(r, putSource(before, null, region));
        } else if (!tagsAlone && DELIVERY.equals(r.getResourceType())) {
            deliveries.restoreDeliveryConfiguration(r.getPhysicalId(), fields(before), text(before, "fieldDelimiter"),
                    hive(before), text(before, "suffixPath"), region);
        }
        retag(text(snapshot, "arn"), region, CfnRollback.snapshotTagKeys(snapshot),
                CfnRollback.snapshotTags(snapshot));
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void retag(String arn, String region, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(deliveries.listTags(arn, region), managed, tags,
                keys -> deliveries.untag(arn, keys, region), changed -> deliveries.tag(arn, changed, region));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("log delivery", physicalId, () -> {
            switch (resourceType) {
                case SOURCE -> deliveries.deleteDeliverySource(physicalId, region);
                case DESTINATION -> deliveries.deleteDeliveryDestination(physicalId, region);
                default -> deliveries.deleteDelivery(physicalId, region);
            }
        }, "ResourceNotFoundException");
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
