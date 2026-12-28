package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.DocumentationVersion;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the documentation of REST APIs. A part's {@code Ref} is its id alone, a version's is
 * {@code <version>|<API id>}, as a version's name counts within its API only.
 */
@ApplicationScoped
public class ApiGatewayDocumentationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String PART = "AWS::ApiGateway::DocumentationPart";
    private static final String VERSION = "AWS::ApiGateway::DocumentationVersion";

    private final ApiGatewayService apiGateway;

    @Inject
    public ApiGatewayDocumentationCfnProvisioner(ApiGatewayService apiGateway) {
        this.apiGateway = apiGateway;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PART, VERSION);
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
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case PART -> part(r, values, creates, ctx);
            case VERSION -> version(r, props, values, creates, ctx);
            default -> throw new IllegalStateException("Unhandled type: " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void part(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String api = text(values, "RestApiId");
        String properties = text(values, "Properties");
        if (creates) {
            Map<String, Object> request = new HashMap<>();
            request.put("location", MAPPER.convertValue(ApiShapeConverter.convert(structure(values, "Location"),
                    ApiShapeConverter.OMIT_NULL_PROPERTIES), new TypeReference<Map<String, Object>>() { }));
            request.put("properties", properties);
            r.setPhysicalId(apiGateway.createDocumentationPart(region, api, request).getId());
        } else {
            change(r, null, Map.of(), ctx, () -> apiGateway.updateDocumentationPart(region, api, r.getPhysicalId(),
                    replacing("/properties", properties)));
        }
        r.getAttributes().put("DocumentationPartId", r.getPhysicalId());
    }

    private void version(StackResource r, JsonNode props, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String api = text(values, "RestApiId");
        String version = text(values, "DocumentationVersion");
        String description = text(values, "Description");
        if (creates) {
            Map<String, Object> request = new HashMap<>();
            request.put("documentationVersion", version);
            request.put("description", description);
            create(VERSION, version, "ConflictException",
                    () -> apiGateway.createDocumentationVersion(region, api, request));
            r.setPhysicalId(version + "|" + api);
        } else if (description != null || ctx.changes(VERSION, props).dropped().contains("Description")) {
            change(r, null, Map.of(), ctx, () -> apiGateway.updateDocumentationVersion(region, api, version,
                    replacing("/description", description)));
        }
    }

    private static List<Map<String, String>> replacing(String path, String value) {
        Map<String, String> patch = new HashMap<>(Map.of("op", "replace", "path", path));
        patch.put("value", value);
        return List.of(patch);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (PART.equals(resourceType)) {
                apiGateway.deleteDocumentationPart(region, apiGateway.documentationPartApi(region, physicalId),
                        physicalId);
            } else {
                VersionId id = VersionId.of(physicalId);
                apiGateway.deleteDocumentationVersion(region, id.api(), id.version());
            }
        }, "NotFoundException");
    }

    private record VersionId(String version, String api) {

        static VersionId of(String physicalId) {
            int separator = physicalId.lastIndexOf('|');
            return new VersionId(physicalId.substring(0, separator), physicalId.substring(separator + 1));
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        if (PART.equals(resourceType)) {
            return apiGateway.getDocumentationPart(region, apiGateway.documentationPartApi(region, physicalId),
                    physicalId);
        }
        VersionId id = VersionId.of(physicalId);
        return apiGateway.getDocumentationVersion(region, id.api(), id.version());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (PART.equals(resourceType)) {
            apiGateway.updateDocumentationPart(region, apiGateway.documentationPartApi(region, physicalId), physicalId,
                    replacing("/properties", text(held, "properties")));
        } else {
            apiGateway.restoreDocumentationVersion(MAPPER.convertValue(held, DocumentationVersion.class));
        }
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("Documentation has no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("Documentation has no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
