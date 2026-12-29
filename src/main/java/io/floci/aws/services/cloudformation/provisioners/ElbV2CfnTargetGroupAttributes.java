package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code TargetGroupAttributes} of an {@code AWS::ElasticLoadBalancingV2::TargetGroup}, applied the way
 * {@link ElbV2CfnLoadBalancerAttributes} applies a load balancer's: only the declared keys are written, on an
 * update the ones whose value differs. It keeps their previous values until it commits, and a rollback puts them back.
 */
final class ElbV2CfnTargetGroupAttributes {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String PROPERTY = "TargetGroupAttributes";
    private static final String SHAPE = CfnPropertyTypes.propertyShape(
            "AWS::ElasticLoadBalancingV2::TargetGroup", PROPERTY);
    private static final String SNAPSHOT = CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR;
    private static final TypeReference<Map<String, String>> ATTRIBUTE_MAP = new TypeReference<>() {};
    private final ElbV2Service service;

    ElbV2CfnTargetGroupAttributes(ElbV2Service service) {
        this.service = service;
    }

    static Map<String, String> declared(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has(PROPERTY)) {
            return Map.of();
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode rows = types.read(PROPERTY, props.get(PROPERTY), SHAPE);
        types.finish();
        Map<String, String> result = new LinkedHashMap<>();
        if (rows == null) {
            return result;
        }
        for (int index = 0; index < rows.size(); index++) {
            JsonNode row = rows.get(index);
            for (String member : new String[]{"Key", "Value"}) {
                if (!row.hasNonNull(member)) {
                    throw new AwsException("ValidationError",
                            PROPERTY + "/" + index + " must include " + member, 400);
                }
            }
            result.put(row.path("Key").asText(), row.path("Value").asText());
        }
        return result;
    }

    /**
     * The attributes an update gives another value. A template declares all of them each time, and one the resource has
     * from before a rule was there must not stop a change of another.
     */
    static Map<String, String> changed(Map<String, String> desired, Map<String, String> current) {
        Map<String, String> changed = new LinkedHashMap<>(desired);
        changed.entrySet().removeAll(current.entrySet());
        return changed;
    }

    void apply(StackResource resource, Map<String, String> desired, ProvisionContext ctx, boolean created) {
        String arn = resource.getPhysicalId();
        if (desired.isEmpty() || (!created && !ctx.reusesPriorEntity(arn))) {
            return;
        }
        CfnRollback.guarded(resource, ctx, created,
                () -> service.deleteTargetGroup(ctx.region(), arn),
                () -> restore(resource),
                () -> {
                    Map<String, String> changed = desired;
                    if (!created) {
                        Map<String, String> current = service.describeTargetGroupAttributes(ctx.region(), arn);
                        changed = changed(desired, current);
                        Map<String, String> previous = new LinkedHashMap<>();
                        changed.keySet().forEach(key -> previous.put(key, current.get(key)));
                        resource.getAttributes().put(SNAPSHOT, MAPPER.valueToTree(previous).toString());
                    }
                    if (!changed.isEmpty()) {
                        service.modifyTargetGroupAttributes(ctx.region(), arn, changed);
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
        service.restoreTargetGroupAttributes(AwsArnUtils.parse(arn).region(), arn,
                MAPPER.convertValue(snapshot, ATTRIBUTE_MAP));
        resource.getAttributes().remove(SNAPSHOT);
    }
}
