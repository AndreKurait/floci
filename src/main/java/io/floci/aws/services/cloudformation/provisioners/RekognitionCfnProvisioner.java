package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rekognition.RekognitionCollectionService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Provisions {@code AWS::Rekognition::Collection}, whose physical ID is its ID. Only its tags change in place. */
@ApplicationScoped
public class RekognitionCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Rekognition::Collection";

    private final RekognitionCollectionService collections;

    @Inject
    public RekognitionCfnProvisioner(RekognitionCollectionService collections) {
        this.collections = collections;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> collections.describeCollection(named(id.getFirst()), region) != null);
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
        String region = ctx.region();
        String id = text(values(r, props, ctx), "CollectionId");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            ObjectNode request = named(id);
            tags.forEach(request.putObject("Tags")::put);
            create(TYPE, id, "ResourceAlreadyExistsException", () -> collections.createCollection(request, region));
            r.setPhysicalId(id);
        } else {
            change(r, id, tags, ctx, () -> { });
        }
        r.getAttributes().put("Arn", text(collections.describeCollection(named(id), region), "CollectionARN"));
        settle(r, tags, digest);
    }

    private static ObjectNode named(String id) {
        return MAPPER.createObjectNode().put("CollectionId", id);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return Map.of();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        // an update changes nothing but the tags
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return new LinkedHashMap<>(collections.storedTags(
                text(collections.describeCollection(named(id), region), "CollectionARN")));
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        Map<String, String> all = heldTags(id, region);
        all.putAll(tags);
        collections.replaceTags(id, all, region);
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        Map<String, String> left = heldTags(id, region);
        keys.forEach(left::remove);
        collections.replaceTags(id, left, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> collections.deleteCollection(named(physicalId), region),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
