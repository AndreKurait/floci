package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudmap.CloudMapService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ServiceDiscovery::Instance} as RegisterInstance does. {@code Ref} is the instance's ID; the
 * physical id Floci keeps, {@code service|instance}, also names its service. An instance the service has already is
 * updated, as AWS documents, and a stack operation that fails puts back what it had.
 */
@ApplicationScoped
public class CloudMapInstanceCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::ServiceDiscovery::Instance";
    private static final int ID_MAX = 64;

    private final CloudMapService cloudMap;

    @Inject
    public CloudMapInstanceCfnProvisioner(CloudMapService cloudMap) {
        this.cloudMap = cloudMap;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public String referenceValue(String physicalId) {
        return physicalId.substring(physicalId.indexOf('|') + 1);
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> attributes = new LinkedHashMap<>();
        values.path("InstanceAttributes").properties().forEach(attribute ->
                attributes.put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        String region = ctx.region();
        if (creates) {
            String service = serviceId(text(values, "ServiceId"), region);
            String named = text(values, "InstanceId");
            String instance = named != null ? named : ctx.generatePhysicalName(r.getLogicalId(), ID_MAX, false);
            if (registered(service, instance, region)) {
                r.setPhysicalId(service + "|" + instance);
                takeOver(r, null, Map.of(), ctx, () -> register(r.getPhysicalId(), attributes, region));
            } else {
                cloudMap.registerInstance(service, instance, null, attributes, region);
                r.setPhysicalId(service + "|" + instance);
            }
        } else {
            change(r, null, Map.of(), ctx, () -> register(r.getPhysicalId(), attributes, region));
        }
        settle(r, Map.of(), digest);
    }

    /** The ID of the service {@code named} gives by its ID or its ARN. */
    private String serviceId(String named, String region) {
        String id = AwsArnUtils.afterLastSlash(named);
        String arn = cloudMap.getService(id, region).getArn();
        if (!named.equals(id) && !named.equals(arn)) {
            throw new AwsException("ServiceNotFound", "Service not found: " + named, 404);
        }
        return id;
    }

    private boolean registered(String service, String instance, String region) {
        return cloudMap.listInstances(service, region).stream()
                .anyMatch(member -> instance.equals(member.getInstanceId()));
    }

    private void register(String physicalId, Map<String, String> attributes, String region) {
        String[] parts = parts(physicalId);
        cloudMap.registerInstance(parts[0], parts[1], null, attributes, region);
    }

    private static String[] parts(String physicalId) {
        String[] parts = physicalId.split("\\|", 2);
        if (parts.length != 2) {
            throw new AwsException("InstanceNotFound", "Instance not found: " + physicalId, 404);
        }
        return parts;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(TYPE, physicalId, () -> {
            String[] parts = parts(physicalId);
            cloudMap.deregisterInstance(parts[0], parts[1], region);
        }, "InstanceNotFound", "ServiceNotFound");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        String[] parts = parts(physicalId);
        return cloudMap.getInstance(parts[0], parts[1], region).getAttributes();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        Map<String, String> attributes = new LinkedHashMap<>();
        held.properties().forEach(attribute -> attributes.put(attribute.getKey(), attribute.getValue().asString()));
        register(physicalId, attributes, region);
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("An instance has no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("An instance has no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
