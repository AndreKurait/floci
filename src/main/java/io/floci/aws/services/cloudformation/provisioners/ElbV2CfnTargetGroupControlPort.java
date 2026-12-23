package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Applies the {@code TargetControlPort} property of a target group. ModifyTargetGroup has no such
 * member, so an update writes the number straight to the group, and a failed update puts the earlier
 * number, or none, back. A property the template no longer declares leaves the group as it is.
 */
final class ElbV2CfnTargetGroupControlPort {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR;
    private final ElbV2Service service;

    ElbV2CfnTargetGroupControlPort(ElbV2Service service) {
        this.service = service;
    }

    /** A target group created here is deleted again when the write fails; one an update keeps is put back. */
    void apply(StackResource resource, Integer declared, ProvisionContext ctx, boolean created) {
        String arn = resource.getPhysicalId();
        if (declared == null || (!created && !ctx.reusesPriorEntity(arn))) {
            return;
        }
        Integer current = service.targetControlPort(ctx.region(), arn);
        if (!created && declared.equals(current)) {
            return;
        }
        CfnRollback.guarded(resource, ctx, created,
                () -> service.deleteTargetGroup(ctx.region(), arn),
                () -> restore(resource),
                () -> {
                    if (!created) {
                        ObjectNode snapshot = MAPPER.createObjectNode();
                        if (current == null) {
                            snapshot.putNull("previous");
                        } else {
                            snapshot.put("previous", current);
                        }
                        resource.getAttributes().put(SNAPSHOT, snapshot.toString());
                    }
                    service.setTargetControlPort(ctx.region(), arn, declared);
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
        JsonNode previous = snapshot.get("previous");
        service.restoreTargetControlPort(AwsArnUtils.parse(arn).region(), arn,
                previous == null || previous.isNull() ? null : previous.intValue());
        resource.getAttributes().remove(SNAPSHOT);
    }
}
