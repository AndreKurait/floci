package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ce.CostAnomalyService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the monitors and subscriptions of AWS Cost Anomaly Detection. */
@ApplicationScoped
public class CostAnomalyCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String MONITOR = "AWS::CE::AnomalyMonitor";
    private static final String SUBSCRIPTION = "AWS::CE::AnomalySubscription";

    private final CostAnomalyService anomalies;

    @Inject
    public CostAnomalyCfnProvisioner(CostAnomalyService anomalies) {
        this.anomalies = anomalies;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(MONITOR, SUBSCRIPTION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "ResourceTags");
        switch (r.getResourceType()) {
            case MONITOR -> monitor(r, values, tags, creates, ctx);
            case SUBSCRIPTION -> subscription(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void monitor(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        ObjectNode monitor = take(values, "MonitorName");
        if (creates) {
            monitor.setAll(take(values, "MonitorType", "MonitorDimension", "MonitorSpecification"));
            expression(monitor, "MonitorSpecification");
            r.setPhysicalId(text(anomalies.createMonitor(request("AnomalyMonitor", monitor, tags)), "MonitorArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> anomalies.updateMonitor(monitor.put("MonitorArn", r.getPhysicalId())));
        }
        ObjectNode held = held(MONITOR, r.getPhysicalId(), ctx.region());
        r.getAttributes().put("MonitorArn", r.getPhysicalId());
        r.getAttributes().put("CreationDate", text(held, "CreationDate"));
        r.getAttributes().put("LastUpdatedDate", text(held, "LastUpdatedDate"));
    }

    private void subscription(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                              ProvisionContext ctx) {
        ObjectNode subscription = take(values, "SubscriptionName", "MonitorArnList", "Subscribers", "Frequency",
                "Threshold", "ThresholdExpression");
        expression(subscription, "ThresholdExpression");
        if (creates) {
            r.setPhysicalId(text(anomalies.createSubscription(request("AnomalySubscription", subscription, tags)),
                    "SubscriptionArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> anomalies.updateSubscription(subscription.put("SubscriptionArn", r.getPhysicalId())));
        }
        r.getAttributes().put("SubscriptionArn", r.getPhysicalId());
        r.getAttributes().put("AccountId", text(held(SUBSCRIPTION, r.getPhysicalId(), ctx.region()), "AccountId"));
    }

    /** Reads the expression, or the list of them, {@code name}, which a template has as JSON text. */
    static void expression(ObjectNode definition, String name) {
        String json = text(definition, name);
        if (json != null) {
            try {
                definition.set(name, MAPPER.readTree(json));
            } catch (JacksonException malformed) {
                throw new AwsException("ValidationException", name + " is not JSON: " + malformed.getOriginalMessage(),
                        400);
            }
        }
    }

    private static ObjectNode request(String name, ObjectNode definition, Map<String, String> tags) {
        ObjectNode request = MAPPER.createObjectNode();
        request.set(name, definition);
        return tags.isEmpty() ? request : withTags(request, tags);
    }

    static ObjectNode withTags(ObjectNode request, Map<String, String> tags) {
        tags.forEach((key, value) -> request.withArrayProperty("ResourceTags").addObject()
                .put("Key", key).put("Value", value));
        return request;
    }

    @Override
    ObjectNode held(String resourceType, String physicalId, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        if (MONITOR.equals(resourceType)) {
            request.putArray("MonitorArnList").add(physicalId);
            return (ObjectNode) anomalies.getMonitors(request).path("AnomalyMonitors").get(0);
        }
        request.putArray("SubscriptionArnList").add(physicalId);
        return (ObjectNode) anomalies.getSubscriptions(request).path("AnomalySubscriptions").get(0);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (MONITOR.equals(resourceType)) {
            anomalies.updateMonitor(take(held, "MonitorArn", "MonitorName"));
        } else {
            anomalies.updateSubscription(take(held, "SubscriptionArn", "SubscriptionName", "MonitorArnList",
                    "Subscribers", "Frequency", "ThresholdExpression"));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (MONITOR.equals(resourceType)) {
                anomalies.deleteMonitor(MAPPER.createObjectNode().put("MonitorArn", physicalId));
            } else {
                anomalies.deleteSubscription(MAPPER.createObjectNode().put("SubscriptionArn", physicalId));
            }
        }, "UnknownMonitorException", "UnknownSubscriptionException");
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return anomalies.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        anomalies.tagResource(withTags(MAPPER.createObjectNode().put("ResourceArn", arn), tags));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        keys.forEach(request.putArray("ResourceTagKeys")::add);
        anomalies.untagResource(request);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
