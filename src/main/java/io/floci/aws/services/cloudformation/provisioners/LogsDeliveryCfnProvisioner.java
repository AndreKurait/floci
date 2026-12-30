package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsDeliveryService;
import io.floci.aws.services.cloudwatch.logs.model.Delivery;
import io.floci.aws.services.cloudwatch.logs.model.DeliverySource;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Logs::DeliverySource} and {@code AWS::Logs::DeliveryDestination}, whose {@code Ref} is the
 * name, and the {@code AWS::Logs::Delivery} between the two, whose {@code Ref} is its ID. Everything but the name of a
 * source changes in place, only the tags of a destination do, and a delivery keeps a setting the template drops, as
 * UpdateDeliveryConfiguration has no way to unset one.
 */
@ApplicationScoped
public class LogsDeliveryCfnProvisioner implements CfnSnapshotUndo {

    private static final String SOURCE = "AWS::Logs::DeliverySource";
    private static final String DESTINATION = "AWS::Logs::DeliveryDestination";
    private static final String DELIVERY = "AWS::Logs::Delivery";
    private static final String SNAPSHOT_ATTR = "__FlociLogsDeliveryUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchLogsDeliveryService deliveries;

    public LogsDeliveryCfnProvisioner(CloudWatchLogsDeliveryService deliveries) {
        this.deliveries = deliveries;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SOURCE, DESTINATION, DELIVERY);
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(SOURCE, Set.of("ResourceArns"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean namesHeld = DELIVERY.equals(type) || text(given, "Name").equals(ctx.priorPhysicalId());
        if (ctx.isUpdate() && namesHeld && !ctx.changes(type, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())) {
            update(r, ctx, given, tags);
        } else {
            create(r, given, tags, ctx.region());
        }
    }

    private void create(StackResource r, JsonNode given, Map<String, String> tags, String region) {
        String type = r.getResourceType();
        String name = text(given, "Name");
        // The Put operations take over what has the name; creating a resource does not.
        if (!DELIVERY.equals(type) && exists(type, name, region)) {
            throw CfnExceptions.alreadyExists(type, name);
        }
        switch (type) {
            case SOURCE -> putSource(r, given, tags, region);
            case DESTINATION -> {
                String arn = deliveries.putDeliveryDestination(name, text(given, "OutputFormat"),
                        text(given, "DestinationResourceArn"), text(given, "DeliveryDestinationType"), tags,
                        region).getArn();
                r.setPhysicalId(name);
                r.getAttributes().put("Arn", arn);
            }
            default -> {
                Delivery made = deliveries.createDelivery(text(given, "DeliverySourceName"),
                        text(given, "DeliveryDestinationArn"), recordFields(given), text(given, "FieldDelimiter"),
                        hiveCompatible(given), text(given, "S3SuffixPath"), tags, region);
                r.setPhysicalId(made.getId());
                r.getAttributes().put("DeliveryId", made.getId());
                r.getAttributes().put("Arn", made.getArn());
                r.getAttributes().put("DeliveryDestinationType", made.getDeliveryDestinationType());
            }
        }
    }

    /** Null {@code tags} leave the source the ones it has. */
    private void putSource(StackResource r, JsonNode given, Map<String, String> tags, String region) {
        DeliverySource source = deliveries.putDeliverySource(text(given, "Name"), text(given, "ResourceArn"),
                text(given, "LogType"), JsonNodes.asTextMap(given.path("DeliverySourceConfiguration")), tags, region);
        r.setPhysicalId(source.getName());
        r.getAttributes().put("Arn", source.getArn());
        r.getAttributes().put("ResourceArns", MAPPER.valueToTree(source.getResourceArns()).toString());
        r.getAttributes().put("Service", source.getService());
    }

    private void update(StackResource r, ProvisionContext ctx, JsonNode given, Map<String, String> tags) {
        String type = r.getResourceType();
        String id = ctx.priorPhysicalId();
        String region = ctx.region();
        if (!exists(type, id, region)) {
            throw CfnExceptions.notFound(type, id);
        }
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("before", settings(type, id, region));
        // Only the tags the previous template declared are the stack's to remove.
        Set<String> declared = ProvisionContext.resolveTags(ctx.priorProperties(), "Tags", ctx.priorEngine()).keySet();
        Set<String> touched = new HashSet<>(declared);
        touched.addAll(tags.keySet());
        CfnRollback.putTagSnapshot(snapshot, touched, deliveries.listTags(r.getAttributes().get("Arn"), region));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            if (SOURCE.equals(type)) {
                putSource(r, given, null, region);
            } else if (DELIVERY.equals(type)) {
                deliveries.updateDeliveryConfiguration(id, recordFields(given), text(given, "FieldDelimiter"),
                        hiveCompatible(given), text(given, "S3SuffixPath"), region);
            }
            retag(r, declared, tags, region);
        });
    }

    /** What an update in place can change besides the tags, under the names a template's properties are read by. */
    private ObjectNode settings(String type, String id, String region) {
        ObjectNode settings = MAPPER.createObjectNode();
        if (SOURCE.equals(type)) {
            DeliverySource source = deliveries.getDeliverySource(id, region);
            settings.put("Name", id).put("ResourceArn", source.getResourceArns().getFirst())
                    .put("LogType", source.getLogType())
                    .set("DeliverySourceConfiguration", MAPPER.valueToTree(source.getDeliverySourceConfiguration()));
        } else if (DELIVERY.equals(type)) {
            Delivery delivery = deliveries.getDelivery(id, region);
            settings.put("FieldDelimiter", delivery.getFieldDelimiter())
                    .put("S3EnableHiveCompatiblePath", delivery.getEnableHiveCompatiblePath())
                    .put("S3SuffixPath", delivery.getSuffixPath())
                    .set("RecordFields", MAPPER.valueToTree(delivery.getRecordFields()));
        }
        return settings;
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = CfnRollback.snapshotText(snapshot, "region");
        JsonNode before = snapshot.path("before");
        if (SOURCE.equals(resource.getResourceType())) {
            putSource(resource, before, null, region);
        } else if (DELIVERY.equals(resource.getResourceType())) {
            deliveries.restoreDeliveryConfiguration(resource.getPhysicalId(), recordFields(before),
                    text(before, "FieldDelimiter"), hiveCompatible(before), text(before, "S3SuffixPath"), region);
        }
        retag(resource, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot), region);
    }

    private void retag(StackResource r, Collection<String> managed, Map<String, String> tags, String region) {
        String arn = r.getAttributes().get("Arn");
        CfnRollback.reconcileTags(managed, tags, dropped -> deliveries.untag(arn, dropped, region),
                desired -> deliveries.tag(arn, desired, region));
    }

    private boolean exists(String type, String id, String region) {
        try {
            switch (type) {
                case SOURCE -> deliveries.getDeliverySource(id, region);
                case DESTINATION -> deliveries.getDeliveryDestination(id, region);
                default -> deliveries.getDelivery(id, region);
            }
            return true;
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }

    private static List<String> recordFields(JsonNode node) {
        JsonNode fields = node.path("RecordFields");
        return fields.isArray() ? fields.valueStream().map(JsonNodes::asText).toList() : null;
    }

    private static Boolean hiveCompatible(JsonNode node) {
        JsonNode value = node.path("S3EnableHiveCompatiblePath");
        return value.isMissingNode() || value.isNull() ? null : JsonNodes.asBoolean(value, false);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case SOURCE -> deliveries.deleteDeliverySource(physicalId, region);
                case DESTINATION -> deliveries.deleteDeliveryDestination(physicalId, region);
                default -> deliveries.deleteDelivery(physicalId, region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
