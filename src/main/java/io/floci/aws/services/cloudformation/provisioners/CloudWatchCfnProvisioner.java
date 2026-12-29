package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmActionConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmEvaluationWindow;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmWarmUpConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Provisions {@code AWS::CloudWatch::Alarm}. */
@ApplicationScoped
public class CloudWatchCfnProvisioner implements CfnResourceProvisioner {

    private static final int ALARM_NAME_MAX_LENGTH = 255;
    private static final int DEFAULT_PERIOD_SECONDS = 60;
    private static final int DEFAULT_EVALUATION_PERIODS = 1;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The tag keys the last deployment wrote: the next update removes the ones its template omits. */
    static final String TAG_KEYS_ATTR = "__FlociCloudWatchAlarmTagKeys";

    private final CloudWatchMetricsService cloudWatchMetricsService;

    public CloudWatchCfnProvisioner(CloudWatchMetricsService cloudWatchMetricsService) {
        this.cloudWatchMetricsService = cloudWatchMetricsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::CloudWatch::Alarm");
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id ->
                !cloudWatchMetricsService.describeAlarms(id, null, region).isEmpty());
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.stablePhysicalName(ctx.resolveOptional(props, "AlarmName"),
                r.getLogicalId(), ALARM_NAME_MAX_LENGTH, false);
        Set<String> ownedTagKeys = ownedTagKeys(r, ctx, name);
        PutAlarm put = CfnRollback.firstWrite(r, ctx, () -> put(name, r, props, ctx));
        // A put leaves the tags of an existing alarm alone, as PutMetricAlarm does. An alarm that was deleted
        // outside the stack is made again, with its tags.
        if (put.made() || !ctx.leavesTags(r)) {
            CfnRollback.reconcileTags(MovedTags.dropped(ownedTagKeys, put.tags()),
                    put.made() ? put.tags() : ctx.givenTags(r, put.tags()),
                    dropped -> cloudWatchMetricsService.untagResource(put.arn(), dropped, ctx.region()),
                    desired -> cloudWatchMetricsService.tagResource(put.arn(), desired, ctx.region()));
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, put.tags());
        // Ref returns the alarm name; Fn::GetAtt Arn returns the alarm ARN.
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", put.arn());
    }

    /**
     * @param made whether there was no alarm to update
     * @param tags the tags the template declares
     */
    private record PutAlarm(String arn, boolean made, Map<String, String> tags) {}

    private PutAlarm put(
String name, StackResource r, JsonNode props, ProvisionContext ctx) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(name);
        alarm.setAlarmDescription(ctx.resolveOptional(props, "AlarmDescription"));
        alarm.setMetricName(ctx.resolveOptional(props, "MetricName"));
        alarm.setNamespace(ctx.resolveOptional(props, "Namespace"));
        alarm.setStatistic(ctx.resolveOptional(props, "Statistic"));
        alarm.setExtendedStatistic(ctx.resolveOptional(props, "ExtendedStatistic"));
        alarm.setEvaluateLowSampleCountPercentile(ctx.resolveOptional(props, "EvaluateLowSampleCountPercentile"));
        alarm.setUnit(ctx.resolveOptional(props, "Unit"));
        alarm.setComparisonOperator(ctx.resolveOptional(props, "ComparisonOperator"));
        // A metric math alarm carries its metrics, periods included, in Metrics, as PutMetricAlarm takes them.
        if (props != null && props.hasNonNull("Metrics")) {
            JsonNode queries = ctx.engine().resolveNode(props.get("Metrics"));
            CfnPropertyTypes.requireType("Metrics", queries, JsonNodeType.ARRAY);
            for (JsonNode query : queries) {
                alarm.getMetrics().add(MAPPER.convertValue(query, AlarmMetricDataQuery.class));
            }
        }
        alarm.setPeriod(alarm.getMetrics().isEmpty()
                ? parseIntProp(props, "Period", ctx, DEFAULT_PERIOD_SECONDS) : null);
        alarm.setEvaluationPeriods(parseIntProp(props, "EvaluationPeriods", ctx, DEFAULT_EVALUATION_PERIODS));
        // Left null when the template omits it, for the same reason the request handlers do: an
        // alarm that never carried an M must not report one back through DescribeAlarms.
        String datapointsToAlarm = ctx.resolveOptional(props, "DatapointsToAlarm");
        alarm.setDatapointsToAlarm(datapointsToAlarm == null || datapointsToAlarm.isBlank()
                ? null : parseIntProp(props, "DatapointsToAlarm", ctx, alarm.getEvaluationPeriods()));
        String threshold = ctx.resolveOptional(props, "Threshold");
        if (threshold != null && !threshold.isBlank()) {
            try {
                alarm.setThreshold(Double.parseDouble(threshold.trim()));
            } catch (NumberFormatException ignored) {
                // leave default
            }
        }
        String treatMissing = ctx.resolveOptional(props, "TreatMissingData");
        if (treatMissing != null && !treatMissing.isBlank()) {
            alarm.setTreatMissingData(treatMissing);
        }
        String actionsEnabled = ctx.resolveOptional(props, "ActionsEnabled");
        alarm.setActionsEnabled(actionsEnabled == null || Boolean.parseBoolean(actionsEnabled));

        if (props != null && props.has("Dimensions") && props.get("Dimensions").isArray()) {
            List<Dimension> dimensions = new ArrayList<>();
            for (JsonNode dim : props.get("Dimensions")) {
                dimensions.add(new Dimension(ctx.engine().resolve(dim.path("Name")),
                        ctx.engine().resolve(dim.path("Value"))));
            }
            alarm.setDimensions(dimensions);
        }
        // The alarm is rebuilt from the template on every provision, so a setting the template no
        // longer declares is cleared by the put itself, as AWS says an update overwrites the alarm.
        alarm.setThresholdMetricId(ctx.resolveOptional(props, "ThresholdMetricId"));
        alarm.setEvaluationWindow(structure(props, "EvaluationWindow", ctx.engine(), AlarmEvaluationWindow.class));
        alarm.setWarmUpConfiguration(
                structure(props, "WarmUpConfiguration", ctx.engine(), AlarmWarmUpConfiguration.class));
        alarm.setActionConfiguration(actionConfiguration(props, ctx.engine()));
        addAlarmActions(props, "AlarmActions", ctx.engine(), alarm.getAlarmActions());
        addAlarmActions(props, "OKActions", ctx.engine(), alarm.getOkActions());
        addAlarmActions(props, "InsufficientDataActions", ctx.engine(), alarm.getInsufficientDataActions());

        JsonNode criteria = props == null ? null : props.path("EvaluationCriteria").path("PromQLCriteria");
        CloudWatchMetricsService.PromQlCriteria promQl = criteria != null && criteria.isObject()
                ? new CloudWatchMetricsService.PromQlCriteria(ctx.resolveOptional(criteria, "Query"),
                        ctx.resolveOptionalBigInteger(criteria, "PendingPeriod"),
                        ctx.resolveOptionalBigInteger(criteria, "RecoveryPeriod"))
                : null;
        // The template's own members, which the defaults above do not count as: the engine has dropped
        // AWS::NoValue by now.
        Set<String> members = CloudWatchMetricsService.PROMQL_EXCLUDED_MEMBERS.stream()
                .filter(member -> props != null && props.hasNonNull(member)).collect(Collectors.toSet());
        CloudWatchMetricsService.AlarmEvaluation evaluation = new CloudWatchMetricsService.AlarmEvaluation(
                ctx.resolveOptionalBigInteger(props, "EvaluationInterval"), promQl, members);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // PutMetricAlarm overwrites a metric alarm of that name, and a delete or a rollback would then remove it as
        // the stack's own: a name the resource does not already hold is refused while an alarm, metric or composite,
        // has it, with the same error for both.
        boolean holdsName = ctx.isUpdate() && name.equals(ctx.priorPhysicalId());
        if (!holdsName && (!cloudWatchMetricsService.describeAlarms(List.of(name), null, ctx.region()).isEmpty()
                || !cloudWatchMetricsService.describeCompositeAlarms(List.of(name), null, ctx.region()).isEmpty())) {
            throw CfnExceptions.alreadyExists("AWS::CloudWatch::Alarm", name);
        }
        List<MetricAlarm> held = holdsName
                ? cloudWatchMetricsService.describeAlarms(List.of(name), null, ctx.region()) : List.of();
        if (!held.isEmpty() && ctx.changesTagsAlone(r)) {
            return new PutAlarm(held.getFirst().getAlarmArn(), false, tags);
        }
        if (held.isEmpty()) {
            ctx.requireCreate(r, props);
        }
        // The rollback puts the alarm of the previous template, also over one that this update makes again.
        CloudWatchAlarmPut former = holdsName
                ? request(name, ctx.priorProperties(), ctx.priorEngine(), Map.of()) : null;
        request(name, props, ctx.engine(), held.isEmpty() ? tags : Map.of()).require(r, ctx);
        cloudWatchMetricsService.putMetricAlarm(alarm, ctx.region(), evaluation);
        if (former != null) {
            former.undoes(r, ctx);
        }
        return new PutAlarm(alarm.getAlarmArn(), held.isEmpty(), tags);
    }

    private static CloudWatchAlarmPut request(String name, JsonNode props, CloudFormationTemplateEngine engine,
                                              Map<String, String> tags) {
        List<String> alarmActions = new ArrayList<>();
        addAlarmActions(props, "AlarmActions", engine, alarmActions);
        return new CloudWatchAlarmPut(CloudWatchAlarmPut.METRIC, name, alarmActions,
                actionConfiguration(props, engine), tags);
    }

    private static AlarmActionConfiguration actionConfiguration(JsonNode props, CloudFormationTemplateEngine engine) {
        return structure(props, "ActionConfiguration", engine, AlarmActionConfiguration.class);
    }

    private static <T> T structure(JsonNode props, String property, CloudFormationTemplateEngine engine,
                                   Class<T> type) {
        if (props == null || !props.hasNonNull(property)) {
            return null;
        }
        JsonNode node = engine.resolveNode(props.get(property));
        CfnPropertyTypes.requireType(property, node, JsonNodeType.OBJECT);
        return MAPPER.convertValue(node, type);
    }

    /**
     * The tag keys the stack wrote on the alarm. A rollback provisions the previous properties again, where the prior
     * ones are those of the failed update, so the keys that update added count as the stack's too.
     */
    private static Set<String> ownedTagKeys(StackResource r, ProvisionContext ctx, String name) {
        Set<String> owned = new LinkedHashSet<>();
        if (name.equals(ctx.priorPhysicalId())) {
            owned.addAll(Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx));
            owned.addAll(ProvisionContext.resolveTags(ctx.priorProperties(), "Tags", ctx.priorEngine()).keySet());
        }
        return owned;
    }

    private static void addAlarmActions(JsonNode props, String field, CloudFormationTemplateEngine engine,
                                        List<String> target) {
        if (props != null && props.has(field) && props.get(field).isArray()) {
            for (JsonNode action : props.get(field)) {
                String resolved = engine.resolve(action);
                if (resolved != null && !resolved.isBlank()) {
                    target.add(resolved);
                }
            }
        }
    }

    /** Copied from the monolith, which still has callers for it. */
    private int parseIntProp(JsonNode props, String name, ProvisionContext ctx, int fallback) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        cloudWatchMetricsService.deleteAlarms(List.of(physicalId), region);
    }
}
