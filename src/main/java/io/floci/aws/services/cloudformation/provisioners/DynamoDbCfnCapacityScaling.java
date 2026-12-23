package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The scalable targets and target tracking policies a global table's capacity settings ask for, kept with Application
 * Auto Scaling for the table in the stack's Region.
 */
final class DynamoDbCfnCapacityScaling {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String NAMESPACE = "dynamodb";
    private static final String NOT_FOUND = "ObjectNotFoundException";

    /** The read or the write capacity of the table, or of one of its indexes. */
    record Capacity(String index, boolean read) {

        String resourceId(String tableName) {
            return "table/" + tableName + (index == null ? "" : "/index/" + index);
        }

        String dimension() {
            return "dynamodb:" + (index == null ? "table" : "index") + (read ? ":ReadCapacityUnits" : ":WriteCapacityUnits");
        }

        String metric() {
            return read ? "DynamoDBReadCapacityUtilization" : "DynamoDBWriteCapacityUtilization";
        }

        String policyName(String tableName) {
            return metric() + ":" + resourceId(tableName);
        }
    }

    record Setting(Capacity capacity, int min, int max, TargetTrackingConfiguration tracking) {
    }

    /** What the new and the previous template scale. */
    record Declared(List<Setting> now, List<Setting> before) {

        private Set<Capacity> dropped() {
            Set<Capacity> dropped = new LinkedHashSet<>(before.stream().map(Setting::capacity).toList());
            now.forEach(setting -> dropped.remove(setting.capacity()));
            return dropped;
        }
    }

    private final ApplicationAutoScalingService scaling;

    DynamoDbCfnCapacityScaling(ApplicationAutoScalingService scaling) {
        this.scaling = scaling;
    }

    /** Ends the scaling the template no longer has, which would go on changing a capacity that is fixed now. */
    void removeDropped(String tableName, Declared declared, String region) {
        declared.dropped().forEach(capacity -> deregister(tableName, capacity, region));
    }

    void apply(String tableName, Declared declared, String region) {
        declared.now().forEach(setting -> apply(tableName, setting, region));
    }

    void removeAll(String tableName, String region) {
        String table = "table/" + tableName;
        for (ScalableTarget target : scaling.describeScalableTargets(NAMESPACE, List.of(), null, region)) {
            if (target.getResourceId().equals(table) || target.getResourceId().startsWith(table + "/index/")) {
                CfnDeletes.safeDelete("Scalable target", target.getResourceId(),
                        () -> scaling.deregisterScalableTarget(NAMESPACE, target.getResourceId(),
                                target.getScalableDimension(), region), NOT_FOUND);
            }
        }
    }

    /** What {@link #restore} puts back: every capacity either template scales, as it is before the update. */
    ArrayNode snapshot(String tableName, Declared declared, String region) {
        ArrayNode snapshot = MAPPER.createArrayNode();
        Stream.concat(declared.now().stream(), declared.before().stream()).map(Setting::capacity).distinct()
                .forEach(capacity -> snapshot.add(snapshot(tableName, capacity, region)));
        return snapshot;
    }

    private ObjectNode snapshot(String tableName, Capacity capacity, String region) {
        ObjectNode entry = MAPPER.createObjectNode().put("index", capacity.index()).put("read", capacity.read());
        List<ScalableTarget> targets = scaling.describeScalableTargets(NAMESPACE,
                List.of(capacity.resourceId(tableName)), capacity.dimension(), region);
        if (!targets.isEmpty()) {
            entry.put("min", targets.getFirst().getMinCapacity()).put("max", targets.getFirst().getMaxCapacity());
            List<ScalingPolicy> policies = policies(tableName, capacity, region);
            if (!policies.isEmpty()) {
                entry.set("tracking", MAPPER.valueToTree(policies.getFirst().getTargetTrackingConfiguration()));
            }
        }
        return entry;
    }

    void restore(String tableName, JsonNode snapshot, String region) {
        for (JsonNode entry : snapshot) {
            Capacity capacity = new Capacity(JsonNodes.asText(entry.get("index"), null), entry.get("read").asBoolean());
            if (!entry.has("min")) {
                deregister(tableName, capacity, region);
                continue;
            }
            Setting setting = new Setting(capacity, entry.get("min").asInt(), entry.get("max").asInt(),
                    entry.has("tracking") ? MAPPER.convertValue(entry.get("tracking"), TargetTrackingConfiguration.class)
                            : null);
            apply(tableName, setting, region);
            if (setting.tracking() == null && !policies(tableName, capacity, region).isEmpty()) {
                scaling.deleteScalingPolicy(capacity.policyName(tableName), NAMESPACE, capacity.resourceId(tableName),
                        capacity.dimension(), region);
            }
        }
    }

    private void apply(String tableName, Setting setting, String region) {
        Capacity capacity = setting.capacity();
        String resourceId = capacity.resourceId(tableName);
        scaling.registerScalableTarget(NAMESPACE, resourceId, capacity.dimension(), setting.min(), setting.max(), null,
                null, null, region);
        if (setting.tracking() != null) {
            PredefinedMetricSpecification metric = new PredefinedMetricSpecification();
            metric.setPredefinedMetricType(capacity.metric());
            setting.tracking().setPredefinedMetricSpecification(metric);
            scaling.putScalingPolicy(capacity.policyName(tableName), "TargetTrackingScaling", NAMESPACE, resourceId,
                    capacity.dimension(), setting.tracking(), null, region);
        }
    }

    private List<ScalingPolicy> policies(String tableName, Capacity capacity, String region) {
        return scaling.describeScalingPolicies(NAMESPACE, capacity.resourceId(tableName), capacity.dimension(),
                List.of(capacity.policyName(tableName)), region);
    }

    private void deregister(String tableName, Capacity capacity, String region) {
        CfnDeletes.safeDelete("Scalable target", capacity.resourceId(tableName),
                () -> scaling.deregisterScalableTarget(NAMESPACE, capacity.resourceId(tableName), capacity.dimension(),
                        region), NOT_FOUND);
    }
}
