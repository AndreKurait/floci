package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.MonitoringSubscription;
import io.floci.aws.services.cloudfront.model.RealtimeLogConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions the real-time log configurations and the additional metrics of CloudFront distributions. {@code Ref} is
 * the ARN of the one and the ID of the distribution of the other.
 */
@ApplicationScoped
public class CloudFrontMonitoringCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String LOGS = "AWS::CloudFront::RealtimeLogConfig";
    private static final String METRICS = "AWS::CloudFront::MonitoringSubscription";

    private final CloudFrontService cloudFront;

    @Inject
    public CloudFrontMonitoringCfnProvisioner(CloudFrontService cloudFront) {
        this.cloudFront = cloudFront;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(LOGS, METRICS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        } else if (METRICS.equals(type)) {
            // CloudFront changes a monitoring subscription with the action that makes one.
            ctx.requireRemake(r, props, false);
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case LOGS -> logs(r, values, creates, ctx);
            case METRICS -> metrics(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void logs(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        RealtimeLogConfig config = new RealtimeLogConfig();
        config.setName(text(values, "Name"));
        config.setSamplingRate(samplingRate(values.path("SamplingRate").asDouble()));
        config.setFields(texts(values, "Fields"));
        config.setEndPoints(values.path("EndPoints").valueStream()
                .map(CloudFrontMonitoringCfnProvisioner::endPoint).toList());
        if (creates) {
            create(LOGS, config.getName(), "RealtimeLogConfigAlreadyExists",
                    () -> r.setPhysicalId(cloudFront.createRealtimeLogConfig(config).getArn()));
        } else {
            change(r, null, Map.of(), ctx, () -> cloudFront.updateRealtimeLogConfig(config));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    private static long samplingRate(double rate) {
        if (rate < 1 || rate > 100 || rate != Math.rint(rate)) {
            throw new AwsException("InvalidArgument", "The parameter SamplingRate must be an integer greater than 0 "
                    + "and less than or equal to 100.", 400);
        }
        return (long) rate;
    }

    private static Map<String, Object> endPoint(JsonNode endPoint) {
        String type = text(endPoint, "StreamType");
        if (!"Kinesis".equals(type)) {
            throw new AwsException("InvalidArgument", "An argument is invalid: the only valid EndPoint StreamType is "
                    + "Kinesis but the request submits " + type, 400);
        }
        JsonNode stream = structure(endPoint, "KinesisStreamConfig");
        return Map.of("StreamType", type, "KinesisStreamConfig",
                Map.of("RoleARN", text(stream, "RoleArn"), "StreamARN", text(stream, "StreamArn")));
    }

    private void metrics(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String distribution = text(values, "DistributionId");
        MonitoringSubscription subscription = new MonitoringSubscription();
        subscription.setRealtimeMetricsSubscriptionStatus(Objects.requireNonNullElse(text(
                structure(structure(values, "MonitoringSubscription"), "RealtimeMetricsSubscriptionConfig"),
                "RealtimeMetricsSubscriptionStatus"), "Enabled"));
        if (creates) {
            if (cloudFront.hasMonitoringSubscription(distribution)) {
                throw CfnExceptions.alreadyExists(METRICS, distribution);
            }
            cloudFront.createMonitoringSubscription(distribution, subscription);
            r.setPhysicalId(distribution);
        } else {
            change(r, null, Map.of(), ctx, () -> cloudFront.createMonitoringSubscription(distribution, subscription));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (LOGS.equals(resourceType)) {
                cloudFront.deleteRealtimeLogConfig(null, physicalId);
            } else {
                cloudFront.deleteMonitoringSubscription(physicalId);
            }
        }, "NoSuchRealtimeLogConfig", "NoSuchMonitoringSubscription");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return LOGS.equals(resourceType) ? cloudFront.getRealtimeLogConfig(physicalId)
                : cloudFront.getMonitoringSubscription(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (LOGS.equals(resourceType)) {
            cloudFront.updateRealtimeLogConfig(MAPPER.convertValue(held, RealtimeLogConfig.class));
        } else {
            cloudFront.createMonitoringSubscription(physicalId,
                    MAPPER.convertValue(held, MonitoringSubscription.class));
        }
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("These types have no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("These types have no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
