package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions what guards and checks the data of Glue: {@code AWS::Glue::SecurityConfiguration},
 * {@code AWS::Glue::DataQualityRuleset} and {@code AWS::Glue::CustomEntityType}, whose {@code Ref} is the name, and
 * {@code AWS::Glue::DataCatalogEncryptionSettings}, whose {@code Ref} is the catalog's ID.
 *
 * <p>AWS's registry has no update handler for a security configuration, so any change replaces it, and one under the
 * same name is refused. Glue has no update call for a custom entity type: as AWS's handler does, an update deletes it
 * and creates it again under its name.
 *
 * <p>A catalog always has encryption settings. A create takes them over, so its rollback puts back the ones it found,
 * and a delete puts the defaults back.
 */
@ApplicationScoped
public class GlueSecurityCfnProvisioner implements CfnSnapshotUndo {

    private static final String CUSTOM_ENTITY_TYPE = "AWS::Glue::CustomEntityType";
    private static final String ENCRYPTION_SETTINGS = "AWS::Glue::DataCatalogEncryptionSettings";
    private static final String RULESET = "AWS::Glue::DataQualityRuleset";
    private static final String SECURITY_CONFIGURATION = "AWS::Glue::SecurityConfiguration";
    private static final String SNAPSHOT = "__FlociGlueSecurityUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociGlueSecurityTagKeys";
    private static final int NAME_MAX = 255;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final GlueService glue;
    private final GlueJsonHandler handler;

    @Inject
    public GlueSecurityCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        this.glue = glue;
        this.handler = handler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CUSTOM_ENTITY_TYPE, ENCRYPTION_SETTINGS, RULESET, SECURITY_CONFIGURATION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String type = r.getResourceType();
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        if (ENCRYPTION_SETTINGS.equals(type)) {
            encryptionSettings(r, given, ctx);
            return;
        }
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean kept = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement();
        String name = given.path("Name").stringValue(null);
        if (name == null) {
            name = kept ? ctx.priorPhysicalId() : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
        }
        switch (type) {
            case SECURITY_CONFIGURATION -> securityConfiguration(name, given, kept, ctx.region());
            case RULESET -> ruleset(r, name, given, ctx.resolveTags(props, "Tags"), kept, ctx);
            default -> customEntityType(r, name, given, ctx.resolveTags(props, "Tags"), kept, ctx);
        }
        r.setPhysicalId(name);
    }

    private void securityConfiguration(String name, JsonNode given, boolean kept, String region) {
        ObjectNode encryption = renamed(given.path("EncryptionConfiguration"), "S3Encryptions", "S3Encryption");
        if (!kept) {
            ObjectNode request = named(name);
            request.set("EncryptionConfiguration", encryption);
            call("CreateSecurityConfiguration", request, region);
        } else if (!encryption.equals(glue.getSecurityConfiguration(name, region).getEncryptionConfiguration())) {
            throw CfnExceptions.customNamedReplacement(name);
        }
    }

    private void encryptionSettings(StackResource r, JsonNode given, ProvisionContext ctx) {
        ObjectNode settings = MAPPER.createObjectNode();
        settings.setAll((ObjectNode) given.path("DataCatalogEncryptionSettings"));
        if (settings.has("ConnectionPasswordEncryption")) {
            settings.set("ConnectionPasswordEncryption",
                    renamed(settings.path("ConnectionPasswordEncryption"), "KmsKeyId", "AwsKmsKeyId"));
        }
        String catalog = given.path("CatalogId").stringValue();
        ObjectNode found = snapshot(ctx.region(), catalog, glue.getDataCatalogEncryptionSettings());
        putEncryptionSettings(catalog, settings, ctx.region());
        r.getAttributes().put(ctx.isUpdate() ? SNAPSHOT : CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR, found.toString());
        r.setPhysicalId(catalog);
    }

    private void putEncryptionSettings(String catalog, JsonNode settings, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("CatalogId", catalog);
        request.set("DataCatalogEncryptionSettings", settings);
        call("PutDataCatalogEncryptionSettings", request, region);
    }

    /** {@code UpdateDataQualityRuleset} takes no table, and leaves a description that the template drops. */
    private void ruleset(StackResource r, String name, JsonNode given, Map<String, String> tags, boolean kept,
                         ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = named(name);
        copy(given, "Description", request);
        copy(given, "Ruleset", request);
        if (kept) {
            String arn = glue.dataQualityRulesetArn(region, name);
            ObjectNode snapshot = snapshot(region, name, glue.getDataQualityRuleset(name, region));
            Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            Ec2Tags.snapshotOwned(snapshot, owned, tags, glue.getTags(arn, region),
                    r.getAttributes().get(TAG_KEYS_ATTR));
            guarded(r, ctx, snapshot, () -> {
                call("UpdateDataQualityRuleset", request, region);
                tag(arn, Ec2Tags.touched(owned, tags), tags, region);
            });
        } else {
            copy(given, "TargetTable", request);
            tags.forEach(request.putObject("Tags")::put);
            call("CreateDataQualityRuleset", request, region);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void customEntityType(StackResource r, String name, JsonNode given, Map<String, String> tags,
                                  boolean kept, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = named(name);
        copy(given, "RegexString", request);
        copy(given, "ContextWords", request);
        tags.forEach(request.putObject("Tags")::put);
        if (kept) {
            ObjectNode snapshot = snapshot(region, name, call("GetCustomEntityType", named(name), region));
            glue.getTags(glue.customEntityTypeArn(region, name), region)
                    .forEach(((ObjectNode) snapshot.path("held")).putObject("Tags")::put);
            guarded(r, ctx, snapshot, () -> {
                call("DeleteCustomEntityType", named(name), region);
                call("CreateCustomEntityType", request, region);
            });
        } else {
            call("CreateCustomEntityType", request, region);
        }
    }

    private static ObjectNode snapshot(String region, String id, Object held) {
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", id);
        snapshot.set("held", MAPPER.valueToTree(held));
        return snapshot;
    }

    /** Runs the steps of an update, which are put back when one of them fails. */
    private void guarded(StackResource r, ProvisionContext ctx, ObjectNode snapshot, Runnable steps) {
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), steps);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = snapshot.path("region").stringValue();
        String id = snapshot.path("id").stringValue();
        JsonNode held = snapshot.path("held");
        switch (resource.getResourceType()) {
            case ENCRYPTION_SETTINGS -> putEncryptionSettings(id, held, region);
            case RULESET -> {
                // The call keeps the description it has when it is given none.
                call("UpdateDataQualityRuleset", named(id).put("Description", held.path("Description").stringValue(""))
                        .put("Ruleset", held.path("Ruleset").stringValue()), region);
                tag(glue.dataQualityRulesetArn(region, id), Ec2Tags.touchedKeys(snapshot),
                        CfnRollback.snapshotTags(snapshot), region);
                Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
            }
            default -> {
                delete(CUSTOM_ENTITY_TYPE, id, region);
                call("CreateCustomEntityType", (ObjectNode) held, region);
            }
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        JsonNode found = CfnRollback.updateSnapshot(resource, CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR);
        if (found != null) {
            putEncryptionSettings(resource.getPhysicalId(), found.path("held"), region);
        } else if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case ENCRYPTION_SETTINGS -> putEncryptionSettings(physicalId, MAPPER.createObjectNode(), region);
                case RULESET -> glue.deleteDataQualityRuleset(physicalId, region);
                case SECURITY_CONFIGURATION -> glue.deleteSecurityConfiguration(physicalId, region);
                default -> call("DeleteCustomEntityType", named(physicalId), region);
            }
        }, "EntityNotFoundException");
    }

    private void tag(String arn, Set<String> touched, Map<String, String> desired, String region) {
        CfnRollback.reconcileTags(touched, desired, keys -> glue.untagResource(arn, keys, region),
                changed -> glue.tagResource(arn, changed, region));
    }

    private Object call(String action, ObjectNode request, String region) {
        return call(handler, action, request, region);
    }

    /** What Glue answers to {@code action}. */
    static Object call(GlueJsonHandler handler, String action, ObjectNode request, String region) {
        try {
            return handler.handle(action, request, region).getEntity();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(action + " failed", e);
        }
    }

    private static ObjectNode named(String name) {
        return MAPPER.createObjectNode().put("Name", name);
    }

    private static void copy(JsonNode from, String member, ObjectNode to) {
        if (from.has(member)) {
            to.set(member, from.path(member));
        }
    }

    /** A copy of {@code node} in which {@code member} has the name that Glue's own operation gives it. */
    private static ObjectNode renamed(JsonNode node, String member, String name) {
        ObjectNode renamed = (ObjectNode) node.deepCopy();
        if (renamed.has(member)) {
            renamed.set(name, renamed.remove(member));
        }
        return renamed;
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
