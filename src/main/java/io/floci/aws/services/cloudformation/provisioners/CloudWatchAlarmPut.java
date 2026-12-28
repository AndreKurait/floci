package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmActionConfiguration;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * The request {@code operation} that puts an alarm, with what an IAM policy is checked on. The stack asks for the put
 * itself from the template; an {@code ActionConfiguration} can need an action beside it, for which the whole request is
 * asked for here.
 *
 * @param configuration the alarm's {@code ActionConfiguration}, or null when it has none
 * @param tags          the tags the request gives an alarm that it makes; one that updates an alarm gives none
 */
record CloudWatchAlarmPut(String operation, String name, List<String> alarmActions,
                          AlarmActionConfiguration configuration, Map<String, String> tags) {

    static final String METRIC = "cloudwatch:PutMetricAlarm";
    static final String COMPOSITE = "cloudwatch:PutCompositeAlarm";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** Requires what the request needs, right before the provisioner makes it. */
    void require(StackResource resource, ProvisionContext ctx) {
        if (configuration != null) {
            ctx.requireUpdateCall(resource, operation, body());
        }
    }

    /** Has the rollback of the update ask for this request, which puts the former alarm back. */
    void undoes(StackResource resource, ProvisionContext ctx) {
        if (configuration != null) {
            ctx.undoneBy(resource, operation, body());
        }
    }

    private ObjectNode body() {
        ObjectNode body = MAPPER.createObjectNode().put("AlarmName", name);
        alarmActions.forEach(body.putArray("AlarmActions")::add);
        body.set("ActionConfiguration", MAPPER.valueToTree(configuration));
        if (!tags.isEmpty()) {
            ArrayNode given = body.putArray("Tags");
            tags.forEach((key, value) -> given.addObject().put("Key", key).put("Value", value));
        }
        return body;
    }
}
