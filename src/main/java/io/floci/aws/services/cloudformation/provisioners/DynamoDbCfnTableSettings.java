package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * The table class, the on-demand maximums and Contributor Insights of a table and its global secondary indexes. The
 * API sets each in a call of its own once the table is there, so a create applies them the way an update does.
 */
final class DynamoDbCfnTableSettings {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Settings> SETTINGS = new TypeReference<>() { };
    private static final String DEFAULT_TABLE_CLASS = "STANDARD";
    /** The value the API takes to remove a maximum. */
    private static final Integer NO_MAXIMUM = -1;
    private static final Insights INSIGHTS_OFF = new Insights(false, null);
    /** The key of the table itself; the other keys are index names, which are never empty. */
    private static final String TABLE = "";

    /** A null member is left as it is. */
    @RegisterForReflection
    record Maximum(Integer read, Integer write) { }

    @RegisterForReflection
    record Insights(boolean enabled, String mode) { }

    /** A null class, and a table or index the maps do not name, is left as it is. An update keeps the prior ones as JSON. */
    @RegisterForReflection
    record Settings(String tableClass, Map<String, Maximum> maximums, Map<String, Insights> insights) {

        /** These settings without those of the properties that {@code left} says an update leaves as they are. */
        Settings without(Predicate<String> left) {
            boolean leavesIndexes = left.test("GlobalSecondaryIndexes");
            return new Settings(left.test("TableClass") ? null : tableClass,
                    without(maximums, left.test("OnDemandThroughput"), leavesIndexes),
                    without(insights, left.test("ContributorInsightsSpecification"), leavesIndexes));
        }

        private static <T> Map<String, T> without(Map<String, T> settings, boolean table, boolean indexes) {
            Map<String, T> kept = new LinkedHashMap<>(settings);
            kept.keySet().removeIf(target -> TABLE.equals(target) ? table : indexes);
            return kept;
        }
    }

    /** Sends one request and waits until the table takes the next one. */
    @FunctionalInterface
    interface UpdateTable {
        TableDefinition update(Scope scope, String tableName, ObjectNode request);
    }

    /** Sends one request of the named action. */
    @FunctionalInterface
    interface Call {
        void send(Scope scope, String action, ObjectNode request);
    }

    private final UpdateTable updateTable;
    private final Call call;
    private final CfnResourceAccess access;

    DynamoDbCfnTableSettings(UpdateTable updateTable, Call call, CfnResourceAccess access) {
        this.updateTable = updateTable;
        this.call = call;
        this.access = access;
    }

    /**
     * What the template asks for. A setting the previous template declared and this one does not goes back to what a
     * new table has: the STANDARD class, no maximum, Contributor Insights off.
     */
    static Settings declared(JsonNode props, ProvisionContext ctx) {
        String tableClass = ctx.resolveOptional(props, "TableClass");
        if (tableClass == null && ctx.previouslyDeclared("TableClass")) {
            tableClass = DEFAULT_TABLE_CLASS;
        }
        Settings settings = new Settings(tableClass, new LinkedHashMap<>(), new LinkedHashMap<>());
        JsonNode prior = ctx.isUpdate() ? ctx.priorProperties() : null;
        declare(settings, TABLE, props, prior, ctx);
        Map<String, JsonNode> priorIndexes = indexes(prior, ctx.priorEngine());
        indexes(props, ctx.engine()).forEach((name, index) ->
                declare(settings, name, index, priorIndexes.get(name), ctx));
        return settings;
    }

    private static void declare(Settings settings, String target, JsonNode owner, JsonNode priorOwner,
                                ProvisionContext ctx) {
        JsonNode limits = object(owner, "OnDemandThroughput", ctx.engine());
        JsonNode priorLimits = object(priorOwner, "OnDemandThroughput", ctx.priorEngine());
        Maximum maximum = new Maximum(maximum(limits, priorLimits, "MaxReadRequestUnits", ctx),
                maximum(limits, priorLimits, "MaxWriteRequestUnits", ctx));
        if (maximum.read() != null || maximum.write() != null) {
            settings.maximums().put(target, maximum);
        }
        JsonNode insights = object(owner, "ContributorInsightsSpecification", ctx.engine());
        if (insights != null) {
            Boolean enabled = ctx.resolveOptionalBoolean(insights, "Enabled");
            if (enabled == null) {
                throw new AwsException("InvalidRequest", "Required property [Enabled] not found", 400);
            }
            settings.insights().put(target, new Insights(enabled, ctx.resolveOptional(insights, "Mode")));
        } else if (object(priorOwner, "ContributorInsightsSpecification", ctx.priorEngine()) != null) {
            settings.insights().put(target, INSIGHTS_OFF);
        }
    }

    private static Integer maximum(JsonNode limits, JsonNode priorLimits, String member, ProvisionContext ctx) {
        Integer declared = limits == null ? null : ctx.resolveOptionalInt(limits, member);
        return declared == null && priorLimits != null && priorLimits.hasNonNull(member) ? NO_MAXIMUM : declared;
    }

    private static JsonNode object(JsonNode owner, String property, CloudFormationTemplateEngine engine) {
        JsonNode value = owner == null ? null : engine.resolveNode(owner.get(property));
        return value == null || !value.isObject() ? null : value;
    }

    private static Map<String, JsonNode> indexes(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, JsonNode> indexes = new LinkedHashMap<>();
        JsonNode list = props == null ? null : engine.resolveNode(props.get("GlobalSecondaryIndexes"));
        if (list != null && list.isArray()) {
            list.forEach(index -> indexes.put(engine.resolve(index.get("IndexName")), index));
        }
        return indexes;
    }

    /** Brings the table to the settings, with no call for one it already has. */
    TableDefinition apply(Scope scope, String tableName, TableDefinition table, Settings settings) {
        TableDefinition current = table;
        if (settings.tableClass() != null && !settings.tableClass().equals(tableClass(table))) {
            current = updateTable.update(scope, tableName,
                    MAPPER.createObjectNode().put("TableClass", settings.tableClass()));
        }
        ObjectNode maximums = maximumsRequest(current, settings);
        if (!maximums.isEmpty()) {
            current = updateTable.update(scope, tableName, maximums);
        }
        for (Map.Entry<String, Insights> declared : settings.insights().entrySet()) {
            applyInsights(scope, tableName, current, declared.getKey(), declared.getValue());
        }
        return current;
    }

    private static ObjectNode maximumsRequest(TableDefinition table, Settings settings) {
        ObjectNode request = MAPPER.createObjectNode();
        Map<String, Maximum> current = maximums(table);
        settings.maximums().forEach((target, declared) -> {
            Maximum now = current.get(target);
            if (now == null || same(declared.read(), now.read()) && same(declared.write(), now.write())) {
                return;
            }
            ObjectNode owner = TABLE.equals(target) ? request : request.withArray("GlobalSecondaryIndexUpdates")
                    .addObject().putObject("Update").put("IndexName", target);
            ObjectNode limits = owner.putObject("OnDemandThroughput");
            if (declared.read() != null) {
                limits.put("MaxReadRequestUnits", declared.read());
            }
            if (declared.write() != null) {
                limits.put("MaxWriteRequestUnits", declared.write());
            }
        });
        return request;
    }

    private static boolean same(Integer declared, Integer current) {
        return declared == null || declared.equals(Objects.requireNonNullElse(current, NO_MAXIMUM));
    }

    /** The table's own setting is checked with the resource, an index's as the request that names it, on the index. */
    private void applyInsights(Scope scope, String tableName, TableDefinition table, String target,
                               Insights declared) {
        Insights current = insights(table).get(target);
        if (current == null || current.enabled() == declared.enabled()
                && (!declared.enabled() || declared.mode() == null || declared.mode().equals(current.mode()))) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("TableName", tableName)
                .put("ContributorInsightsAction", declared.enabled() ? "ENABLE" : "DISABLE");
        if (!TABLE.equals(target)) {
            request.put("IndexName", target);
        }
        if (declared.enabled() && declared.mode() != null) {
            request.put("ContributorInsightsMode", declared.mode());
        }
        if (!TABLE.equals(target)) {
            access.require("dynamodb:UpdateContributorInsights", request, scope.region());
        }
        call.send(scope, "UpdateContributorInsights", request);
    }

    /** The settings of a table before an update, for {@link #fromSnapshot}. */
    static JsonNode snapshot(TableDefinition table) {
        return MAPPER.valueToTree(new Settings(tableClass(table), maximums(table), insights(table)));
    }

    /** The settings that put a table back: a maximum it did not have is removed. */
    static Settings fromSnapshot(JsonNode snapshot) {
        Settings settings = MAPPER.convertValue(snapshot, SETTINGS);
        settings.maximums().replaceAll((target, maximum) -> new Maximum(
                Objects.requireNonNullElse(maximum.read(), NO_MAXIMUM),
                Objects.requireNonNullElse(maximum.write(), NO_MAXIMUM)));
        return settings;
    }

    private static String tableClass(TableDefinition table) {
        return Objects.requireNonNullElse(table.getTableClass(), DEFAULT_TABLE_CLASS);
    }

    private static Map<String, Maximum> maximums(TableDefinition table) {
        Map<String, Maximum> maximums = new LinkedHashMap<>();
        maximums.put(TABLE, new Maximum(table.getOnDemandMaxReadRequestUnits(),
                table.getOnDemandMaxWriteRequestUnits()));
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            maximums.put(index.getIndexName(), new Maximum(index.getOnDemandMaxReadRequestUnits(),
                    index.getOnDemandMaxWriteRequestUnits()));
        }
        return maximums;
    }

    private static Map<String, Insights> insights(TableDefinition table) {
        Map<String, Insights> insights = new LinkedHashMap<>();
        insights.put(TABLE, insights(table.getContributorInsights()));
        for (GlobalSecondaryIndex index : table.getGlobalSecondaryIndexes()) {
            insights.put(index.getIndexName(), insights(index.getContributorInsights()));
        }
        return insights;
    }

    private static Insights insights(ContributorInsights insights) {
        return insights == null ? INSIGHTS_OFF : new Insights(insights.isEnabled(), insights.getMode());
    }
}
