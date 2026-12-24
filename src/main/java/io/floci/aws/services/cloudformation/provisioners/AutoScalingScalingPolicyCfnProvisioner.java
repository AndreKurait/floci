package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.autoscaling.model.ScalingPolicyOptions;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::AutoScaling::ScalingPolicy}, backed by
 * {@link AutoScalingService}. {@code Ref} and {@code Fn::GetAtt Arn} are the policy ARN and
 * {@code Fn::GetAtt PolicyName} the generated name, matching AWS, which offers no PolicyName
 * property and names the policy after the stack and logical id.
 *
 * <p>PutScalingPolicy is an upsert keyed by group and name, so an update reuses the name recorded
 * at create time and rewrites the policy in place. AutoScalingGroupName is createOnly: moving the
 * policy to another group is refused as a replacement rather than left behind on the old group.
 * StepAdjustments, MinAdjustmentMagnitude, MetricAggregationType, PredictiveScalingConfiguration
 * and the whole of TargetTrackingConfiguration are stored on the policy and described as given;
 * Floci runs no scaling, so none of them acts on the group. A property left out of the template
 * clears what the policy held. A failed stack update rolls the policy back by rewriting the
 * previous template's properties.
 */
@ApplicationScoped
public class AutoScalingScalingPolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::AutoScaling::ScalingPolicy";
    /** The Auto Scaling API's limit on a policy name. */
    private static final int POLICY_NAME_MAX = 255;
    /** The defaults the Query handler applies when PutScalingPolicy omits these, kept in step with it. */
    private static final int DEFAULT_SCALING_ADJUSTMENT = 0;
    private static final int DEFAULT_COOLDOWN = 300;

    private final AutoScalingService autoScalingService;

    @Inject
    public AutoScalingScalingPolicyCfnProvisioner(AutoScalingService autoScalingService) {
        this.autoScalingService = autoScalingService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String asgName = ctx.resolveOptional(props, "AutoScalingGroupName");
        String policyName = priorAttribute(r, ctx, "PolicyName");
        if (policyName != null) {
            // Identity comes from the group recorded at create time, not from finding the name on
            // the group the template now asks for. A same-named policy already on the destination
            // group is somebody else's: reading it as this resource would overwrite it and orphan
            // the original. A resource provisioned before this attribute existed has no prior group
            // and keeps the old behaviour of trusting the template.
            String priorAsgName = priorAttribute(r, ctx, "AutoScalingGroupName");
            if (priorAsgName != null && !priorAsgName.equals(asgName)) {
                throw new AwsException("ValidationError",
                        "Updating AutoScalingGroupName requires resource replacement, which is not supported.", 400);
            }
        } else {
            policyName = ctx.generatePhysicalName(r.getLogicalId(), POLICY_NAME_MAX, false);
        }

        if (asgName != null) {
            // PutScalingPolicy rewrites a policy of that name on the group and the stack would then count it as
            // its own. The ARN is the physical id and is minted anew for every policy, so a policy the resource
            // does not hold by that ARN, one made again by somebody after this one went, is refused rather than
            // written over, on a rollback's replay as on an update.
            List<ScalingPolicy> held = autoScalingService.describePolicies(ctx.region(), asgName, List.of(policyName));
            if (!held.isEmpty() && !(ctx.isUpdate() && held.getFirst().getPolicyArn().equals(ctx.priorPhysicalId()))) {
                throw CfnExceptions.alreadyExists(TYPE, held.getFirst().getPolicyArn());
            }
        }
        ScalingPolicy policy = autoScalingService.putScalingPolicy(ctx.region(), asgName, policyName,
                ctx.resolveOptional(props, "PolicyType"),
                ctx.resolveOptional(props, "AdjustmentType"),
                intOrDefault(ctx.resolveOptional(props, "ScalingAdjustment"), DEFAULT_SCALING_ADJUSTMENT),
                intOrDefault(ctx.resolveOptional(props, "Cooldown"), DEFAULT_COOLDOWN),
                nullableInt(ctx.resolveOptional(props, "EstimatedInstanceWarmup")),
                targetTracking(props, ctx),
                options(props, ctx));

        r.setPhysicalId(policy.getPolicyArn());
        r.getAttributes().put("Arn", policy.getPolicyArn());
        r.getAttributes().put("PolicyName", policyName);
        // Not a Fn::GetAtt attribute of the type. It is the record of which group owns this policy,
        // which the next update needs to tell a rewrite from a move.
        r.getAttributes().put("AutoScalingGroupName", asgName);
    }

    /**
     * An attribute this resource recorded on an earlier provision, or null on a first create. The
     * name and the group are read from here rather than parsed out of the ARN, so the ARN's shape
     * stays the service's business. Generating a fresh name on every UpdateStack would put a second
     * policy on the group and orphan the first, which then outlives the stack.
     */
    private static String priorAttribute(StackResource r, ProvisionContext ctx, String name) {
        if (!ctx.isUpdate() || r.getAttributes() == null) {
            return null;
        }
        String prior = r.getAttributes().get(name);
        return prior == null || prior.isBlank() ? null : prior;
    }

    private static ScalingPolicy.TargetTrackingConfiguration targetTracking(JsonNode props, ProvisionContext ctx) {
        JsonNode node = resolved(props, "TargetTrackingConfiguration", ctx);
        if (node == null) {
            return null;
        }
        ScalingPolicy.TargetTrackingConfiguration configuration = new ScalingPolicy.TargetTrackingConfiguration();
        configuration.setTargetValue(nullableDouble(text(node, "TargetValue", ctx), "TargetValue"));
        String disableScaleIn = text(node, "DisableScaleIn", ctx);
        if (disableScaleIn != null) {
            configuration.setDisableScaleIn(Boolean.valueOf(disableScaleIn.trim()));
        }
        configuration.setPredefinedMetricSpecification(predefinedMetric(node.get("PredefinedMetricSpecification"), ctx));
        JsonNode customized = node.get("CustomizedMetricSpecification");
        if (customized != null && !customized.isNull()) {
            ScalingPolicy.CustomizedMetricSpecification specification = new ScalingPolicy.CustomizedMetricSpecification();
            specification.setMetricName(text(customized, "MetricName", ctx));
            specification.setNamespace(text(customized, "Namespace", ctx));
            specification.setStatistic(text(customized, "Statistic", ctx));
            specification.setUnit(text(customized, "Unit", ctx));
            specification.setPeriod(nullableInt(text(customized, "Period", ctx)));
            specification.setDimensions(dimensions(customized.get("Dimensions"), ctx));
            specification.setMetrics(metricDataQueries(customized.get("Metrics"), ctx));
            configuration.setCustomizedMetricSpecification(specification);
        }
        return configuration;
    }

    private static ScalingPolicyOptions options(JsonNode props, ProvisionContext ctx) {
        return new ScalingPolicyOptions(
                ctx.resolveOptional(props, "MetricAggregationType"),
                nullableInt(ctx.resolveOptional(props, "MinAdjustmentMagnitude")),
                stepAdjustments(props, ctx),
                predictiveScaling(props, ctx));
    }

    private static List<ScalingPolicy.StepAdjustment> stepAdjustments(JsonNode props, ProvisionContext ctx) {
        List<ScalingPolicy.StepAdjustment> steps = new ArrayList<>();
        JsonNode node = resolved(props, "StepAdjustments", ctx);
        if (node == null || !node.isArray()) {
            return steps;
        }
        for (JsonNode item : node) {
            ScalingPolicy.StepAdjustment step = new ScalingPolicy.StepAdjustment();
            step.setMetricIntervalLowerBound(
                    nullableDouble(text(item, "MetricIntervalLowerBound", ctx), "MetricIntervalLowerBound"));
            step.setMetricIntervalUpperBound(
                    nullableDouble(text(item, "MetricIntervalUpperBound", ctx), "MetricIntervalUpperBound"));
            step.setScalingAdjustment(nullableInt(text(item, "ScalingAdjustment", ctx)));
            steps.add(step);
        }
        return steps;
    }

    private static ScalingPolicy.PredictiveScalingConfiguration predictiveScaling(JsonNode props, ProvisionContext ctx) {
        JsonNode node = resolved(props, "PredictiveScalingConfiguration", ctx);
        if (node == null) {
            return null;
        }
        ScalingPolicy.PredictiveScalingConfiguration configuration = new ScalingPolicy.PredictiveScalingConfiguration();
        configuration.setMode(text(node, "Mode", ctx));
        configuration.setMaxCapacityBreachBehavior(text(node, "MaxCapacityBreachBehavior", ctx));
        configuration.setSchedulingBufferTime(nullableInt(text(node, "SchedulingBufferTime", ctx)));
        configuration.setMaxCapacityBuffer(nullableInt(text(node, "MaxCapacityBuffer", ctx)));
        List<ScalingPolicy.PredictiveScalingMetricSpecification> specifications = new ArrayList<>();
        JsonNode list = node.get("MetricSpecifications");
        if (list != null && list.isArray()) {
            for (JsonNode item : list) {
                ScalingPolicy.PredictiveScalingMetricSpecification specification =
                        new ScalingPolicy.PredictiveScalingMetricSpecification();
                specification.setTargetValue(nullableDouble(text(item, "TargetValue", ctx), "TargetValue"));
                specification.setPredefinedMetricPairSpecification(
                        predefinedMetric(item.get("PredefinedMetricPairSpecification"), ctx));
                specification.setPredefinedScalingMetricSpecification(
                        predefinedMetric(item.get("PredefinedScalingMetricSpecification"), ctx));
                specification.setPredefinedLoadMetricSpecification(
                        predefinedMetric(item.get("PredefinedLoadMetricSpecification"), ctx));
                specification.setCustomizedScalingMetricDataQueries(
                        customizedQueries(item.get("CustomizedScalingMetricSpecification"), ctx));
                specification.setCustomizedLoadMetricDataQueries(
                        customizedQueries(item.get("CustomizedLoadMetricSpecification"), ctx));
                specification.setCustomizedCapacityMetricDataQueries(
                        customizedQueries(item.get("CustomizedCapacityMetricSpecification"), ctx));
                specifications.add(specification);
            }
        }
        configuration.setMetricSpecifications(specifications);
        return configuration;
    }

    private static ScalingPolicy.PredefinedMetricSpecification predefinedMetric(JsonNode node, ProvisionContext ctx) {
        if (node == null || node.isNull()) {
            return null;
        }
        ScalingPolicy.PredefinedMetricSpecification specification = new ScalingPolicy.PredefinedMetricSpecification();
        specification.setPredefinedMetricType(text(node, "PredefinedMetricType", ctx));
        specification.setResourceLabel(text(node, "ResourceLabel", ctx));
        return specification;
    }

    private static List<ScalingPolicy.TargetTrackingMetricDataQuery> customizedQueries(
            JsonNode specification, ProvisionContext ctx) {
        return specification == null ? new ArrayList<>() : metricDataQueries(specification.get("MetricDataQueries"), ctx);
    }

    private static List<ScalingPolicy.TargetTrackingMetricDataQuery> metricDataQueries(
            JsonNode list, ProvisionContext ctx) {
        List<ScalingPolicy.TargetTrackingMetricDataQuery> queries = new ArrayList<>();
        if (list == null || !list.isArray()) {
            return queries;
        }
        for (JsonNode item : list) {
            ScalingPolicy.TargetTrackingMetricDataQuery query = new ScalingPolicy.TargetTrackingMetricDataQuery();
            query.setId(text(item, "Id", ctx));
            query.setExpression(text(item, "Expression", ctx));
            query.setLabel(text(item, "Label", ctx));
            query.setPeriod(nullableInt(text(item, "Period", ctx)));
            String returnData = text(item, "ReturnData", ctx);
            if (returnData != null) {
                query.setReturnData(Boolean.valueOf(returnData.trim()));
            }
            JsonNode stat = item.get("MetricStat");
            if (stat != null && !stat.isNull()) {
                ScalingPolicy.TargetTrackingMetricStat metricStat = new ScalingPolicy.TargetTrackingMetricStat();
                metricStat.setStat(text(stat, "Stat", ctx));
                metricStat.setUnit(text(stat, "Unit", ctx));
                metricStat.setPeriod(nullableInt(text(stat, "Period", ctx)));
                JsonNode metricNode = stat.get("Metric");
                if (metricNode != null && !metricNode.isNull()) {
                    ScalingPolicy.Metric metric = new ScalingPolicy.Metric();
                    metric.setNamespace(text(metricNode, "Namespace", ctx));
                    metric.setMetricName(text(metricNode, "MetricName", ctx));
                    metric.setDimensions(dimensions(metricNode.get("Dimensions"), ctx));
                    metricStat.setMetric(metric);
                }
                query.setMetricStat(metricStat);
            }
            queries.add(query);
        }
        return queries;
    }

    private static List<ScalingPolicy.MetricDimension> dimensions(JsonNode list, ProvisionContext ctx) {
        List<ScalingPolicy.MetricDimension> dimensions = new ArrayList<>();
        if (list == null || !list.isArray()) {
            return dimensions;
        }
        for (JsonNode item : list) {
            ScalingPolicy.MetricDimension dimension = new ScalingPolicy.MetricDimension();
            dimension.setName(text(item, "Name", ctx));
            dimension.setValue(text(item, "Value", ctx));
            dimensions.add(dimension);
        }
        return dimensions;
    }

    /** The resolved value of a property, or null when the template leaves it out or sets it to null. */
    private static JsonNode resolved(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(name)) {
            return null;
        }
        JsonNode node = ctx.engine().resolveNode(props.get(name));
        return node == null || node.isNull() ? null : node;
    }

    private static String text(JsonNode parent, String name, ProvisionContext ctx) {
        String value = ctx.engine().resolve(parent.path(name));
        return value == null || value.isBlank() ? null : value;
    }

    private static Double nullableDouble(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", name + " must be a number.", 400);
        }
    }

    private static int intOrDefault(String value, int fallback) {
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
    }

    private static Integer nullableInt(String value) {
        return value == null || value.isBlank() ? null : Integer.valueOf(value.trim());
    }

    /**
     * Without this the policy outlives its stack and keeps showing up in DescribePolicies. The
     * service matches by name or ARN and already treats a missing policy as nothing to do.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        autoScalingService.deletePolicy(region, null, physicalId);
    }
}
