package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Reads the three scaling-policy configuration blocks out of JSON.
 *
 * <p>Shared by {@link ApplicationAutoScalingJsonHandler} and the CloudFormation provisioner,
 * because {@code AWS::ApplicationAutoScaling::ScalingPolicy} spells
 * {@code TargetTrackingScalingPolicyConfiguration}, {@code StepScalingPolicyConfiguration}
 * and {@code PredictiveScalingPolicyConfiguration} with the same member names
 * {@code PutScalingPolicy} does. One parser means a template and an API call cannot disagree
 * about what a policy means.
 */
public final class ScalingConfigurationParser {

    private static final Set<String> PREDICTIVE_MODES = Set.of("ForecastOnly", "ForecastAndScale");
    private static final Set<String> PREDICTIVE_BREACH_BEHAVIORS = Set.of("HonorMaxCapacity", "IncreaseMaxCapacity");
    private static final int MAX_SCHEDULING_BUFFER_SECONDS = 3600;
    private static final int MAX_CAPACITY_BUFFER_PERCENT = 100;

    private static final Logger LOG = Logger.getLogger(ScalingConfigurationParser.class);

    private ScalingConfigurationParser() {
    }

    public static TargetTrackingConfiguration parseTargetTracking(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        TargetTrackingConfiguration config = new TargetTrackingConfiguration();
        if (node.hasNonNull("TargetValue")) {
            config.setTargetValue(JsonNodes.asDouble(node.get("TargetValue"), 0.0));
        }
        JsonNode predefined = node.path("PredefinedMetricSpecification");
        if (predefined.isObject()) {
            PredefinedMetricSpecification spec = new PredefinedMetricSpecification();
            spec.setPredefinedMetricType(text(predefined, "PredefinedMetricType"));
            spec.setResourceLabel(text(predefined, "ResourceLabel"));
            config.setPredefinedMetricSpecification(spec);
        }
        JsonNode customized = node.path("CustomizedMetricSpecification");
        if (customized.isObject()) {
            config.setCustomizedMetricSpecification(mapper.convertValue(customized, new TypeReference<>() {}));
        }
        if (node.hasNonNull("DisableScaleIn")) {
            config.setDisableScaleIn(JsonNodes.asBoolean(node.get("DisableScaleIn"), false));
        }
        if (node.hasNonNull("ScaleInCooldown")) {
            config.setScaleInCooldown(JsonNodes.asInt(node.get("ScaleInCooldown"), 0));
        }
        if (node.hasNonNull("ScaleOutCooldown")) {
            config.setScaleOutCooldown(JsonNodes.asInt(node.get("ScaleOutCooldown"), 0));
        }
        return config;
    }

    public static StepScalingConfiguration parseStepScaling(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        StepScalingConfiguration config = new StepScalingConfiguration();
        config.setAdjustmentType(text(node, "AdjustmentType"));
        config.setMetricAggregationType(text(node, "MetricAggregationType"));
        if (node.hasNonNull("Cooldown")) {
            config.setCooldown(JsonNodes.asInt(node.get("Cooldown"), 0));
        }
        if (node.hasNonNull("MinAdjustmentMagnitude")) {
            config.setMinAdjustmentMagnitude(JsonNodes.asInt(node.get("MinAdjustmentMagnitude"), 0));
        }
        List<StepAdjustment> steps = new ArrayList<>();
        for (JsonNode stepNode : node.path("StepAdjustments")) {
            StepAdjustment step = new StepAdjustment();
            if (stepNode.hasNonNull("MetricIntervalLowerBound")) {
                step.setMetricIntervalLowerBound(JsonNodes.asDouble(stepNode.get("MetricIntervalLowerBound"), 0.0));
            }
            if (stepNode.hasNonNull("MetricIntervalUpperBound")) {
                step.setMetricIntervalUpperBound(JsonNodes.asDouble(stepNode.get("MetricIntervalUpperBound"), 0.0));
            }
            if (stepNode.hasNonNull("ScalingAdjustment")) {
                step.setScalingAdjustment(JsonNodes.asInt(stepNode.get("ScalingAdjustment"), 0));
            }
            steps.add(step);
        }
        config.setStepAdjustments(steps);
        return config;
    }

    /**
     * Reads a {@code PredictiveScalingPolicyConfiguration}, which a policy keeps as the request spelled
     * it: only the members that decide whether it is valid are read here. {@code MetricSpecifications}
     * is required and each entry needs its {@code TargetValue}; {@code Mode} and
     * {@code MaxCapacityBreachBehavior} take the values the API names; {@code MaxCapacityBuffer}
     * is a percentage that {@code IncreaseMaxCapacity} requires and nothing else accepts.
     */
    public static PredictiveScalingConfiguration parsePredictiveScaling(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw validation("PredictiveScalingPolicyConfiguration must be an object.");
        }
        JsonNode specifications = node.path("MetricSpecifications");
        if (!specifications.isArray() || specifications.isEmpty()) {
            throw validation("PredictiveScalingPolicyConfiguration.MetricSpecifications must name "
                    + "at least one metric specification.");
        }
        ObjectNode normalized = ((ObjectNode) node).deepCopy();
        for (JsonNode specification : normalized.get("MetricSpecifications")) {
            JsonNode target = specification.path("TargetValue");
            double targetValue = target.isNumber() || target.isString()
                    ? JsonNodes.asDouble(target, Double.NaN) : Double.NaN;
            if (!specification.isObject() || Double.isNaN(targetValue) || Double.isInfinite(targetValue)) {
                throw validation("Every PredictiveScalingPolicyConfiguration.MetricSpecifications entry "
                        + "needs a numeric TargetValue.");
            }
            // A template parameter arrives as text, and the API returns the number it was given.
            ((ObjectNode) specification).put("TargetValue", targetValue);
        }
        requireOneOf(node, "Mode", PREDICTIVE_MODES);
        String breachBehavior = requireOneOf(node, "MaxCapacityBreachBehavior", PREDICTIVE_BREACH_BEHAVIORS);
        if (node.hasNonNull("SchedulingBufferTime")) {
            int seconds = whole(node.get("SchedulingBufferTime"), "SchedulingBufferTime");
            if (seconds < 0 || seconds >= MAX_SCHEDULING_BUFFER_SECONDS) {
                throw validation("PredictiveScalingPolicyConfiguration.SchedulingBufferTime must be between 0 and "
                        + (MAX_SCHEDULING_BUFFER_SECONDS - 1) + " seconds.");
            }
            normalized.put("SchedulingBufferTime", seconds);
        }
        boolean hasBuffer = node.hasNonNull("MaxCapacityBuffer");
        if (hasBuffer) {
            int percent = whole(node.get("MaxCapacityBuffer"), "MaxCapacityBuffer");
            if (percent < 0 || percent > MAX_CAPACITY_BUFFER_PERCENT) {
                throw validation("PredictiveScalingPolicyConfiguration.MaxCapacityBuffer must be a percentage "
                        + "between 0 and " + MAX_CAPACITY_BUFFER_PERCENT + ".");
            }
            normalized.put("MaxCapacityBuffer", percent);
        }
        boolean increases = "IncreaseMaxCapacity".equals(breachBehavior);
        if (increases != hasBuffer) {
            throw validation("PredictiveScalingPolicyConfiguration.MaxCapacityBuffer is required when "
                    + "MaxCapacityBreachBehavior is IncreaseMaxCapacity, and cannot be used otherwise.");
        }
        try {
            return mapper.convertValue(normalized, PredictiveScalingConfiguration.class);
        } catch (IllegalArgumentException | JacksonException e) {
            LOG.debugv(e, "Unreadable predictive scaling configuration");
            throw new AwsException("SerializationException",
                    "PredictiveScalingPolicyConfiguration has a value of the wrong type.", 400);
        }
    }

    private static String requireOneOf(JsonNode node, String field, Set<String> allowed) {
        if (!node.hasNonNull(field)) {
            return null;
        }
        String value = JsonNodes.asText(node.get(field));
        if (!allowed.contains(value)) {
            throw validation("PredictiveScalingPolicyConfiguration." + field + " must be one of " + allowed + ".");
        }
        return value;
    }

    private static int whole(JsonNode node, String field) {
        if (!(node.isNumber() || node.isString())) {
            throw validation("PredictiveScalingPolicyConfiguration." + field + " must be an integer.");
        }
        return JsonNodes.asInt(node, Integer.MIN_VALUE);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? JsonNodes.asText(node.get(field)) : null;
    }
}
