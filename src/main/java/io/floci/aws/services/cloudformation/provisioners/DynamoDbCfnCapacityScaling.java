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

import java.util.ArrayList;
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
    private static final String TARGET_TRACKING = "TargetTrackingScaling";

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

        /** Every capacity either template scales. */
        private List<Capacity> capacities() {
            return Stream.concat(now.stream(), before.stream()).map(Setting::capacity).distinct().toList();
        }
    }

    /** A request to Application Auto Scaling for one capacity. */
    record Call(String operation, ObjectNode body) {

        private static Call of(String operation, String resourceId, String dimension) {
            return new Call("application-autoscaling:" + operation, MAPPER.createObjectNode()
                    .put("ServiceNamespace", NAMESPACE).put("ResourceId", resourceId)
                    .put("ScalableDimension", dimension));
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
        for (ScalableTarget target : targets(tableName, region)) {
            CfnDeletes.safeDelete("Scalable target", target.getResourceId(),
                    () -> scaling.deregisterScalableTarget(NAMESPACE, target.getResourceId(),
                            target.getScalableDimension(), region), NOT_FOUND);
        }
    }

    /** The requests {@link #removeAll} stands for. */
    List<Call> removals(String tableName, String region) {
        List<Call> calls = new ArrayList<>();
        for (ScalableTarget target : targets(tableName, region)) {
            String resourceId = target.getResourceId();
            String dimension = target.getScalableDimension();
            if (!scaling.describeScalingPolicies(NAMESPACE, resourceId, dimension, null, region).isEmpty()) {
                calls.add(Call.of("DeleteScalingPolicy", resourceId, dimension));
            }
            calls.add(Call.of("DeregisterScalableTarget", resourceId, dimension));
        }
        return calls;
    }

    private List<ScalableTarget> targets(String tableName, String region) {
        String table = "table/" + tableName;
        return scaling.describeScalableTargets(NAMESPACE, List.of(), null, region).stream()
                .filter(target -> target.getResourceId().equals(table)
                        || target.getResourceId().startsWith(table + "/index/"))
                .toList();
    }

    /** The requests that give each capacity what the new template says of it, where it does not have that. */
    List<Call> changes(String tableName, Declared declared, String region) {
        return calls(tableName, snapshot(tableName, declared, region), wanted(declared));
    }

    /** The requests by which {@link #restore} undoes {@link #changes}. */
    List<Call> undoing(String tableName, Declared declared, String region) {
        return calls(tableName, wanted(declared), snapshot(tableName, declared, region));
    }

    /** Every capacity either template scales as the new one has it, in the order and form of a {@link #snapshot}. */
    private static ArrayNode wanted(Declared declared) {
        ArrayNode wanted = MAPPER.createArrayNode();
        for (Capacity capacity : declared.capacities()) {
            ObjectNode entry = entry(capacity);
            declared.now().stream().filter(setting -> setting.capacity().equals(capacity)).forEach(setting ->
                    entry.put("min", setting.min()).put("max", setting.max())
                            .set("tracking", MAPPER.valueToTree(tracking(setting))));
            wanted.add(entry);
        }
        return wanted;
    }

    private static List<Call> calls(String tableName, ArrayNode from, ArrayNode to) {
        List<Call> calls = new ArrayList<>();
        for (int i = 0; i < to.size(); i++) {
            JsonNode before = from.get(i);
            JsonNode after = to.get(i);
            Capacity capacity = capacity(after);
            String resourceId = capacity.resourceId(tableName);
            if (after.has("min") && !(after.get("min").equals(before.get("min"))
                    && after.get("max").equals(before.get("max")))) {
                Call register = Call.of("RegisterScalableTarget", resourceId, capacity.dimension());
                register.body().set("MinCapacity", after.get("min"));
                register.body().set("MaxCapacity", after.get("max"));
                calls.add(register);
            }
            if (after.has("tracking") && !after.get("tracking").equals(before.get("tracking"))) {
                Call put = Call.of("PutScalingPolicy", resourceId, capacity.dimension());
                put.body().put("PolicyName", capacity.policyName(tableName)).put("PolicyType", TARGET_TRACKING);
                calls.add(put);
            } else if (before.has("tracking") && !after.has("tracking")) {
                Call delete = Call.of("DeleteScalingPolicy", resourceId, capacity.dimension());
                delete.body().put("PolicyName", capacity.policyName(tableName));
                calls.add(delete);
            }
            if (before.has("min") && !after.has("min")) {
                calls.add(Call.of("DeregisterScalableTarget", resourceId, capacity.dimension()));
            }
        }
        return calls;
    }

    /** What {@link #restore} puts back: every capacity either template scales, as it is before the update. */
    ArrayNode snapshot(String tableName, Declared declared, String region) {
        ArrayNode snapshot = MAPPER.createArrayNode();
        declared.capacities().forEach(capacity -> snapshot.add(snapshot(tableName, capacity, region)));
        return snapshot;
    }

    /** The {@code snapshot} of the same capacities as they are now. */
    ArrayNode now(String tableName, JsonNode snapshot, String region) {
        ArrayNode now = MAPPER.createArrayNode();
        snapshot.forEach(entry -> now.add(snapshot(tableName, capacity(entry), region)));
        return now;
    }

    private static ObjectNode entry(Capacity capacity) {
        return MAPPER.createObjectNode().put("index", capacity.index()).put("read", capacity.read());
    }

    private static Capacity capacity(JsonNode entry) {
        return new Capacity(JsonNodes.asText(entry.get("index"), null), entry.get("read").asBoolean());
    }

    private ObjectNode snapshot(String tableName, Capacity capacity, String region) {
        ObjectNode entry = entry(capacity);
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
            Capacity capacity = capacity(entry);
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
            scaling.putScalingPolicy(capacity.policyName(tableName), TARGET_TRACKING, NAMESPACE, resourceId,
                    capacity.dimension(), tracking(setting), null, region);
        }
    }

    /** The setting's configuration with the metric of its capacity, which the template does not give. */
    private static TargetTrackingConfiguration tracking(Setting setting) {
        PredefinedMetricSpecification metric = new PredefinedMetricSpecification();
        metric.setPredefinedMetricType(setting.capacity().metric());
        setting.tracking().setPredefinedMetricSpecification(metric);
        return setting.tracking();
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
