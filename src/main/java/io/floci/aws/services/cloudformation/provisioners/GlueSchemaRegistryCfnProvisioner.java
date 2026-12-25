package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueResourceType;
import io.floci.aws.services.glue.GlueService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions the Glue schema registry's types: registries and schemas, whose {@code Ref} is their ARN, the further
 * versions of a schema, whose {@code Ref} is the version's ID, and the metadata of a version, whose {@code Ref} is
 * {@code SchemaVersionId|Key|Value}.
 */
@ApplicationScoped
public class GlueSchemaRegistryCfnProvisioner extends GlueCfnLifecycle {

    private static final String REGISTRY = "AWS::Glue::Registry";
    private static final String SCHEMA = "AWS::Glue::Schema";
    private static final String SCHEMA_VERSION = "AWS::Glue::SchemaVersion";
    private static final String SCHEMA_VERSION_METADATA = "AWS::Glue::SchemaVersionMetadata";

    @Inject
    public GlueSchemaRegistryCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        super(glue, handler);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REGISTRY, SCHEMA, SCHEMA_VERSION, SCHEMA_VERSION_METADATA);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean replaces = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!replaces && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case REGISTRY -> registry(r, values, tags, replaces, ctx);
            case SCHEMA -> schema(r, values, tags, replaces, ctx);
            case SCHEMA_VERSION -> schemaVersion(r, values, replaces, ctx);
            case SCHEMA_VERSION_METADATA -> schemaVersionMetadata(r, values, replaces, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    /** {@code UpdateRegistry} requires a description, so an update clears one that the template drops. */
    private void registry(StackResource r, JsonNode values, Map<String, String> tags, boolean replaces,
                          ProvisionContext ctx) {
        ObjectNode request = take(values, "Description");
        if (!replaces) {
            String arn = ctx.priorPhysicalId();
            request.set("RegistryId", MAPPER.createObjectNode().put("RegistryArn", arn));
            request.put("Description", orEmpty(text(values, "Description")));
            change(r, arn, tags, ctx, () -> call("UpdateRegistry", request, ctx.region()));
            return;
        }
        String name = text(values, "Name");
        String arn = glue.arn(GlueResourceType.REGISTRY, name, ctx.region());
        if (ctx.isUpdate() && arn.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        create(REGISTRY, name, request.put("RegistryName", name), tags, ctx.region());
        r.setPhysicalId(arn);
        r.getAttributes().put("Arn", arn);
    }

    /**
     * {@code CheckpointVersion} counts for an update alone, since a new schema's one version is its checkpoint. An
     * update leaves a description or a checkpoint that the template drops, as {@code UpdateSchema} does.
     */
    private void schema(StackResource r, JsonNode values, Map<String, String> tags, boolean replaces,
                        ProvisionContext ctx) {
        ObjectNode request = take(values, "Compatibility", "Description");
        if (!replaces) {
            String arn = ctx.priorPhysicalId();
            JsonNode checkpoint = values.path("CheckpointVersion");
            JsonNode version = checkpoint.path("IsLatest").asBoolean(false)
                    ? MAPPER.valueToTree(held(SCHEMA, arn, ctx.region())).path("LatestSchemaVersion")
                    : checkpoint.path("VersionNumber");
            request.set("SchemaId", MAPPER.createObjectNode().put("SchemaArn", arn));
            if (version.isNumber()) {
                request.set("SchemaVersionNumber", MAPPER.createObjectNode().set("VersionNumber", version));
            }
            change(r, arn, tags, ctx, () -> call("UpdateSchema", request, ctx.region()));
            return;
        }
        String name = text(values, "Name");
        ObjectNode registry = structure(values, "Registry");
        rename(registry, "Name", "RegistryName");
        rename(registry, "Arn", "RegistryArn");
        request.setAll(take(values, "DataFormat", "SchemaDefinition"));
        request.put("SchemaName", name);
        if (!registry.isEmpty()) {
            request.set("RegistryId", registry);
        }
        if (ctx.isUpdate() && ctx.priorPhysicalId().endsWith(":" + GlueResourceType.SCHEMA.prefix()
                + registryName(registry) + "/" + name)) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        JsonNode created = MAPPER.valueToTree(create(SCHEMA, name, request, tags, ctx.region()));
        r.setPhysicalId(text(created, "SchemaArn"));
        r.getAttributes().put("Arn", text(created, "SchemaArn"));
        r.getAttributes().put("InitialSchemaVersionId", text(created, "SchemaVersionId"));
    }

    private static String registryName(ObjectNode registry) {
        String arn = text(registry, "RegistryArn");
        if (arn != null) {
            return AwsArnUtils.resourceIfArnFor(arn, "glue", "registry").orElse(arn);
        }
        return registry.has("RegistryName") ? text(registry, "RegistryName") : "default-registry";
    }

    /**
     * {@code RegisterSchemaVersion} answers with the version a schema already has for a definition. That one belongs to
     * something else, so it fails here: the stack would delete it otherwise.
     */
    private void schemaVersion(StackResource r, JsonNode values, boolean replaces, ProvisionContext ctx) {
        if (!replaces) {
            return;
        }
        ObjectNode request = take(values, "SchemaDefinition");
        request.set("SchemaId", structure(values, "Schema"));
        String taken = existing(request, ctx.region());
        if (taken != null) {
            throw CfnExceptions.alreadyExists(SCHEMA_VERSION, taken);
        }
        String id = text(MAPPER.valueToTree(call("RegisterSchemaVersion", request, ctx.region())), "SchemaVersionId");
        r.setPhysicalId(id);
        r.getAttributes().put("VersionId", id);
    }

    /** The ID of the version that already has the request's definition, or null. */
    private String existing(ObjectNode request, String region) {
        try {
            return text(MAPPER.valueToTree(call("GetSchemaByDefinition", request, region)), "SchemaVersionId");
        } catch (AwsException absent) {
            if ("EntityNotFoundException".equals(absent.getErrorCode())) {
                return null;
            }
            throw absent;
        }
    }

    private void schemaVersionMetadata(StackResource r, JsonNode values, boolean replaces, ProvisionContext ctx) {
        if (!replaces) {
            return;
        }
        String id = String.join("|", text(values, "SchemaVersionId"), text(values, "Key"), text(values, "Value"));
        try {
            call("PutSchemaVersionMetadata", metadata(id), ctx.region());
        } catch (AwsException refused) {
            if ("AlreadyExistsException".equals(refused.getErrorCode())) {
                throw CfnExceptions.alreadyExists(SCHEMA_VERSION_METADATA, id);
            }
            throw refused;
        }
        r.setPhysicalId(id);
    }

    private static ObjectNode metadata(String physicalId) {
        String[] parts = physicalId.split("\\|", 3);
        ObjectNode request = MAPPER.createObjectNode().put("SchemaVersionId", parts[0]);
        request.set("MetadataKeyValue", MAPPER.createObjectNode().put("MetadataKey", parts[1])
                .put("MetadataValue", parts[2]));
        return request;
    }

    @Override
    Object held(String resourceType, String arn, String region) {
        return call("Get" + entity(resourceType), deletion(resourceType, arn), region);
    }

    @Override
    void restore(String resourceType, String arn, JsonNode held, String region) {
        ObjectNode request = deletion(resourceType, arn);
        // UpdateRegistry requires a description, and UpdateSchema keeps the one it has when it is given none.
        request.put("Description", orEmpty(text(held, "Description")));
        if (REGISTRY.equals(resourceType)) {
            call("UpdateRegistry", request, region);
            return;
        }
        request.put("Compatibility", text(held, "Compatibility"));
        request.set("SchemaVersionNumber",
                MAPPER.createObjectNode().set("VersionNumber", held.path("SchemaCheckpoint")));
        call("UpdateSchema", request, region);
    }

    private static String orEmpty(String description) {
        return description == null ? "" : description;
    }

    @Override
    ObjectNode deletion(String resourceType, String arn) {
        ObjectNode request = MAPPER.createObjectNode();
        if (REGISTRY.equals(resourceType)) {
            request.set("RegistryId", MAPPER.createObjectNode().put("RegistryArn", arn));
        } else {
            request.set("SchemaId", MAPPER.createObjectNode().put("SchemaArn", arn));
        }
        return request;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case SCHEMA_VERSION -> CfnDeletes.safeDelete(resourceType, physicalId,
                    () -> deleteVersion(physicalId, region), "EntityNotFoundException");
            case SCHEMA_VERSION_METADATA -> CfnDeletes.safeDelete(resourceType, physicalId,
                    () -> call("RemoveSchemaVersionMetadata", metadata(physicalId), region), "EntityNotFoundException");
            default -> super.delete(resourceType, physicalId, region);
        }
    }

    /** {@code DeleteSchemaVersions} takes version numbers, and answers with the versions it did not delete. */
    private void deleteVersion(String id, String region) {
        JsonNode version = MAPPER.valueToTree(
                call("GetSchemaVersion", MAPPER.createObjectNode().put("SchemaVersionId", id), region));
        ObjectNode request = deletion(SCHEMA, text(version, "SchemaArn"));
        request.put("Versions", text(version, "VersionNumber"));
        JsonNode errors = MAPPER.valueToTree(call("DeleteSchemaVersions", request, region)).path("SchemaVersionErrors");
        if (!errors.isEmpty()) {
            JsonNode details = errors.get(0).path("ErrorDetails");
            throw new AwsException(text(details, "ErrorCode"), text(details, "ErrorMessage"), 400);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
