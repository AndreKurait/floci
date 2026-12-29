package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code ListenerAttributes} of an {@code AWS::ElasticLoadBalancingV2::Listener}, applied as the target group's are: the
 * declared keys are written, on an update the ones whose value differs, and a key the previous template declared and
 * this one drops is removed, so the listener goes back to the default that key gives (for a network load balancer,
 * {@code tcp.idle_timeout.seconds} is 350). An update keeps the previous values of the keys it touches until it
 * commits, and a rollback puts them back.
 */
final class ElbV2CfnListenerAttributes {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR;
    private static final TypeReference<Map<String, String>> ATTRIBUTE_MAP = new TypeReference<>() {};
    private final ElbV2Service service;

    ElbV2CfnListenerAttributes(ElbV2Service service) {
        this.service = service;
    }

    static Map<String, String> declared(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, String> result = new LinkedHashMap<>();
        if (props == null || !props.has("ListenerAttributes") || !props.get("ListenerAttributes").isArray()) {
            return result;
        }
        JsonNode rows = props.get("ListenerAttributes");
        for (int index = 0; index < rows.size(); index++) {
            JsonNode row = rows.get(index);
            JsonNode keyNode = row.get("Key");
            JsonNode valueNode = row.get("Value");
            if (keyNode == null || valueNode == null) {
                throw new AwsException("ValidationError",
                        "ListenerAttributes/" + index + " must include Key and Value", 400);
            }
            result.put(engine.resolve(keyNode), engine.resolve(valueNode));
        }
        return result;
    }

    /** The keys the previous template declared and the current one does not: an update removes them. */
    static Set<String> dropped(JsonNode props, ProvisionContext ctx) {
        if (!ctx.isUpdate() || ctx.priorProperties() == null) {
            return Set.of();
        }
        Set<String> dropped = new TreeSet<>(declared(ctx.priorProperties(), ctx.priorEngine()).keySet());
        dropped.removeAll(declared(props, ctx.engine()).keySet());
        return dropped;
    }

    void apply(StackResource resource, Map<String, String> desired, Set<String> dropped, ProvisionContext ctx,
               boolean created) {
        String arn = resource.getPhysicalId();
        if (desired.isEmpty() && dropped.isEmpty()) {
            return;
        }
        CfnRollback.guarded(resource, ctx, created,
                () -> service.deleteListener(ctx.region(), arn),
                () -> restore(resource),
                () -> {
                    Map<String, String> changed = desired;
                    if (!created) {
                        Map<String, String> current = service.describeListenerAttributes(ctx.region(), arn);
                        changed = ElbV2CfnTargetGroupAttributes.changed(desired, current);
                        Map<String, String> previous = new HashMap<>();
                        changed.keySet().forEach(key -> previous.put(key, current.get(key)));
                        dropped.forEach(key -> previous.put(key, current.get(key)));
                        resource.getAttributes().put(SNAPSHOT, MAPPER.valueToTree(previous).toString());
                    }
                    if (!dropped.isEmpty()) {
                        Map<String, String> removals = new HashMap<>();
                        dropped.forEach(key -> removals.put(key, null));
                        service.restoreListenerAttributes(ctx.region(), arn, removals);
                    }
                    if (!changed.isEmpty()) {
                        service.modifyListenerAttributes(ctx.region(), arn, changed);
                    }
                });
        if (!ctx.isUpdate()) {
            resource.getAttributes().remove(SNAPSHOT);
        }
    }

    void restore(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        service.restoreListenerAttributes(AwsArnUtils.parse(arn).region(), arn,
                MAPPER.convertValue(snapshot, ATTRIBUTE_MAP));
        resource.getAttributes().remove(SNAPSHOT);
    }
}
