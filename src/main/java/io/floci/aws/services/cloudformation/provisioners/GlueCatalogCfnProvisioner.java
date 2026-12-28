package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueResourceType;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.UserDefinedFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions the Data Catalog's databases, whose {@code Ref} is the name in lower case, its user defined functions,
 * whose {@code Ref} is their ARN, and its encryption settings, whose {@code Ref} is the catalog's ID.
 */
@ApplicationScoped
public class GlueCatalogCfnProvisioner extends GlueCfnLifecycle {

    private static final String DATABASE = "AWS::Glue::Database";
    private static final String ENCRYPTION_SETTINGS = "AWS::Glue::DataCatalogEncryptionSettings";
    private static final String FUNCTION = "AWS::Glue::UserDefinedFunction";
    private static final String PUT_ENCRYPTION_SETTINGS = "PutDataCatalogEncryptionSettings";
    private static final int NAME_MAX = 255;

    @Inject
    public GlueCatalogCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        super(glue, handler);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DATABASE, ENCRYPTION_SETTINGS, FUNCTION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case DATABASE -> database(r, props, values, stub, ctx);
            case ENCRYPTION_SETTINGS -> encryptionSettings(r, props, values, stub, ctx);
            case FUNCTION -> function(r, props, values, stub, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
    }

    /**
     * Another {@code DatabaseName} replaces the database. {@code DatabaseInput} updates it, and Glue refuses to rename
     * one, so another {@code Name} in there fails.
     */
    private void database(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        ObjectNode input = structure(values, "DatabaseInput");
        String named = text(input, "Name") == null ? text(values, "DatabaseName") : text(input, "Name");
        boolean kept = ctx.isUpdate() && !stub && !ctx.changes(DATABASE, props).requiresReplacement();
        String name = kept ? ctx.priorPhysicalId() : ctx.changes(DATABASE, props, named, r.getLogicalId(), NAME_MAX,
                true, GlueService::normalizeName, stub).name();
        String digest = SettledValues.digest(props, ctx);
        if (kept && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (!input.has("Name")) {
            input.put("Name", name);
        }
        ObjectNode request = take(values, "CatalogId");
        request.set("DatabaseInput", input);
        if (kept) {
            change(r, null, Map.of(), ctx, () -> call("UpdateDatabase", request.put("Name", name), ctx.region()));
        } else {
            create(DATABASE, name, request, Map.of(), ctx.region());
            r.setPhysicalId(name);
        }
        settle(r, Map.of(), digest);
    }

    private void function(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        ObjectNode request = take(values, "DatabaseName", "FunctionName");
        request.set("FunctionInput", take(values, "ClassName", "FunctionName", "FunctionType", "OwnerName", "OwnerType",
                "ResourceUris"));
        String name = GlueService.normalizeName(text(values, "FunctionName"));
        String arn = glue.arn(GlueResourceType.USER_DEFINED_FUNCTION,
                part(text(values, "DatabaseName"), "/") + "/" + name, ctx.region());
        boolean kept = ctx.isUpdate() && !stub && arn.equals(ctx.priorPhysicalId());
        if (kept && ctx.changes(FUNCTION, props).requiresReplacement()) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        String digest = SettledValues.digest(props, ctx);
        if (kept && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (kept) {
            change(r, null, Map.of(), ctx, () -> call("UpdateUserDefinedFunction", request, ctx.region()));
        } else {
            ctx.requireCreate(r, props);
            create(FUNCTION, name, request, Map.of(), ctx.region());
            r.setPhysicalId(arn);
        }
        r.getAttributes().put("Arn", arn);
        settle(r, Map.of(), digest);
    }

    /**
     * The catalog always has settings: a create takes them over, so its rollback puts back the ones it found, and a
     * delete puts the defaults back.
     */
    private void encryptionSettings(StackResource r, JsonNode props, JsonNode values, boolean stub,
                                    ProvisionContext ctx) {
        boolean kept = ctx.isUpdate() && !stub && !ctx.changes(ENCRYPTION_SETTINGS, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (kept && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        ObjectNode settings = structure(values, "DataCatalogEncryptionSettings");
        if (settings.path("ConnectionPasswordEncryption") instanceof ObjectNode passwords) {
            rename(passwords, "KmsKeyId", "AwsKmsKeyId");
        }
        ObjectNode request = take(values, "CatalogId");
        request.set("DataCatalogEncryptionSettings", settings);
        Runnable write = () -> call(PUT_ENCRYPTION_SETTINGS, request, ctx.region());
        if (kept) {
            change(r, null, Map.of(), ctx, write);
        } else {
            r.setPhysicalId(text(values, "CatalogId"));
            takeOver(r, null, Map.of(), ctx, write);
        }
        settle(r, Map.of(), digest);
    }

    /** The database and the name in a function's ARN. */
    private static String[] functionName(String arn) {
        String prefix = ":" + GlueResourceType.USER_DEFINED_FUNCTION.prefix();
        return arn.substring(arn.indexOf(prefix) + prefix.length()).split("/", 2);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case DATABASE -> glue.getDatabase(physicalId);
            case ENCRYPTION_SETTINGS -> glue.getDataCatalogEncryptionSettings();
            case FUNCTION -> glue.getUserDefinedFunction(functionName(physicalId)[0], functionName(physicalId)[1]);
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (ENCRYPTION_SETTINGS.equals(resourceType)) {
            putEncryptionSettings(held, region);
            return;
        }
        requireHeld(resourceType, physicalId, region);
        Class<?> model = DATABASE.equals(resourceType) ? Database.class : UserDefinedFunction.class;
        glue.restore(MAPPER.convertValue(held, model), region);
    }

    @Override
    ObjectNode deletion(String resourceType, String physicalId) {
        if (DATABASE.equals(resourceType)) {
            return MAPPER.createObjectNode().put("Name", physicalId);
        }
        String[] name = functionName(physicalId);
        return MAPPER.createObjectNode().put("DatabaseName", name[0]).put("FunctionName", name[1]);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (ENCRYPTION_SETTINGS.equals(resourceType)) {
            putEncryptionSettings(MAPPER.createObjectNode(), region);
            return;
        }
        super.delete(resourceType, physicalId, region);
    }

    private void putEncryptionSettings(JsonNode settings, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.set("DataCatalogEncryptionSettings", settings);
        call(PUT_ENCRYPTION_SETTINGS, request, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
