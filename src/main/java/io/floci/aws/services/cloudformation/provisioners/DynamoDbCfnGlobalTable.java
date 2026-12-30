package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.applicationautoscaling.ScalingConfigurationParser;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.provisioners.DynamoDbCfnCapacityScaling.Capacity;
import io.floci.aws.services.cloudformation.provisioners.DynamoDbCfnCapacityScaling.Setting;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The properties of an {@code AWS::DynamoDB::GlobalTable} as an {@code AWS::DynamoDB::Table} names them. The replica in
 * the stack's Region is the table Floci creates, so its entry in {@code Replicas} gives the settings a global table has
 * per replica, and the throughput settings of the whole table and of that entry become the table's own.
 */
final class DynamoDbCfnGlobalTable {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The settings of a replica that a table has under the same name. */
    private static final List<String> REPLICA_SETTINGS = List.of("ContributorInsightsSpecification",
            "DeletionProtectionEnabled", DynamoDbCfnReplicaMembership.PROTECTION, "KinesisStreamSpecification",
            "PointInTimeRecoverySpecification", "TableClass", "Tags");
    private static final String INDEXES = "GlobalSecondaryIndexes";
    private static final String ON_DEMAND = "PAY_PER_REQUEST";
    /** What CreateTable gives a provisioned table that names no capacity. */
    private static final long DEFAULT_UNITS = 5;

    /** Null units are not declared. */
    private record Units(Long read, Long write) {

        boolean declared() {
            return read != null || write != null;
        }

        ObjectNode orElse(long defaultRead, long defaultWrite) {
            return MAPPER.createObjectNode().put("ReadCapacityUnits", read == null ? defaultRead : read)
                    .put("WriteCapacityUnits", write == null ? defaultWrite : write);
        }
    }

    private final CloudFormationTemplateEngine engine;
    /** The table before the update, also for the previous template, as a capacity that scaled is no change; or null. */
    private final TableDefinition current;

    private DynamoDbCfnGlobalTable(CloudFormationTemplateEngine engine, TableDefinition current) {
        this.engine = engine;
        this.current = current;
    }

    /**
     * @param replica the entry of {@code Replicas} for the stack's Region, or null
     * @param current the table before the update, or null where there is none
     */
    static JsonNode asTable(JsonNode props, JsonNode replica, CloudFormationTemplateEngine engine,
                            TableDefinition current) {
        return props == null || !props.isObject() ? props
                : new DynamoDbCfnGlobalTable(engine, current).asTable(props, replica);
    }

    /** The capacities of the table and its indexes that scale; an on-demand table has none. */
    static List<Setting> scaling(JsonNode props, JsonNode replica, CloudFormationTemplateEngine engine) {
        return props == null || !props.isObject() || ON_DEMAND.equals(engine.resolve(props.get("BillingMode")))
                ? List.of() : new DynamoDbCfnGlobalTable(engine, null).scaling(props, replica);
    }

    private List<Setting> scaling(JsonNode props, JsonNode replica) {
        List<Setting> settings = new ArrayList<>();
        addScaling(settings, null, props, replica);
        Map<String, JsonNode> replicaIndexes = replicaIndexes(replica);
        for (JsonNode index : items(props, INDEXES)) {
            String name = engine.resolve(index.get("IndexName"));
            addScaling(settings, name, index, replicaIndexes.get(name));
        }
        return settings;
    }

    private void addScaling(List<Setting> settings, String index, JsonNode owner, JsonNode replicaOwner) {
        JsonNode read = replicaFirst(owner, replicaOwner, "ReadProvisionedThroughputSettings");
        if (number(read, "ReadCapacityUnits") == null) {
            addScaling(settings, new Capacity(index, true), object(read, "ReadCapacityAutoScalingSettings"));
        }
        addScaling(settings, new Capacity(index, false), object(
                object(owner, "WriteProvisionedThroughputSettings"), "WriteCapacityAutoScalingSettings"));
    }

    private void addScaling(List<Setting> settings, Capacity capacity, JsonNode declared) {
        if (declared == null) {
            return;
        }
        JsonNode tracking = engine.resolveNode(declared.get("TargetTrackingScalingPolicyConfiguration"));
        if (tracking == null || !tracking.isObject()) {
            throw missing("TargetTrackingScalingPolicyConfiguration");
        }
        settings.add(new Setting(capacity, limit(declared, "MinCapacity"), limit(declared, "MaxCapacity"),
                ScalingConfigurationParser.parseTargetTracking(tracking, MAPPER)));
    }

    private int limit(JsonNode declared, String member) {
        Long limit = number(declared, member);
        if (limit == null) {
            throw missing(member);
        }
        return Math.toIntExact(limit);
    }

    private static AwsException missing(String member) {
        return new AwsException("InvalidRequest", "Required property [" + member + "] not found", 400);
    }

    private Map<String, JsonNode> replicaIndexes(JsonNode replica) {
        Map<String, JsonNode> indexes = new HashMap<>();
        items(replica, INDEXES).forEach(index -> indexes.put(engine.resolve(index.get("IndexName")), index));
        return indexes;
    }

    private JsonNode asTable(JsonNode props, JsonNode replica) {
        ObjectNode table = (ObjectNode) props.deepCopy();
        for (String setting : REPLICA_SETTINGS) {
            if (replica != null && replica.has(setting)) {
                table.set(setting, replica.get(setting));
            }
        }
        setMaximums(table, props, replica);
        Map<String, JsonNode> replicaIndexes = replicaIndexes(replica);
        List<ObjectNode> indexes = items(props, INDEXES).stream()
                .filter(JsonNode::isObject).map(index -> (ObjectNode) index.deepCopy()).toList();
        for (ObjectNode index : indexes) {
            JsonNode replicaIndex = replicaIndexes.get(engine.resolve(index.get("IndexName")));
            setMaximums(index, index, replicaIndex);
            if (replicaIndex != null && replicaIndex.has("ContributorInsightsSpecification")) {
                index.set("ContributorInsightsSpecification", replicaIndex.get("ContributorInsightsSpecification"));
            }
        }
        table.remove("ProvisionedThroughput");
        if (!ON_DEMAND.equals(engine.resolve(props.get("BillingMode")))) {
            setCapacity(table, props, replica, indexes, replicaIndexes);
        }
        if (!indexes.isEmpty()) {
            table.putArray(INDEXES).addAll(indexes);
        }
        return table;
    }

    private void setMaximums(ObjectNode target, JsonNode owner, JsonNode replicaOwner) {
        ObjectNode maximums = MAPPER.createObjectNode();
        JsonNode read = replicaFirst(owner, replicaOwner, "ReadOnDemandThroughputSettings");
        if (read != null && read.has("MaxReadRequestUnits")) {
            maximums.set("MaxReadRequestUnits", read.get("MaxReadRequestUnits"));
        }
        JsonNode write = object(owner, "WriteOnDemandThroughputSettings");
        if (write != null && write.has("MaxWriteRequestUnits")) {
            maximums.set("MaxWriteRequestUnits", write.get("MaxWriteRequestUnits"));
        }
        target.remove("OnDemandThroughput");
        if (!maximums.isEmpty()) {
            target.set("OnDemandThroughput", maximums);
        }
    }

    /**
     * Once the template declares any capacity, the table and each index get both units, as the API asks for them: one
     * that is not declared is the default for the table and the table's for an index.
     */
    private void setCapacity(ObjectNode table, JsonNode props, JsonNode replica, List<ObjectNode> indexes,
                             Map<String, JsonNode> replicaIndexes) {
        Units own = units(props, replica, current == null ? null : current.getProvisionedThroughput());
        List<Units> ofIndexes = new ArrayList<>();
        for (ObjectNode index : indexes) {
            String name = engine.resolve(index.get("IndexName"));
            ProvisionedThroughput now = current == null ? null
                    : current.findGsi(name).map(GlobalSecondaryIndex::getProvisionedThroughput).orElse(null);
            index.remove("ProvisionedThroughput");
            ofIndexes.add(units(index, replicaIndexes.get(name), now));
        }
        if (!own.declared() && ofIndexes.stream().noneMatch(Units::declared)) {
            return;
        }
        ObjectNode capacity = own.orElse(DEFAULT_UNITS, DEFAULT_UNITS);
        table.set("ProvisionedThroughput", capacity);
        for (int i = 0; i < indexes.size(); i++) {
            indexes.get(i).set("ProvisionedThroughput", ofIndexes.get(i).orElse(
                    capacity.get("ReadCapacityUnits").asLong(), capacity.get("WriteCapacityUnits").asLong()));
        }
    }

    private Units units(JsonNode owner, JsonNode replicaOwner, ProvisionedThroughput now) {
        JsonNode read = replicaFirst(owner, replicaOwner, "ReadProvisionedThroughputSettings");
        Long fixed = number(read, "ReadCapacityUnits");
        return new Units(fixed != null ? fixed : scaled(object(read, "ReadCapacityAutoScalingSettings"),
                        now == null ? 0 : now.getReadCapacityUnits()),
                scaled(object(object(owner, "WriteProvisionedThroughputSettings"), "WriteCapacityAutoScalingSettings"),
                        now == null ? 0 : now.getWriteCapacityUnits()));
    }

    /**
     * The capacity of a setting that scales: what the table has, within the limits, as registering them with
     * Application Auto Scaling leaves it. A table without provisioned capacity starts with {@code SeedCapacity}, or with
     * the minimum.
     */
    private Long scaled(JsonNode settings, long now) {
        if (settings == null) {
            return null;
        }
        Long min = number(settings, "MinCapacity");
        Long max = number(settings, "MaxCapacity");
        if (min == null || max == null) {
            throw missing(min == null ? "MinCapacity" : "MaxCapacity");
        }
        if (now > 0) {
            return Math.max(min, Math.min(max, now));
        }
        Long seed = number(settings, "SeedCapacity");
        return seed != null ? seed : min;
    }

    private Long number(JsonNode owner, String member) {
        String text = owner == null || !owner.hasNonNull(member) ? null : engine.resolve(owner.get(member));
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(text.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Value of property " + member + " must be an integer.", 400);
        }
    }

    private JsonNode replicaFirst(JsonNode owner, JsonNode replicaOwner, String property) {
        JsonNode own = object(replicaOwner, property);
        return own != null ? own : object(owner, property);
    }

    private JsonNode object(JsonNode owner, String property) {
        JsonNode value = owner == null ? null : engine.resolvePropertyShape(owner.get(property));
        return value == null || !value.isObject() ? null : value;
    }

    private List<JsonNode> items(JsonNode owner, String property) {
        JsonNode list = owner == null ? null : engine.resolvePropertyShape(owner.get(property));
        return list == null || !list.isArray() ? List.of()
                : list.valueStream().map(engine::resolvePropertyShape).toList();
    }
}
