package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.TaskSet;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ECS::TaskSet} and {@code AWS::ECS::PrimaryTaskSet} of a service with an external deployment
 * controller. Their physical IDs are {@code <Cluster>|<Service>|<Id>} and {@code <Cluster>|<Service>} with the names of
 * both: the ARN of the service in one would be what a request to tag the task set is checked on. A service keeps its
 * primary task set when the stack lets go of it.
 */
@ApplicationScoped
public class EcsTaskSetCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TASK_SET = "AWS::ECS::TaskSet";
    private static final String PRIMARY = "AWS::ECS::PrimaryTaskSet";
    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(
            Map.of("AwsVpcConfiguration", "awsvpcConfiguration"), Set.of(), Set.of(), true);

    private final EcsJsonHandler api;
    private final EcsService ecs;

    @Inject
    public EcsTaskSetCfnProvisioner(EcsJsonHandler api, EcsService ecs) {
        this.api = api;
        this.ecs = ecs;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TASK_SET, PRIMARY);
    }

    @Override
    public boolean writesOverExisting(String resourceType) {
        return PRIMARY.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = TASK_SET.equals(r.getResourceType()) ? ctx.resolveTags(props, "Tags") : Map.of();
        switch (r.getResourceType()) {
            case TASK_SET -> taskSet(r, values, tags, creates, ctx);
            case PRIMARY -> primary(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void taskSet(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        String region = ctx.region();
        if (creates) {
            ObjectNode request = (ObjectNode) ApiShapeConverter.convert(take(values, "Cluster", "Service",
                    "TaskDefinition", "CapacityProviderStrategy", "ExternalId", "LaunchType", "LoadBalancers",
                    "NetworkConfiguration", "PlatformVersion", "Scale", "ServiceRegistries"), API_NAMES);
            ArrayNode listed = request.putArray("tags");
            tags.forEach((key, value) -> listed.addObject().put("key", key).put("value", value));
            JsonNode made = ((JsonNode) api.handle("CreateTaskSet", request, region).getEntity()).path("taskSet");
            r.setPhysicalId(service(values) + "|" + JsonNodes.asText(made.path("id")));
        } else {
            TaskSet held = described(r.getPhysicalId(), region);
            change(r, held.getTaskSetArn(), tags, ctx, () -> {
                if (values.hasNonNull("Scale")) {
                    scale(r.getPhysicalId(), values.get("Scale").path("Value").asDouble(100), region);
                }
            });
        }
        r.getAttributes().put("Id", Named.of(r.getPhysicalId()).id());
    }

    private void primary(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        Runnable write = () -> ecs.updateServicePrimaryTaskSet(text(values, "Cluster"), text(values, "Service"),
                text(values, "TaskSetId"), ctx.region());
        if (creates) {
            r.setPhysicalId(service(values));
            takeOver(r, null, Map.of(), ctx, write);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
    }

    private static String service(JsonNode values) {
        return AwsArnUtils.afterLastSlash(text(values, "Cluster")) + "|"
                + AwsArnUtils.afterLastSlash(text(values, "Service"));
    }

    /** What a physical ID names; {@code id} is null in a primary task set's. */
    private record Named(String cluster, String service, String id) {

        static Named of(String physicalId) {
            String[] parts = physicalId.split("\\|", 3);
            return new Named(parts[0], parts[1], parts.length == 3 ? parts[2] : null);
        }
    }

    private TaskSet described(String physicalId, String region) {
        Named named = Named.of(physicalId);
        return ecs.describeTaskSets(named.cluster(), named.service(), List.of(named.id()), region).stream()
                .findFirst().orElseThrow(() -> new AwsException("TaskSetNotFoundException",
                        "The specified task set does not exist.", 400));
    }

    private void scale(String physicalId, double percent, String region) {
        Named named = Named.of(physicalId);
        ecs.updateTaskSet(named.cluster(), named.service(), named.id(), percent, "PERCENT", region);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        if (TASK_SET.equals(resourceType)) {
            return Map.of("scale", described(physicalId, region).getScaleValue());
        }
        Named named = Named.of(physicalId);
        return ecs.describeTaskSets(named.cluster(), named.service(), List.of(), region).stream()
                .filter(each -> "PRIMARY".equals(each.getStatus())).findFirst()
                .map(each -> Map.of("taskSet", each.getId())).orElse(Map.of());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (TASK_SET.equals(resourceType)) {
            scale(physicalId, held.path("scale").asDouble(), region);
        } else if (held.has("taskSet")) {
            Named named = Named.of(physicalId);
            ecs.updateServicePrimaryTaskSet(named.cluster(), named.service(), text(held, "taskSet"), region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return ecs.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ecs.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ecs.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (PRIMARY.equals(resourceType)) {
            return;
        }
        Named named = Named.of(physicalId);
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> ecs.deleteTaskSet(named.cluster(), named.service(), named.id(), true, region),
                "TaskSetNotFoundException", "ServiceNotFoundException", "ClusterNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
