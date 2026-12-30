package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.SuspendedState;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import static io.floci.aws.services.dynamodb.DynamoDbLegacyWriteEntries.invalid;

/**
 * DescribeTableReplicaAutoScaling and UpdateTableReplicaAutoScaling. DynamoDB keeps no auto scaling
 * settings of its own: they are Application Auto Scaling scalable targets and target tracking policies
 * on {@code table/<name>} and {@code table/<name>/index/<index>}, one set in each replica's region. So
 * the description is read from Application Auto Scaling and an update is written there, which keeps
 * these operations and that service's own APIs answering the same thing.
 *
 * <p>Write capacity is kept the same on every replica, so a table or index write update is applied in
 * every replica's region; read capacity is set per replica, so a read update applies to its region alone.
 */
@ApplicationScoped
public class DynamoDbReplicaAutoScalingService {

    static final String NAMESPACE = "dynamodb";
    static final String TABLE_READ = "dynamodb:table:ReadCapacityUnits";
    static final String TABLE_WRITE = "dynamodb:table:WriteCapacityUnits";
    static final String INDEX_READ = "dynamodb:index:ReadCapacityUnits";
    static final String INDEX_WRITE = "dynamodb:index:WriteCapacityUnits";
    static final String READ_METRIC = "DynamoDBReadCapacityUtilization";
    static final String WRITE_METRIC = "DynamoDBWriteCapacityUtilization";

    private static final String TARGET_TRACKING = "TargetTrackingScaling";

    private final DynamoDbService dynamoDbService;
    private final ApplicationAutoScalingService autoScaling;
    private final DynamoDbAutoScalingAccess access;
    private final ObjectMapper objectMapper;

    @Inject
    public DynamoDbReplicaAutoScalingService(DynamoDbService dynamoDbService,
                                             ApplicationAutoScalingService autoScaling,
                                             DynamoDbAutoScalingAccess access, ObjectMapper objectMapper) {
        this.dynamoDbService = dynamoDbService;
        this.autoScaling = autoScaling;
        this.access = access;
        this.objectMapper = objectMapper;
    }

    public ObjectNode describe(JsonNode request, String region) {
        return response(table(request, region));
    }

    /**
     * Every change is checked, against the request, against the targets that already exist and for {@code caller},
     * before any is applied, so a refused request leaves the settings of every replica as they were.
     */
    public ObjectNode update(JsonNode request, String region, Caller caller) {
        DynamoDbReplicaAutoScalingChecks.requireValid(tableName(request, region), request);
        plan(request, region, (regions, changes) -> requireMayUpdate(caller, regions, changes)).run();
        return response(table(request, region));
    }

    /**
     * Checks the auto scaling changes of an UpdateGlobalTableSettings and returns what applies them, once the
     * operation's other changes are checked too. DynamoDB sets them itself, but {@code caller} needs the permissions
     * to remove a scaling policy that is there, "so that the global tables service can remove the old scaling policy
     * before attaching the new policy to the table or secondary index"
     * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/gt_IAM.html).
     */
    Runnable planSettings(JsonNode request, String region, Caller caller) {
        DynamoDbReplicaAutoScalingChecks.requireValid(tableName(request, region), request);
        return plan(request, region, (regions, changes) -> requireMayReplace(caller, changes));
    }

    /**
     * Checks an update and returns what applies it, with {@code allowed} given the Region of each replica and the
     * changes, to refuse them.
     */
    private Runnable plan(JsonNode request, String region, BiConsumer<List<String>, List<Change>> allowed) {
        TableDefinition table = table(request, region);
        List<String> replicaRegions = replicaRegions(table);
        String tableResource = "table/" + table.getTableName();
        String failed = "Failed to update settings for global table with name: ‘" + table.getTableName() + "’";
        requireNoDuplicates(failed, request.path("GlobalSecondaryIndexUpdates"), "IndexName",
                "the global secondary indexes with names");
        requireNoDuplicates(failed, request.path("ReplicaUpdates"), "RegionName", "the regions");
        requireExisting(failed, table, replicaRegions, request);
        List<Change> changes = new ArrayList<>();
        JsonNode tableWrite = request.path("ProvisionedWriteCapacityAutoScalingUpdate");
        for (String replicaRegion : replicaRegions) {
            addChange(changes, replicaRegion, tableResource, TABLE_WRITE, WRITE_METRIC, tableWrite);
            for (JsonNode update : request.path("GlobalSecondaryIndexUpdates")) {
                addChange(changes, replicaRegion, indexResource(table, update.path("IndexName")), INDEX_WRITE,
                        WRITE_METRIC, update.path("ProvisionedWriteCapacityAutoScalingUpdate"));
            }
        }
        for (JsonNode update : request.path("ReplicaUpdates")) {
            String replicaRegion = JsonNodes.asText(update.path("RegionName"));
            addChange(changes, replicaRegion, tableResource, TABLE_READ, READ_METRIC,
                    update.path("ReplicaProvisionedReadCapacityAutoScalingUpdate"));
            for (JsonNode indexUpdate : update.path("ReplicaGlobalSecondaryIndexUpdates")) {
                addChange(changes, replicaRegion, indexResource(table, indexUpdate.path("IndexName")), INDEX_READ,
                        READ_METRIC, indexUpdate.path("ProvisionedReadCapacityAutoScalingUpdate"));
            }
        }
        for (Change change : changes) {
            change.requireSupported(failed);
        }
        allowed.accept(replicaRegions, changes);
        for (Change change : changes) {
            change.requireAcceptable();
        }
        return () -> changes.forEach(this::apply);
    }

    /**
     * Refuses a caller for whom DynamoDB may not make each request the update makes: the settings of every replica are
     * read, those named are set, and the policies and targets they take the place of or turn off are removed.
     */
    private void requireMayUpdate(Caller caller, List<String> replicaRegions, List<Change> changes) {
        for (String region : replicaRegions) {
            access.require(caller, "DescribeScalableTargets", null, null, region);
            access.require(caller, "DescribeScalingPolicies", null, null, region);
        }
        for (Change change : changes) {
            if (!change.turnsOff()) {
                require(caller, "RegisterScalableTarget", change);
                require(caller, "PutScalingPolicy", change);
            }
            if (!removedPolicies(change).isEmpty()) {
                require(caller, "DeleteScalingPolicy", change);
            }
            if (change.turnsOff() && change.existing() != null) {
                require(caller, "DeregisterScalableTarget", change);
            }
        }
    }

    private void requireMayReplace(Caller caller, List<Change> changes) {
        for (Change change : changes) {
            boolean policies = !policies(change).isEmpty();
            if (policies) {
                require(caller, "DeleteScalingPolicy", change);
            }
            if (policies || change.turnsOff() && change.existing() != null) {
                require(caller, "DeregisterScalableTarget", change);
            }
        }
    }

    private void require(Caller caller, String operation, Change change) {
        access.require(caller, operation, change.resourceId(), change.dimension(), change.region());
    }

    /** The policies {@code change} removes: all of a target it turns off, and those its own takes the place of. */
    private List<ScalingPolicy> removedPolicies(Change change) {
        return policies(change).stream()
                .filter(policy -> change.turnsOff() || !change.policyName().equals(policy.getPolicyName())
                        && TARGET_TRACKING.equals(policy.getPolicyType()))
                .toList();
    }

    private List<ScalingPolicy> policies(Change change) {
        return autoScaling.describeScalingPolicies(NAMESPACE, change.resourceId(), change.dimension(), null,
                change.region());
    }

    /** Every Region named must hold a replica and every index exist, all named in one refusal (AWS, measured). */
    private static void requireExisting(String prefix, TableDefinition table, List<String> replicaRegions,
                                        JsonNode request) {
        List<String> regions = new ArrayList<>();
        List<String> indexes = new ArrayList<>();
        for (JsonNode gsi : request.path("GlobalSecondaryIndexUpdates")) {
            collectMissingIndex(table, gsi.path("IndexName"), indexes);
        }
        for (JsonNode replica : request.path("ReplicaUpdates")) {
            String name = JsonNodes.asText(replica.path("RegionName"));
            if (!replicaRegions.contains(name) && !regions.contains(name)) {
                regions.add(name);
            }
            for (JsonNode index : replica.path("ReplicaGlobalSecondaryIndexUpdates")) {
                collectMissingIndex(table, index.path("IndexName"), indexes);
            }
        }
        if (!regions.isEmpty()) {
            throw new AwsException("ResourceNotFoundException",
                    prefix + " because a replica does not exist in regions: \u2018" + regions + "\u2019.", 400);
        }
        if (!indexes.isEmpty()) {
            throw new AwsException("ResourceNotFoundException",
                    prefix + " because the global secondary indexes with names: \u2018" + indexes + "\u2019 do not exist.",
                    400);
        }
    }

    private static void collectMissingIndex(TableDefinition table, JsonNode indexName, List<String> missing) {
        String name = JsonNodes.asText(indexName);
        if (table.findGsi(name).isEmpty() && !missing.contains(name)) {
            missing.add(name);
        }
    }

    private static String tableName(JsonNode request, String region) {
        return DynamoDbTableNames.resolveWithRegion(JsonNodes.asText(request.path("TableName")), region).name();
    }

    /** The global table a request names. A table without replicas is none, and DynamoDB answers as if it were missing. */
    private TableDefinition table(JsonNode request, String region) {
        String name = tableName(request, region);
        // As given: both resolve an ARN themselves and refuse one naming another account.
        String given = JsonNodes.asText(request.path("TableName"));
        if (dynamoDbService.findTable(given, region).filter(table -> !replicaRegions(table).isEmpty()).isEmpty()) {
            throw new AwsException("ResourceNotFoundException",
                    "Global table with name: '" + name + "' does not exist.", 400);
        }
        return dynamoDbService.describeTable(given, region);
    }

    /** A GSI or a Region named twice is refused, as the list of the repeated names (AWS, measured). */
    private static void requireNoDuplicates(String prefix, JsonNode entries, String member, String what) {
        Set<String> seen = new HashSet<>();
        List<String> repeated = new ArrayList<>();
        for (JsonNode entry : entries) {
            String name = JsonNodes.asText(entry.path(member), null);
            if (name != null && !seen.add(name) && !repeated.contains(name)) {
                repeated.add(name);
            }
        }
        if (!repeated.isEmpty()) {
            throw invalid(prefix + " because " + what + ": \u2018" + repeated + "\u2019 were specified more than once.");
        }
    }

    /** The regions holding a replica, in name order as AWS lists them: the home region and the replicas it tracks. */
    static List<String> replicaRegions(TableDefinition table) {
        TreeSet<String> regions = new TreeSet<>();
        if (table.getReplicaRegions() != null) {
            regions.addAll(table.getReplicaRegions());
        }
        if (table.getGlobalTableHomeRegion() != null) {
            regions.add(table.getGlobalTableHomeRegion());
        }
        return List.copyOf(regions);
    }

    private static String indexResource(TableDefinition table, JsonNode indexName) {
        String name = JsonNodes.asText(indexName);
        GlobalSecondaryIndex gsi = table.findGsi(name)
                .orElseThrow(() -> DynamoDbService.missingGsi(name, table.getTableName()));
        return indexResourceId(table.getTableName(), gsi.getIndexName());
    }

    private static String indexResourceId(String tableName, String indexName) {
        return "table/" + tableName + "/index/" + indexName;
    }

    private void addChange(List<Change> changes, String region, String resourceId, String dimension,
                           String metric, JsonNode update) {
        if (update.isObject()) {
            changes.add(new Change(region, resourceId, dimension, metric, update,
                    target(resourceId, dimension, region).orElse(null)));
        }
    }

    private void apply(Change change) {
        JsonNode update = change.update();
        SuspendedState suspended = null;
        Boolean disabled = flag(update.path("AutoScalingDisabled"));
        if (change.turnsOff()) {
            // Turning auto scaling off deregisters the target and its policies, in this Region (AWS, measured).
            if (change.existing() != null) {
                autoScaling.deregisterScalableTarget(NAMESPACE, change.resourceId(), change.dimension(), change.region());
            }
            return;
        }
        if (disabled != null) {
            suspended = new SuspendedState();
            suspended.setDynamicScalingInSuspended(disabled);
            suspended.setDynamicScalingOutSuspended(disabled);
            suspended.setScheduledScalingSuspended(change.existing() != null
                    && change.existing().getSuspendedState().isScheduledScalingSuspended());
        }
        autoScaling.registerScalableTarget(NAMESPACE, change.resourceId(), change.dimension(),
                units(update.path("MinimumUnits")), units(update.path("MaximumUnits")),
                JsonNodes.asText(update.path("AutoScalingRoleArn"), null), suspended, null, change.region());

        JsonNode policy = update.path("ScalingPolicyUpdate");
        if (policy.isObject()) {
            JsonNode configNode = policy.path("TargetTrackingScalingPolicyConfiguration");
            PredefinedMetricSpecification metric = new PredefinedMetricSpecification();
            metric.setPredefinedMetricType(change.metric());
            TargetTrackingConfiguration config = new TargetTrackingConfiguration();
            config.setTargetValue(configNode.path("TargetValue").asDouble());
            config.setPredefinedMetricSpecification(metric);
            config.setDisableScaleIn(flag(configNode.path("DisableScaleIn")));
            if (configNode.path("ScaleInCooldown").isNumber()) {
                config.setScaleInCooldown(configNode.path("ScaleInCooldown").asInt());
            }
            if (configNode.path("ScaleOutCooldown").isNumber()) {
                config.setScaleOutCooldown(configNode.path("ScaleOutCooldown").asInt());
            }
            autoScaling.putScalingPolicy(change.policyName(), TARGET_TRACKING, NAMESPACE, change.resourceId(),
                    change.dimension(), config, null, change.region());
            // An update replaces the dimension's policy rather than adding one beside it (AWS, measured).
            for (ScalingPolicy other : removedPolicies(change)) {
                autoScaling.deleteScalingPolicy(other.getPolicyName(), NAMESPACE, change.resourceId(),
                        change.dimension(), change.region());
            }
        }
    }

    private Optional<ScalableTarget> target(String resourceId, String dimension, String region) {
        return autoScaling.describeScalableTargets(NAMESPACE, List.of(resourceId), dimension, region)
                .stream().findFirst();
    }

    /** A boolean member, which the request check also lets through as the quoted word in any case; null if absent. */
    static Boolean flag(JsonNode node) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.isString() ? Boolean.valueOf(node.asString().equalsIgnoreCase("true")) : null;
    }

    private static Integer units(JsonNode node) {
        return node.isNumber() ? (int) node.asLong() : null;
    }

    private ObjectNode response(TableDefinition table) {
        String tableResource = "table/" + table.getTableName();
        ObjectNode description = objectMapper.createObjectNode();
        description.put("TableName", table.getTableName());
        description.put("TableStatus", table.getTableStatus());
        ArrayNode replicas = description.putArray("Replicas");
        for (String replicaRegion : replicaRegions(table)) {
            ObjectNode replica = replicas.addObject();
            replica.put("RegionName", replicaRegion);
            ArrayNode indexes = replica.putArray("GlobalSecondaryIndexes");
            if (table.getGlobalSecondaryIndexes() != null) {
                for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                    String indexResource = indexResourceId(table.getTableName(), gsi.getIndexName());
                    ObjectNode index = indexes.addObject();
                    index.put("IndexName", gsi.getIndexName());
                    index.put("IndexStatus", gsi.getIndexStatus() != null ? gsi.getIndexStatus() : "ACTIVE");
                    putSettings(index, "ProvisionedReadCapacityAutoScalingSettings",
                            indexResource, INDEX_READ, replicaRegion);
                    putSettings(index, "ProvisionedWriteCapacityAutoScalingSettings",
                            indexResource, INDEX_WRITE, replicaRegion);
                }
            }
            putSettings(replica, "ReplicaProvisionedReadCapacityAutoScalingSettings",
                    tableResource, TABLE_READ, replicaRegion);
            putSettings(replica, "ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    tableResource, TABLE_WRITE, replicaRegion);
            replica.put("ReplicaStatus", "ACTIVE");
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableAutoScalingDescription", description);
        return response;
    }

    /** The settings of one scalable target, or those of a dimension that has none. */
    void putSettings(ObjectNode parent, String member, String resourceId, String dimension, String region) {
        Optional<ScalableTarget> found = target(resourceId, dimension, region);
        if (found.isEmpty()) {
            // A dimension with no target, never configured or turned off, is reported as turned off (AWS, measured).
            ObjectNode off = parent.putObject(member);
            off.put("AutoScalingDisabled", true);
            off.putArray("ScalingPolicies");
            return;
        }
        ScalableTarget target = found.get();
        ObjectNode settings = parent.putObject(member);
        settings.put("MinimumUnits", target.getMinCapacity());
        settings.put("MaximumUnits", target.getMaxCapacity());
        SuspendedState suspended = target.getSuspendedState();
        if (suspended != null && suspended.isDynamicScalingInSuspended() && suspended.isDynamicScalingOutSuspended()) {
            settings.put("AutoScalingDisabled", true);
        }
        if (target.getRoleArn() != null) {
            settings.put("AutoScalingRoleArn", target.getRoleArn());
        }
        ArrayNode policies = settings.putArray("ScalingPolicies");
        for (ScalingPolicy policy : autoScaling.describeScalingPolicies(NAMESPACE, resourceId, dimension, null, region)) {
            TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
            if (!TARGET_TRACKING.equals(policy.getPolicyType()) || config == null) {
                continue;
            }
            ObjectNode node = policies.addObject();
            node.put("PolicyName", policy.getPolicyName());
            ObjectNode configNode = node.putObject("TargetTrackingScalingPolicyConfiguration");
            if (config.getDisableScaleIn() != null) {
                configNode.put("DisableScaleIn", config.getDisableScaleIn());
            }
            if (config.getScaleInCooldown() != null) {
                configNode.put("ScaleInCooldown", config.getScaleInCooldown());
            }
            if (config.getScaleOutCooldown() != null) {
                configNode.put("ScaleOutCooldown", config.getScaleOutCooldown());
            }
            configNode.put("TargetValue", config.getTargetValue());
        }
    }

    /** One target's settings update, with the target as it stood before the request. */
    private record Change(String region, String resourceId, String dimension, String metric, JsonNode update,
                          ScalableTarget existing) {

        boolean turnsOff() {
            return DynamoDbReplicaAutoScalingChecks.disables(update);
        }

        /** The policy's name, or the one the DynamoDB console and these APIs give it when none is supplied. */
        String policyName() {
            return JsonNodes.asText(update.path("ScalingPolicyUpdate").path("PolicyName"), metric + ":" + resourceId);
        }

        /** What DynamoDB refuses once it has found the table, worded as it words it. */
        void requireSupported(String failed) {
            JsonNode role = update.path("AutoScalingRoleArn");
            if (role.isString()) {
                // DynamoDB keeps the role of its service-linked role and refuses every other, itself included (measured).
                throw invalid(failed + ": Parameter 'AutoScalingRoleArn' ‘" + role.asString() + "’ is not supported.");
            }
            if (!turnsOff() && update.path("MinimumUnits").asLong() > update.path("MaximumUnits").asLong()) {
                throw invalid(failed + ": Parameter 'MaximumUnits' must be greater than or equal to 'MinimumUnits'.");
            }
        }

        /**
         * What Application Auto Scaling would refuse once the change is under way, answered as it answers: a target it
         * does not have yet needs both bounds, and a policy name must not be blank, which the model's pattern allows.
         */
        void requireAcceptable() {
            if (turnsOff()) {
                return;
            }
            if (existing == null) {
                ApplicationAutoScalingService.requireCapacityBounds(units(update.path("MinimumUnits")),
                        units(update.path("MaximumUnits")));
            }
            JsonNode policyName = update.path("ScalingPolicyUpdate").path("PolicyName");
            if (policyName.isString()) {
                ApplicationAutoScalingService.requirePolicyName(policyName.asString());
            }
        }
    }
}
