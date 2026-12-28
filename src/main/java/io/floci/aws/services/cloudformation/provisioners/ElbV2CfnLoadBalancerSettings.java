package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.ReservedCapacity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Applies the properties of a load balancer that ModifyIpPools, SetSecurityGroups and ModifyCapacityReservation set:
 * {@code Ipv4IpamPoolId}, {@code EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic} and
 * {@code MinimumLoadBalancerCapacity}. One that the template no longer declares stays as it is.
 */
final class ElbV2CfnLoadBalancerSettings {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = CfnRollback.LOAD_BALANCER_SETTINGS_UPDATE_SNAPSHOT_ATTR;
    private static final String TYPE = "AWS::ElasticLoadBalancingV2::LoadBalancer";
    private static final String POOL = "Ipv4IpamPoolId";
    private static final String PRIVATE_LINK_RULES = "EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic";
    private static final String CAPACITY = "MinimumLoadBalancerCapacity";
    /** "The default is on." */
    private static final String RULES_APPLY_BY_DEFAULT = "on";

    private final ElbV2Service service;

    ElbV2CfnLoadBalancerSettings(ElbV2Service service) {
        this.service = service;
    }

    /**
     * A load balancer created here is deleted again when a step fails; one an update keeps is put back as it was, with
     * whatever {@code restoreEarlier} puts back of the steps that ran before this one.
     */
    void apply(StackResource resource, JsonNode props, ProvisionContext ctx, boolean created, Runnable restoreEarlier) {
        String arn = resource.getPhysicalId();
        String region = ctx.region();
        String pool = declared(POOL, props, ctx, created);
        String rules = declared(PRIVATE_LINK_RULES, props, ctx, created);
        Integer units = created || !ctx.leaves(TYPE, props, CAPACITY)
                ? ctx.resolveOptionalInt(props.path(CAPACITY), "CapacityUnits") : null;
        if (pool == null && rules == null && units == null) {
            return;
        }
        LoadBalancer current = service.getLoadBalancer(region, arn);
        ObjectNode previous = MAPPER.createObjectNode();
        List<Runnable> steps = new ArrayList<>();
        if (pool != null && !pool.equals(current.getIpv4IpamPoolId())) {
            previous.put(POOL, current.getIpv4IpamPoolId());
            steps.add(() -> service.setIpv4IpamPool(region, arn, pool));
        }
        List<String> groups = Objects.requireNonNullElse(current.getSecurityGroups(), List.of());
        // "Applies only if the load balancer has an associated security group."
        if (rules != null && !groups.isEmpty() && !rules.equals(Objects.requireNonNullElse(
                ElbV2Service.inboundRulesOnPrivateLink(current), RULES_APPLY_BY_DEFAULT))) {
            previous.put(PRIVATE_LINK_RULES, current.getEnforceSecurityGroupInboundRulesOnPrivateLinkTraffic());
            steps.add(() -> service.setSecurityGroups(region, arn, groups, rules));
        }
        ReservedCapacity reserved = current.getReservedCapacity();
        if (units != null && (reserved == null || reserved.capacityUnits() != units)) {
            previous.set(CAPACITY, MAPPER.valueToTree(reserved));
            steps.add(() -> service.modifyCapacityReservation(region, arn, units, false));
        }
        if (steps.isEmpty()) {
            return;
        }
        CfnRollback.guarded(resource, ctx, created, () -> service.deleteLoadBalancer(region, arn),
                () -> ElbV2CfnProvisioner.restoreEach(() -> restore(resource), restoreEarlier), () -> {
                    if (!created) {
                        resource.getAttributes().put(SNAPSHOT, previous.toString());
                    }
                    steps.forEach(Runnable::run);
                });
        if (!ctx.isUpdate()) {
            resource.getAttributes().remove(SNAPSHOT);
        }
    }

    private static String declared(String property, JsonNode props, ProvisionContext ctx, boolean created) {
        return created || !ctx.leaves(TYPE, props, property) ? ctx.resolveOptional(props, property) : null;
    }

    /** Puts back each setting the update changed, which the snapshot has, null where it had none. */
    void restore(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        String arn = resource.getPhysicalId();
        String region = AwsArnUtils.parse(arn).region();
        if (snapshot.has(CAPACITY)) {
            service.restoreReservedCapacity(region, arn, snapshot.hasNonNull(CAPACITY)
                    ? MAPPER.convertValue(snapshot.get(CAPACITY), ReservedCapacity.class) : null);
        }
        if (snapshot.has(PRIVATE_LINK_RULES)) {
            service.restoreInboundRulesOnPrivateLink(region, arn,
                    CfnRollback.snapshotText(snapshot, PRIVATE_LINK_RULES));
        }
        if (snapshot.has(POOL)) {
            service.restoreIpv4IpamPool(region, arn, CfnRollback.snapshotText(snapshot, POOL));
        }
        resource.getAttributes().remove(SNAPSHOT);
    }
}
