package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService.SchemaWithFirstVersion;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService.VersionDeletionResult;
import io.floci.aws.services.glue.schemaregistry.model.Registry;
import io.floci.aws.services.glue.schemaregistry.model.RegistryId;
import io.floci.aws.services.glue.schemaregistry.model.Schema;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Provisions the Glue Schema Registry: {@code AWS::Glue::Registry} and {@code AWS::Glue::Schema}, whose {@code Ref} is
 * the ARN, {@code AWS::Glue::SchemaVersion}, a further version of a schema, whose {@code Ref} is the version's ID, and
 * {@code AWS::Glue::SchemaVersionMetadata}, whose {@code Ref} is {@code SchemaVersionId|Key|Value}. A registry and a
 * schema change in place, the other two have nothing that does.
 */
@ApplicationScoped
public class GlueSchemaRegistryCfnProvisioner implements CfnSnapshotUndo {

    private static final String REGISTRY = "AWS::Glue::Registry";
    private static final String SCHEMA = "AWS::Glue::Schema";
    private static final String SCHEMA_VERSION = "AWS::Glue::SchemaVersion";
    private static final String SCHEMA_VERSION_METADATA = "AWS::Glue::SchemaVersionMetadata";
    private static final String SNAPSHOT = "__FlociGlueSchemaRegistryUpdateSnapshot";
    private static final String TAG_KEYS = "__FlociGlueSchemaRegistryTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final GlueSchemaRegistryService schemaRegistry;

    @Inject
    public GlueSchemaRegistryCfnProvisioner(GlueSchemaRegistryService schemaRegistry) {
        this.schemaRegistry = schemaRegistry;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REGISTRY, SCHEMA, SCHEMA_VERSION, SCHEMA_VERSION_METADATA);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String type = r.getResourceType();
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean held = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (held && !ctx.changes(type, props).requiresReplacement()) {
            r.setPhysicalId(ctx.priorPhysicalId());
            if (REGISTRY.equals(type) || SCHEMA.equals(type)) {
                update(r, given, ctx.resolveTags(props, "Tags"), ctx);
            }
            return;
        }
        String prior = held ? ctx.priorPhysicalId() : null;
        String region = ctx.region();
        switch (type) {
            case REGISTRY -> createRegistry(r, given, ctx.resolveTags(props, "Tags"), prior, region);
            case SCHEMA -> createSchema(r, given, ctx.resolveTags(props, "Tags"), prior, region);
            case SCHEMA_VERSION -> registerVersion(r, given, region);
            default -> putMetadata(r, given, region);
        }
    }

    private void createRegistry(StackResource r, JsonNode given, Map<String, String> tags, String prior,
                                String region) {
        String name = text(given, "Name");
        refuseSameName(prior, "registry/" + name, name);
        Registry created = create(REGISTRY, name,
                () -> schemaRegistry.createRegistry(name, text(given, "Description"), tags, region));
        r.setPhysicalId(created.getRegistryArn());
        r.getAttributes().put("Arn", created.getRegistryArn());
        Ec2Tags.recordKeys(r, TAG_KEYS, tags);
    }

    /** {@code CheckpointVersion} is for an update: the one version of a new schema is its checkpoint. */
    private void createSchema(StackResource r, JsonNode given, Map<String, String> tags, String prior, String region) {
        JsonNode in = given.path("Registry");
        String registryName = text(in, "Name");
        String registryArn = text(in, "Arn");
        Registry registry = schemaRegistry.getRegistry(new RegistryId(
                registryName == null && registryArn == null ? "default-registry" : registryName, registryArn), region);
        String name = text(given, "Name");
        refuseSameName(prior, "schema/" + registry.getRegistryName() + "/" + name, name);
        SchemaWithFirstVersion created = create(SCHEMA, name, () -> schemaRegistry.createSchema(
                new RegistryId(registry.getRegistryName(), null), name, text(given, "DataFormat"),
                text(given, "Compatibility"), text(given, "Description"), text(given, "SchemaDefinition"), tags,
                region));
        r.setPhysicalId(created.schema().getSchemaArn());
        r.getAttributes().put("Arn", created.schema().getSchemaArn());
        r.getAttributes().put("InitialSchemaVersionId", created.firstVersion().getSchemaVersionId());
        Ec2Tags.recordKeys(r, TAG_KEYS, tags);
    }

    /**
     * {@code RegisterSchemaVersion} answers with the version a schema already has for a definition. The stack would
     * delete that one with this resource, so the definition is refused.
     */
    private void registerVersion(StackResource r, JsonNode given, String region) {
        JsonNode in = given.path("Schema");
        SchemaId schema = new SchemaId(text(in, "RegistryName"), text(in, "SchemaName"), text(in, "SchemaArn"));
        String definition = text(given, "SchemaDefinition");
        String taken = versionWith(schema, definition, region);
        if (taken != null) {
            throw CfnExceptions.alreadyExists(SCHEMA_VERSION, taken);
        }
        r.setPhysicalId(schemaRegistry.registerSchemaVersion(schema, definition, region).getSchemaVersionId());
        r.getAttributes().put("VersionId", r.getPhysicalId());
    }

    /** The ID of the version of {@code schema} that has {@code definition}, or null. */
    private String versionWith(SchemaId schema, String definition, String region) {
        try {
            return schemaRegistry.getSchemaByDefinition(schema, definition, region).getSchemaVersionId();
        } catch (AwsException absent) {
            if ("EntityNotFoundException".equals(absent.getErrorCode())) {
                return null;
            }
            throw absent;
        }
    }

    private void putMetadata(StackResource r, JsonNode given, String region) {
        String version = text(given, "SchemaVersionId");
        String key = text(given, "Key");
        String value = text(given, "Value");
        String id = String.join("|", version, key, value);
        create(SCHEMA_VERSION_METADATA, id, () -> schemaRegistry.putSchemaVersionMetadata(version, key, value, region));
        r.setPhysicalId(id);
    }

    private static <T> T create(String type, String identifier, Supplier<T> create) {
        try {
            return create.get();
        } catch (AwsException e) {
            if ("AlreadyExistsException".equals(e.getErrorCode())) {
                throw CfnExceptions.alreadyExists(type, identifier);
            }
            throw e;
        }
    }

    /** Refuses a replacement whose ARN would be the one of {@code prior}, the resource it replaces. */
    private static void refuseSameName(String prior, String resource, String name) {
        if (prior != null && AwsArnUtils.parse(prior).resource().equals(resource)) {
            throw CfnExceptions.customNamedReplacement(name);
        }
    }

    private void update(StackResource r, JsonNode given, Map<String, String> tags, ProvisionContext ctx) {
        String type = r.getResourceType();
        String arn = r.getPhysicalId();
        String region = ctx.region();
        ObjectNode wanted = MAPPER.createObjectNode().put("description", text(given, "Description"));
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("arn", arn);
        if (REGISTRY.equals(type)) {
            snapshot.put("description",
                    schemaRegistry.getRegistry(new RegistryId(null, arn), region).getDescription());
        } else {
            Schema before = schemaRegistry.getSchema(new SchemaId(null, null, arn), region);
            // UpdateSchema cannot take a description away.
            snapshot.put("description", before.getDescription() == null ? "" : before.getDescription())
                    .put("compatibility", before.getCompatibility()).put("checkpoint", before.getSchemaCheckpoint());
            JsonNode checkpoint = given.path("CheckpointVersion");
            wanted.put("compatibility", text(given, "Compatibility"));
            wanted.put("checkpoint", checkpoint.path("IsLatest").asBoolean(false) ? before.getLatestSchemaVersion()
                    : number(checkpoint, "VersionNumber"));
        }
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS, ctx);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, schemaRegistry.storedTags(arn), r.getAttributes().get(TAG_KEYS));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            write(type, arn, wanted, region);
            retag(arn, owned, tags, region);
        });
        Ec2Tags.recordKeys(r, TAG_KEYS, tags);
    }

    /** A registry loses a description that {@code settings} lacks. A schema keeps what they lack. */
    private void write(String type, String arn, JsonNode settings, String region) {
        String description = text(settings, "description");
        if (REGISTRY.equals(type)) {
            schemaRegistry.updateRegistry(new RegistryId(null, arn), description, region);
            return;
        }
        SchemaId id = new SchemaId(null, null, arn);
        String compatibility = text(settings, "compatibility");
        // Glue refuses an update to the compatibility that a schema has.
        boolean same = compatibility.equals(schemaRegistry.getSchema(id, region).getCompatibility());
        schemaRegistry.updateSchema(id, same ? null : compatibility, description, number(settings, "checkpoint"),
                region);
    }

    private void retag(String arn, Collection<String> managed, Map<String, String> tags, String region) {
        CfnRollback.reconcileTags(managed, tags, dropped -> schemaRegistry.untagResource(arn, dropped, region),
                desired -> schemaRegistry.tagResource(arn, desired, region));
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = text(snapshot, "region");
        String arn = text(snapshot, "arn");
        write(resource.getResourceType(), arn, snapshot, region);
        retag(arn, Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot), region);
        Ec2Tags.restoreRecord(resource, TAG_KEYS, snapshot);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case REGISTRY -> schemaRegistry.deleteRegistry(new RegistryId(null, physicalId), region);
                case SCHEMA -> schemaRegistry.deleteSchema(new SchemaId(null, null, physicalId), region);
                case SCHEMA_VERSION -> deleteVersion(physicalId, region);
                default -> {
                    String[] parts = physicalId.split("\\|", 3);
                    schemaRegistry.removeSchemaVersionMetadata(parts[0], parts[1], parts[2], region);
                }
            }
        }, "EntityNotFoundException");
    }

    /** {@code DeleteSchemaVersions} takes version numbers, and answers with the versions it did not delete. */
    private void deleteVersion(String id, String region) {
        SchemaVersion version = schemaRegistry.getSchemaVersion(null, id, null, false, region);
        for (VersionDeletionResult result : schemaRegistry.deleteSchemaVersions(
                new SchemaId(null, null, version.getSchemaArn()), String.valueOf(version.getVersionNumber()), region)) {
            if (result.errorCode() != null) {
                throw new AwsException(result.errorCode(), result.errorMessage(), 400);
            }
        }
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }

    private static Long number(JsonNode node, String member) {
        return node.path(member).isNumber() ? node.path(member).longValue() : null;
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
