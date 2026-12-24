package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchAnomalyDetectorsService;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the anomaly detection model of a metric or of metric math, which has one at most. */
@ApplicationScoped
public class CloudWatchAnomalyDetectorCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::CloudWatch::AnomalyDetector";

    private final CloudWatchAnomalyDetectorsService detectors;

    public CloudWatchAnomalyDetectorCfnProvisioner(CloudWatchAnomalyDetectorsService detectors) {
        this.detectors = detectors;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean replaces = ctx.changes(TYPE, props).requiresReplacement();
        boolean creates = !ctx.isUpdate() || stub;
        String digest = SettledValues.digest(props, ctx);
        if (!creates && !replaces && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        ObjectNode request = request(values(r, props, ctx));
        String region = ctx.region();
        // MetricCharacteristics are create-only, but a metric has one model: its change stays on that.
        creates |= replaces && !detectors.find(ctx.priorPhysicalId(), region)
                .filter(detector -> detectors.isOn(detector, request)).isPresent();
        if (creates) {
            ctx.requireCreate(r, props);
            String id = detectors.create(request, region)
                    .orElseThrow(() -> CfnExceptions.alreadyExists(TYPE, r.getLogicalId())).id();
            r.setPhysicalId(id);
            r.getAttributes().put("AnomalyDetectorId", id);
        } else {
            change(r, null, Map.of(), ctx, () -> detectors.put(request, region));
        }
        settle(r, Map.of(), digest);
    }

    private static ObjectNode request(JsonNode values) {
        ObjectNode request = take(values, "Namespace", "MetricName", "Dimensions", "Stat",
                "SingleMetricAnomalyDetector", "MetricMathAnomalyDetector", "MetricCharacteristics");
        ObjectNode configuration = structure(values, "Configuration");
        rename(configuration, "MetricTimeZone", "MetricTimezone");
        for (JsonNode range : configuration.path("ExcludedTimeRanges")) {
            inUtc((ObjectNode) range, "StartTime");
            inUtc((ObjectNode) range, "EndTime");
        }
        request.set("Configuration", configuration);
        return request;
    }

    /** A template writes the time without an offset: {@code 2019-07-01T23:59:59}. */
    private static void inUtc(ObjectNode range, String name) {
        String time = text(range, name);
        if (time != null && time.matches("\\d{4}-\\d{2}-\\d{2}T[\\d:.]+")) {
            range.put(name, time + "Z");
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return CloudWatchAnomalyDetectorsService.definition(detectors.find(physicalId, region)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The anomaly detector " + physicalId + " does not exist.", 404)));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        detectors.put(held, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> detectors.delete(MAPPER.createObjectNode().put("AnomalyDetectorId", physicalId), region),
                "ResourceNotFoundException");
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
