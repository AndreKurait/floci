package io.floci.aws.services.autoscaling.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSetter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ScalingPolicy {

    private static final String QUERIES = "MetricDataQueries";
    /** An earlier Floci kept a Period for a predictive metric too, which the API has none of. */
    private static final ObjectReader SAVED_CONFIGURATION = JacksonConfig.jsonMapper()
            .readerFor(PredictiveScalingConfiguration.class)
            .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private String policyName;
    private String policyArn;
    private String autoScalingGroupName;
    private String policyType;          // SimpleScaling | StepScaling | TargetTrackingScaling | PredictiveScaling
    private String adjustmentType;      // ChangeInCapacity | ExactCapacity | PercentChangeInCapacity
    // Left out when null, as an earlier Floci reads them as numbers.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer scalingAdjustment;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer cooldown;
    private Integer minAdjustmentMagnitude;
    private List<StepAdjustment> stepAdjustments = new ArrayList<>();
    // Null in a policy an earlier Floci saved, which is enabled.
    private Boolean enabled;
    private String metricAggregationType;
    private Integer estimatedInstanceWarmup;
    private TargetTrackingConfiguration targetTrackingConfiguration;
    private PredictiveScalingConfiguration predictiveScalingConfiguration;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Instant predictiveSince;
    private String region;

    public ScalingPolicy() {}

    public String getPolicyName() { return policyName; }
    public void setPolicyName(String v) { this.policyName = v; }

    public String getPolicyArn() { return policyArn; }
    public void setPolicyArn(String v) { this.policyArn = v; }

    public String getAutoScalingGroupName() { return autoScalingGroupName; }
    public void setAutoScalingGroupName(String v) { this.autoScalingGroupName = v; }

    public String getPolicyType() { return policyType; }
    public void setPolicyType(String v) { this.policyType = v; }

    public String getAdjustmentType() { return adjustmentType; }
    public void setAdjustmentType(String v) { this.adjustmentType = v; }

    public Integer getScalingAdjustment() { return scalingAdjustment; }
    public void setScalingAdjustment(Integer v) { this.scalingAdjustment = v; }

    /** The policy's own cooldown, or null for the group's default. */
    public Integer getCooldown() { return cooldown; }
    public void setCooldown(Integer v) { this.cooldown = v; }

    public Integer getMinAdjustmentMagnitude() { return minAdjustmentMagnitude; }
    public void setMinAdjustmentMagnitude(Integer v) { this.minAdjustmentMagnitude = v; }

    public List<StepAdjustment> getStepAdjustments() { return stepAdjustments; }
    public void setStepAdjustments(List<StepAdjustment> v) { this.stepAdjustments = v; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean v) { this.enabled = v; }

    public String getMetricAggregationType() { return metricAggregationType; }
    public void setMetricAggregationType(String v) { this.metricAggregationType = v; }

    public Integer getEstimatedInstanceWarmup() { return estimatedInstanceWarmup; }
    public void setEstimatedInstanceWarmup(Integer v) { this.estimatedInstanceWarmup = v; }

    public TargetTrackingConfiguration getTargetTrackingConfiguration() { return targetTrackingConfiguration; }
    public void setTargetTrackingConfiguration(TargetTrackingConfiguration v) { this.targetTrackingConfiguration = v; }

    public PredictiveScalingConfiguration getPredictiveScalingConfiguration() { return predictiveScalingConfiguration; }
    public void setPredictiveScalingConfiguration(PredictiveScalingConfiguration v) {
        this.predictiveScalingConfiguration = v;
    }

    /** Reads the configuration under the member names of the API, or as an earlier Floci saved it under its own. */
    @JsonSetter("predictiveScalingConfiguration")
    private void readPredictiveScalingConfiguration(JsonNode saved) {
        this.predictiveScalingConfiguration = saved == null || saved.isNull() ? null
                : SAVED_CONFIGURATION.readValue(asInTheApi(saved));
    }

    /**
     * An earlier Floci saved each member with a small first letter, an empty list for one left out, and the queries of
     * a customized metric in a list of their own, {@code customizedLoadMetricDataQueries}.
     */
    private static JsonNode asInTheApi(JsonNode saved) {
        if (saved.isArray()) {
            ArrayNode list = JsonNodeFactory.instance.arrayNode();
            saved.forEach(item -> list.add(asInTheApi(item)));
            return list;
        }
        if (!saved.isObject()) {
            return saved;
        }
        ObjectNode named = JsonNodeFactory.instance.objectNode();
        saved.properties().forEach(member -> {
            String name = member.getKey().substring(0, 1).toUpperCase(Locale.ROOT) + member.getKey().substring(1);
            JsonNode value = asInTheApi(member.getValue());
            if (value.isArray() && value.isEmpty()) {
                return;
            }
            if (name.startsWith("Customized") && name.endsWith(QUERIES)) {
                named.putObject(name.replace(QUERIES, "MetricSpecification")).set(QUERIES, value);
            } else {
                named.set(name, value);
            }
        });
        return named;
    }

    /** When the policy became a predictive one, null when an earlier Floci saved it. No forecast is of an hour before. */
    public Instant getPredictiveSince() { return predictiveSince; }
    public void setPredictiveSince(Instant v) { this.predictiveSince = v; }

    public String getRegion() { return region; }
    public void setRegion(String v) { this.region = v; }

    /** One step of a step scaling policy. A bound left out is infinite. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StepAdjustment(Double metricIntervalLowerBound, Double metricIntervalUpperBound,
                                 Integer scalingAdjustment) {
    }

    /** What {@code PutScalingPolicy} says of a step policy, and of whether the policy is enabled. */
    public record Steps(List<StepAdjustment> adjustments, Integer minAdjustmentMagnitude,
                        String metricAggregationType, Boolean enabled) {

        public static final Steps NONE = new Steps(List.of(), null, null, null);
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TargetTrackingConfiguration {
        private PredefinedMetricSpecification predefinedMetricSpecification;
        private CustomizedMetricSpecification customizedMetricSpecification;
        private Double targetValue;
        private Boolean disableScaleIn;

        public TargetTrackingConfiguration() {}

        public PredefinedMetricSpecification getPredefinedMetricSpecification() { return predefinedMetricSpecification; }
        public void setPredefinedMetricSpecification(PredefinedMetricSpecification v) { this.predefinedMetricSpecification = v; }

        public CustomizedMetricSpecification getCustomizedMetricSpecification() { return customizedMetricSpecification; }
        public void setCustomizedMetricSpecification(CustomizedMetricSpecification v) { this.customizedMetricSpecification = v; }

        public Double getTargetValue() { return targetValue; }
        public void setTargetValue(Double v) { this.targetValue = v; }

        public Boolean getDisableScaleIn() { return disableScaleIn; }
        public void setDisableScaleIn(Boolean v) { this.disableScaleIn = v; }
    }

    /** CustomizedMetricSpecification, the alternative to naming a predefined metric. */
    @RegisterForReflection
    public static class CustomizedMetricSpecification {
        private String metricName;
        private String namespace;
        private String statistic;
        private String unit;
        private Integer period;
        private List<MetricDimension> dimensions = new ArrayList<>();
        private List<TargetTrackingMetricDataQuery> metrics = new ArrayList<>();

        public CustomizedMetricSpecification() {}

        public String getMetricName() { return metricName; }
        public void setMetricName(String v) { this.metricName = v; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String v) { this.namespace = v; }
        public String getStatistic() { return statistic; }
        public void setStatistic(String v) { this.statistic = v; }
        public String getUnit() { return unit; }
        public void setUnit(String v) { this.unit = v; }
        public Integer getPeriod() { return period; }
        public void setPeriod(Integer v) { this.period = v; }
        public List<MetricDimension> getDimensions() { return dimensions; }
        public void setDimensions(List<MetricDimension> v) { this.dimensions = v; }
        public List<TargetTrackingMetricDataQuery> getMetrics() { return metrics; }
        public void setMetrics(List<TargetTrackingMetricDataQuery> v) { this.metrics = v; }
    }

    /**
     * One entry of CustomizedMetricSpecification.Metrics, the metric data query form. It carries
     * either an Expression for metric math or a MetricStat naming a raw metric, never both. The
     * model requires Id.
     */
    @RegisterForReflection
    public static class TargetTrackingMetricDataQuery {
        private String id;
        private String expression;
        private String label;
        private Integer period;
        private Boolean returnData;
        private TargetTrackingMetricStat metricStat;

        public TargetTrackingMetricDataQuery() {}

        public String getId() { return id; }
        public void setId(String v) { this.id = v; }
        public String getExpression() { return expression; }
        public void setExpression(String v) { this.expression = v; }
        public String getLabel() { return label; }
        public void setLabel(String v) { this.label = v; }
        /** The query's own Period, which the model keeps separate from MetricStat.Period. */
        public Integer getPeriod() { return period; }
        public void setPeriod(Integer v) { this.period = v; }
        public Boolean getReturnData() { return returnData; }
        public void setReturnData(Boolean v) { this.returnData = v; }
        public TargetTrackingMetricStat getMetricStat() { return metricStat; }
        public void setMetricStat(TargetTrackingMetricStat v) { this.metricStat = v; }
    }

    /** MetricStat, which the model requires to carry both a Metric and a Stat. */
    @RegisterForReflection
    public static class TargetTrackingMetricStat {
        private String stat;
        private String unit;
        private Integer period;
        private Metric metric;

        public TargetTrackingMetricStat() {}

        public String getStat() { return stat; }
        public void setStat(String v) { this.stat = v; }
        public String getUnit() { return unit; }
        public void setUnit(String v) { this.unit = v; }
        public Integer getPeriod() { return period; }
        public void setPeriod(Integer v) { this.period = v; }
        public Metric getMetric() { return metric; }
        public void setMetric(Metric v) { this.metric = v; }
    }

    /** The raw metric a MetricStat names. The model requires Namespace and MetricName. */
    @RegisterForReflection
    public static class Metric {
        private String namespace;
        private String metricName;
        private List<MetricDimension> dimensions = new ArrayList<>();

        public Metric() {}

        public String getNamespace() { return namespace; }
        public void setNamespace(String v) { this.namespace = v; }
        public String getMetricName() { return metricName; }
        public void setMetricName(String v) { this.metricName = v; }
        public List<MetricDimension> getDimensions() { return dimensions; }
        public void setDimensions(List<MetricDimension> v) { this.dimensions = v; }
    }

    /** A dimension of a customized metric. The model requires both members. */
    @RegisterForReflection
    public static class MetricDimension {
        private String name;
        private String value;

        public MetricDimension() {}

        public String getName() { return name; }
        public void setName(String v) { this.name = v; }
        public String getValue() { return value; }
        public void setValue(String v) { this.value = v; }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PredefinedMetricSpecification {
        private String predefinedMetricType;
        private String resourceLabel;

        public PredefinedMetricSpecification() {}

        public String getPredefinedMetricType() { return predefinedMetricType; }
        public void setPredefinedMetricType(String v) { this.predefinedMetricType = v; }

        public String getResourceLabel() { return resourceLabel; }
        public void setResourceLabel(String v) { this.resourceLabel = v; }
    }
}
