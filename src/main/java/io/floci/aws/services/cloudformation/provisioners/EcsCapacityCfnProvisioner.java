package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CapacityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for ECS capacity: {@code AWS::ECS::CapacityProvider} and
 * {@code AWS::ECS::ClusterCapacityProviderAssociations}. Injects only {@link EcsService}, per the
 * per-service provisioner decomposition of the former CloudFormation monolith.
 *
 * <p>CloudFormation spells these properties in PascalCase while {@code EcsService} stores the ECS
 * JSON API's camelCase shape (that is what {@code CreateCapacityProvider} puts there). The whole
 * {@code AutoScalingGroupProvider} sub-tree is therefore carried across with its keys
 * decapitalized, so a capacity provider created by a stack holds the same state as one created
 * through the API — including {@code ManagedScaling}, {@code ManagedTerminationProtection} and
 * {@code ManagedDraining}.
 */
@ApplicationScoped
public class EcsCapacityCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(EcsCapacityCfnProvisioner.class);

    private static final String CAPACITY_PROVIDER = "AWS::ECS::CapacityProvider";
    private static final String ASSOCIATIONS = "AWS::ECS::ClusterCapacityProviderAssociations";

    private final EcsService ecsService;

    @Inject
    public EcsCapacityCfnProvisioner(EcsService ecsService) {
        this.ecsService = ecsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CAPACITY_PROVIDER, ASSOCIATIONS);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return CAPACITY_PROVIDER.equals(resourceType)
                ? properties.identifying(id -> !ecsService.describeCapacityProviders(id, region).isEmpty())
                : Optional.empty();
    }

    /** A cluster's associations are named by the {@code Cluster} they are given, its name when given by name. */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return ASSOCIATIONS.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case CAPACITY_PROVIDER -> provisionCapacityProvider(r, props, ctx);
            case ASSOCIATIONS -> provisionAssociations(r, props, ctx);
            default -> throw new IllegalStateException(
                    "EcsCapacityCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case CAPACITY_PROVIDER -> deleteCapacityProvider(physicalId, region);
            // Deleting the association resource leaves the cluster in place with no capacity
            // providers attached, which is what AWS does: the associations are the resource.
            case ASSOCIATIONS -> clearAssociations(physicalId, region);
            default -> { }
        }
    }

    private void provisionCapacityProvider(StackResource r, JsonNode props, ProvisionContext ctx) {
        // Name, ClusterName and the Auto Scaling group's ARN are create-only. A change to one replaces
        // the provider: an unnamed one gets a new generated name and the old one is deleted when the
        // update completes, or the new one when it rolls back. With a Name given and kept, CloudFormation
        // cannot replace the provider under the same name and refuses. An unnamed provider that is not
        // replaced keeps the name its first execution generated.
        NamedChange change = ctx.changes(CAPACITY_PROVIDER, props, ctx.resolveOptional(props, "Name"),
                r.getLogicalId(), 255, false, UnaryOperator.identity());
        String name = change.name();
        Map<String, Object> asgProvider = apiShape(props, "AutoScalingGroupProvider", ctx);
        Map<String, Object> managedInstancesProvider = apiShape(props, "ManagedInstancesProvider", ctx);
        String clusterName = ctx.resolveOptional(props, "ClusterName");
        Map<String, String> tags = EcsJsonHandler.requireTags(tags(props, ctx));

        // Reuse the live provider on an in-place update, or recreate it if it was deleted out of band.
        CapacityProvider existing = ctx.isUpdate() && !change.replaces()
                ? ecsService.findActiveCapacityProvider(name, ctx.region())
                : null;

        if (existing == null) {
            ctx.requireCreate(r, props);
            ecsService.createCapacityProvider(name, clusterName, asgProvider, managedInstancesProvider, tags,
                    ctx.region());
        } else {
            if (!ctx.changesTagsAlone(r)) {
                ecsService.updateCapacityProvider(name, asgProvider, managedInstancesProvider, ctx.region());
            }
            if (!ctx.leavesTags(r)) {
                applyTags(existing, tags);
            }
        }
        // Ref returns the capacity provider name; AWS exposes no Fn::GetAtt attributes here.
        r.setPhysicalId(name);
    }

    private Map<String, String> tags(JsonNode props, ProvisionContext ctx) {
        Map<String, String> out = new HashMap<>();
        JsonNode tagsNode = props != null ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (tagsNode == null || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = ctx.engine().resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            if (key != null) {
                out.put(key, JsonNodes.asText(resolved.path("Value"), ""));
            }
        }
        return out;
    }

    /**
     * Tags are updatable in place. updateCapacityProvider carries only the Auto Scaling settings,
     * so a tag the template dropped would otherwise survive the update.
     */
    private void applyTags(CapacityProvider existing, Map<String, String> tags) {
        Map<String, String> current = existing.getTags() == null ? Map.of() : existing.getTags();
        List<String> dropped = current.keySet().stream()
                .filter(key -> !tags.containsKey(key))
                .toList();
        if (!dropped.isEmpty()) {
            ecsService.untagResource(existing.getCapacityProviderArn(), dropped);
        }
        if (!tags.isEmpty()) {
            ecsService.tagResource(existing.getCapacityProviderArn(), tags);
        }
    }

    private void provisionAssociations(StackResource r, JsonNode props, ProvisionContext ctx) {
        String cluster = ctx.resolveOptional(props, "Cluster");
        List<String> providers = new ArrayList<>();
        if (props != null && props.has("CapacityProviders")) {
            for (JsonNode entry : props.get("CapacityProviders")) {
                String id = ctx.engine().resolve(entry);
                if (id != null && !id.isBlank()) {
                    providers.add(id);
                }
            }
        }
        List<Map<String, Object>> strategy = new ArrayList<>();
        if (props != null && props.has("DefaultCapacityProviderStrategy")) {
            for (JsonNode entry : props.get("DefaultCapacityProviderStrategy")) {
                Map<String, Object> item = new HashMap<>();
                String provider = ctx.engine().resolve(entry.path("CapacityProvider"));
                if (provider != null) {
                    item.put("capacityProvider", provider);
                }
                Integer weight = ctx.resolveOptionalInt(entry, "Weight");
                if (weight != null) {
                    item.put("weight", weight);
                }
                Integer base = ctx.resolveOptionalInt(entry, "Base");
                if (base != null) {
                    item.put("base", base);
                }
                strategy.add(item);
            }
        }
        ecsService.putClusterCapacityProviders(cluster, providers, strategy, ctx.region());
        r.setPhysicalId(cluster);
    }

    /**
     * Carries a property's whole object across verbatim ({@code AutoScalingGroupProvider},
     * {@code ManagedInstancesProvider}), resolving intrinsics and decapitalizing keys so the stored
     * shape matches {@code CreateCapacityProvider}'s. Null when the template leaves the property out.
     */
    private Map<String, Object> apiShape(JsonNode props, String property, ProvisionContext ctx) {
        JsonNode node = props != null ? props.path(property) : null;
        if (node == null || !node.isObject()) {
            return null;
        }
        Object converted = ApiShapeConverter.convertToJava(ctx.engine().resolveNode(node));
        if (converted instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            return typed;
        }
        return null;
    }

    private void deleteCapacityProvider(String physicalId, String region) {
        // Idempotent: a provider that never got created (rollback) or was already removed is
        // delete-complete.
        if (ecsService.findActiveCapacityProvider(physicalId, region) == null) {
            LOG.debugv("ECS capacity provider {0} already gone, treating delete as complete", physicalId);
            return;
        }
        ecsService.deleteCapacityProvider(physicalId, region);
    }

    private void clearAssociations(String clusterRef, String region) {
        try {
            ecsService.putClusterCapacityProviders(clusterRef, List.of(), List.of(), region);
        } catch (AwsException e) {
            // The cluster itself is deleted right after this resource; if it is already gone there
            // is nothing left to detach. Any other failure must still fail the stack delete.
            if (!"ClusterNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("ECS cluster {0} already gone, treating association delete as complete: {1}",
                    clusterRef, e.getMessage());
        }
    }
}
