package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53.CidrCollections;
import io.floci.aws.services.route53.Route53Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Provisions {@code AWS::Route53::CidrCollection}: the locations of the template are all that the collection has. */
@ApplicationScoped
public class Route53CidrCollectionCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Route53::CidrCollection";

    private final Route53Service route53;
    private final CfnResourceAccess access;

    @Inject
    public Route53CidrCollectionCfnProvisioner(Route53Service route53, CfnResourceAccess access) {
        this.route53 = route53;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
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
        List<CidrCollections.Change> locations = values.path("Locations").valueStream()
                .map(location -> new CidrCollections.Change(text(location, "LocationName"), CidrCollections.PUT,
                        location.path("CidrList").valueStream().map(JsonNodes::asText).toList())).toList();
        if (creates) {
            String name = text(values, "Name");
            create(TYPE, name, "CidrCollectionAlreadyExistsException", () -> r.setPhysicalId(
                    route53.createCidrCollection(name, UUID.randomUUID().toString()).id()));
            if (!locations.isEmpty()) {
                route53.replaceCidrLocations(r.getPhysicalId(), locations);
            }
        } else {
            change(r, null, Map.of(), ctx, () -> route53.replaceCidrLocations(r.getPhysicalId(), locations));
        }
        r.getAttributes().put("Arn", route53.cidrCollectionArn(r.getPhysicalId()));
        r.getAttributes().put("Id", r.getPhysicalId());
        settle(r, Map.of(), digest);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (!route53.getCidrCollection(physicalId).locationsByBlock().isEmpty()) {
                access.requireGlobal("route53:ChangeCidrCollection",
                        MAPPER.createObjectNode().put("Id", physicalId));
            }
            route53.deleteCidrCollection(physicalId, true);
        }, "NoSuchCidrCollectionException");
    }

    /** The location of each CIDR block. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return route53.getCidrCollection(physicalId).locationsByBlock();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        route53.replaceCidrLocations(physicalId, held.properties().stream()
                .map(block -> new CidrCollections.Change(JsonNodes.asText(block.getValue()), CidrCollections.PUT,
                        List.of(block.getKey())))
                .toList());
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A CIDR collection has no tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("A CIDR collection has no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
