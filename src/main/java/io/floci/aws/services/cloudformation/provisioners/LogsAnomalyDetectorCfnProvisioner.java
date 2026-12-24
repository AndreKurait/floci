package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsAnomalyDetectorService;
import io.floci.aws.services.cloudwatch.logs.model.LogAnomalyDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions a log anomaly detector. A property the template drops stays as it is, as {@code UpdateLogAnomalyDetector}
 * leaves what its request leaves out.
 */
@ApplicationScoped
public class LogsAnomalyDetectorCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Logs::LogAnomalyDetector";
    private static final String CREATED = "CreationTimeStamp";
    private static final String MODIFIED = "LastModifiedTimeStamp";
    private static final String GROUPS = "logGroupArnList";
    private static final String ALL_STREAMS = ":*";

    private final CloudWatchLogsAnomalyDetectorService detectors;
    private final CfnOperationCaller operationCaller;

    @Inject
    public LogsAnomalyDetectorCfnProvisioner(CloudWatchLogsAnomalyDetectorService detectors,
                                             CfnOperationCaller operationCaller) {
        this.detectors = detectors;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(TYPE, Set.of(CREATED, MODIFIED));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        String account = text(values, "AccountId");
        if (account != null && !account.equals(ctx.accountId())) {
            throw new AwsException("ValidationError",
                    "Floci creates an anomaly detector in the account of its stack only, not in " + account + ".", 400);
        }
        String region = ctx.region();
        ObjectNode request = settings(values);
        if (creates) {
            ctx.requireCreate(r, props);
            put(request, "detectorName", values.get("DetectorName"));
            List<String> groups = groups(values);
            if (groups != null) {
                groups.forEach(request.putArray(GROUPS)::add);
            }
            put(request, "kmsKeyId", values.get("KmsKeyId"));
            LogAnomalyDetector created = detectors.create(request, operationCaller.caller(region), region);
            r.setPhysicalId(created.anomalyDetectorArn());
        } else {
            LogAnomalyDetector current = detectors.get(ctx.priorPhysicalId(), region);
            String key = text(values, "KmsKeyId");
            // "After a key has been associated with an anomaly detector, you can't update the key."
            if (key != null && !key.equals(current.kmsKeyId())) {
                throw new AwsException("ValidationError", "The key of an anomaly detector cannot be changed.", 400);
            }
            request.put("anomalyDetectorArn", current.anomalyDetectorArn()).put("enabled", current.enabled());
            change(r, null, Map.of(), ctx, () -> {
                detectors.update(request, region);
                watch(r, current, text(values, "DetectorName"), groups(values), ctx);
            });
        }
        describe(r, detectors.get(r.getPhysicalId(), region));
        settle(r, Map.of(), digest);
    }

    private static ObjectNode settings(JsonNode values) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "evaluationFrequency", values.get("EvaluationFrequency"));
        put(request, "filterPattern", values.get("FilterPattern"));
        put(request, "anomalyVisibilityTime", values.get("AnomalyVisibilityTime"));
        return request;
    }

    /** The API takes no ARN ending in {@code :*}, which the {@code Arn} attribute of a template's log group ends in. */
    private static List<String> groups(JsonNode values) {
        List<String> arns = texts(values, "LogGroupArnList");
        return arns == null ? null : arns.stream()
                .map(arn -> arn.endsWith(ALL_STREAMS) ? arn.substring(0, arn.length() - ALL_STREAMS.length()) : arn)
                .toList();
    }

    private static void put(ObjectNode request, String member, JsonNode value) {
        if (value != null && !value.isNull()) {
            request.set(member, value);
        }
    }

    /**
     * Changes the name and the log group: "Update requires: No interruption", though no operation of the API does it.
     * Another log group needs what it takes to create a detector on it.
     */
    private void watch(StackResource r, LogAnomalyDetector current, String name, List<String> groups,
                       ProvisionContext ctx) {
        boolean moves = groups != null && !groups.equals(current.logGroupArnList());
        if (moves) {
            ObjectNode request = MAPPER.createObjectNode();
            groups.forEach(request.putArray(GROUPS)::add);
            ctx.requireCall(r, "logs:CreateLogAnomalyDetector", request);
        }
        if (moves || name != null && !Objects.equals(name, current.detectorName())) {
            detectors.watch(current.anomalyDetectorArn(), name, groups, ctx.region());
        }
    }

    private static void describe(StackResource r, LogAnomalyDetector detector) {
        r.getAttributes().put("AnomalyDetectorArn", detector.anomalyDetectorArn());
        r.getAttributes().put("AnomalyDetectorStatus", detector.status());
        r.getAttributes().put("CreationTimeStamp", Long.toString(detector.creationTimeStamp()));
        r.getAttributes().put("LastModifiedTimeStamp", Long.toString(detector.lastModifiedTimeStamp()));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return detectors.get(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        detectors.restore(MAPPER.treeToValue(held, LogAnomalyDetector.class), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> detectors.delete(physicalId, region),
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
