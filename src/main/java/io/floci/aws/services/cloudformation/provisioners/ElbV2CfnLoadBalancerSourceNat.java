package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Applies the {@code EnablePrefixForIpv6SourceNat} property of a load balancer, on or off. A property
 * the template no longer declares puts a load balancer that has it on back to its default, off; one
 * that never had it stays unset.
 */
final class ElbV2CfnLoadBalancerSourceNat {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.LOAD_BALANCER_SOURCE_NAT_UPDATE_SNAPSHOT_ATTR;
    private final ElbV2Service service;

    ElbV2CfnLoadBalancerSourceNat(ElbV2Service service) {
        this.service = service;
    }

    /**
     * A load balancer created here is deleted again when a step fails; one an update keeps is put back
     * as it was, with whatever {@code restoreEarlier} puts back of the steps that ran before this one.
     */
    void apply(StackResource resource, String declared, ProvisionContext ctx, boolean created,
               Runnable restoreEarlier) {
        String arn = resource.getPhysicalId();
        if (!created && !ctx.reusesPriorEntity(arn)) {
            return;
        }
        String current = service.enablePrefixForIpv6SourceNat(ctx.region(), arn);
        String desired = declared != null ? declared : "on".equals(current) ? "off" : null;
        if (desired == null || (!created && desired.equals(current == null ? "off" : current))) {
            return;
        }
        CfnRollback.guarded(resource, ctx, created,
                () -> service.deleteLoadBalancer(ctx.region(), arn),
                () -> {
                    try {
                        restore(resource);
                    } finally {
                        restoreEarlier.run();
                    }
                },
                () -> {
                    if (!created) {
                        Map<String, String> previous = new LinkedHashMap<>();
                        previous.put("previous", current);
                        resource.getAttributes().put(SNAPSHOT, MAPPER.valueToTree(previous).toString());
                    }
                    service.setEnablePrefixForIpv6SourceNat(ctx.region(), arn, desired);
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
        service.restoreEnablePrefixForIpv6SourceNat(AwsArnUtils.parse(arn).region(), arn,
                CfnRollback.snapshotText(snapshot, "previous"));
        resource.getAttributes().remove(SNAPSHOT);
    }
}
