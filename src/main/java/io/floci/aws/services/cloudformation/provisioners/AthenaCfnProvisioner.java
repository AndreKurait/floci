package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.athena.AthenaJsonHandler;
import io.floci.aws.services.athena.AthenaPreparedStatementService;
import io.floci.aws.services.athena.AthenaResourceType;
import io.floci.aws.services.athena.AthenaService;
import io.floci.aws.services.athena.model.PreparedStatement;
import io.floci.aws.services.athena.model.WorkGroupConfiguration;
import io.floci.aws.services.athena.model.WorkGroupTag;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions Athena workgroups, data catalogs, named queries and prepared statements. What an update does with a
 * property that the template drops follows the handlers AWS publishes for these types:
 * https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-athena
 */
@ApplicationScoped
public class AthenaCfnProvisioner extends ApiCfnLifecycle {

    private static final String DATA_CATALOG = "AWS::Athena::DataCatalog";
    private static final String NAMED_QUERY = "AWS::Athena::NamedQuery";
    private static final String PREPARED_STATEMENT = "AWS::Athena::PreparedStatement";
    private static final String WORK_GROUP = "AWS::Athena::WorkGroup";
    static final String RECURSIVE_DELETE_ATTR = "__FlociAthenaRecursiveDelete";
    private static final String SEPARATOR = "|";
    private static final int QUERY_NAME_MAX = 128;

    private final AthenaService athena;
    private final AthenaPreparedStatementService statements;
    private final AthenaJsonHandler handler;

    @Inject
    public AthenaCfnProvisioner(AthenaService athena, AthenaPreparedStatementService statements,
                                AthenaJsonHandler handler) {
        this.athena = athena;
        this.statements = statements;
        this.handler = handler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DATA_CATALOG, NAMED_QUERY, PREPARED_STATEMENT, WORK_GROUP);
    }

    /** A prepared statement's name is unique in its workgroup, so its physical ID has both; {@code Ref} is the name. */
    @Override
    public String referenceValue(String physicalId) {
        return physicalId.split("\\|", 2)[0];
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case DATA_CATALOG -> dataCatalog(r, values, tags, creates, ctx);
            case NAMED_QUERY -> namedQuery(r, values, creates, ctx);
            case PREPARED_STATEMENT -> preparedStatement(r, values, creates, ctx);
            case WORK_GROUP -> workGroup(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void workGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                           ProvisionContext ctx) {
        String name = text(values, "Name");
        String state = text(values, "State");
        String description = text(values, "Description");
        if (creates) {
            ObjectNode request = tagged(take(values, "Description").put("Name", name), tags);
            if (values.hasNonNull("WorkGroupConfiguration")) {
                request.set("Configuration", values.get("WorkGroupConfiguration"));
            }
            create(WORK_GROUP, name, request, ctx.region());
            r.setPhysicalId(name);
            if (state != null) {
                // CreateWorkGroup has no state.
                call("UpdateWorkGroup", MAPPER.createObjectNode().put("WorkGroup", name).put("State", state),
                        ctx.region());
            }
        } else {
            ObjectNode request = MAPPER.createObjectNode().put("WorkGroup", name)
                    .put("Description", description == null ? "" : description)
                    .put("State", state == null ? "ENABLED" : state);
            request.set("ConfigurationUpdates", configurationUpdates(values));
            change(r, arn(AthenaResourceType.WORKGROUP, name, ctx), tags, ctx,
                    () -> call("UpdateWorkGroup", request, ctx.region()));
        }
        r.getAttributes().put(RECURSIVE_DELETE_ATTR,
                String.valueOf(values.path("RecursiveDeleteOption").asBoolean(false)));
        JsonNode workGroup = MAPPER.valueToTree(athena.getWorkGroup(name, ctx.region()));
        String engine = text(workGroup.path("Configuration").path("EngineVersion"), "EffectiveEngineVersion");
        r.getAttributes().put("CreationTime", text(workGroup, "CreationTime"));
        r.getAttributes().put("WorkGroupConfiguration.EngineVersion.EffectiveEngineVersion", engine);
        r.getAttributes().put("WorkGroupConfigurationUpdates.EngineVersion.EffectiveEngineVersion", engine);
    }

    /**
     * The update to a template's whole configuration: what it leaves out goes back to a default, but for the managed
     * query results. {@code WorkGroupConfigurationUpdates} counts only without {@code WorkGroupConfiguration}.
     */
    private static ObjectNode configurationUpdates(JsonNode values) {
        if (!values.hasNonNull("WorkGroupConfiguration") && values.hasNonNull("WorkGroupConfigurationUpdates")) {
            ObjectNode updates = structure(values, "WorkGroupConfigurationUpdates");
            rename(updates, "ManagedQueryResultsConfiguration", "ManagedQueryResultsConfigurationUpdates");
            return updates;
        }
        ObjectNode configuration = structure(values, "WorkGroupConfiguration");
        ObjectNode updates = MAPPER.createObjectNode().put("EnforceWorkGroupConfiguration", true)
                .put("PublishCloudWatchMetricsEnabled", true).put("RequesterPaysEnabled", false);
        updates.putObject("EngineVersion").put("SelectedEngineVersion", "AUTO");
        updates.setAll(take(configuration, "EnforceWorkGroupConfiguration", "PublishCloudWatchMetricsEnabled",
                "RequesterPaysEnabled", "EngineVersion", "BytesScannedCutoffPerQuery"));
        if (!updates.has("BytesScannedCutoffPerQuery")) {
            updates.put("RemoveBytesScannedCutoffPerQuery", true);
        }
        String[] settings = {"OutputLocation", "EncryptionConfiguration", "ExpectedBucketOwner", "AclConfiguration"};
        ObjectNode results = take(configuration.path("ResultConfiguration"), settings);
        for (String setting : settings) {
            if (!results.has(setting)) {
                results.put("Remove" + setting, true);
            }
        }
        updates.set("ResultConfigurationUpdates", results);
        if (configuration.hasNonNull("ManagedQueryResultsConfiguration")) {
            updates.set("ManagedQueryResultsConfigurationUpdates",
                    configuration.get("ManagedQueryResultsConfiguration"));
        }
        return updates;
    }

    /** {@code UpdateDataCatalog} replaces the whole definition, so an update clears what the template drops. */
    private void dataCatalog(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        ObjectNode request = take(values, "Name", "Type", "Description", "Parameters");
        String name = text(values, "Name");
        if (creates) {
            create(DATA_CATALOG, name, tagged(request, tags), ctx.region());
            r.setPhysicalId(name);
        } else {
            change(r, arn(AthenaResourceType.DATA_CATALOG, name, ctx), tags, ctx,
                    () -> call("UpdateDataCatalog", request, ctx.region()));
        }
    }

    /** Every property of a named query replaces it. */
    private void namedQuery(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (!creates) {
            return;
        }
        ObjectNode request = take(values, "Name", "Database", "Description", "QueryString", "WorkGroup");
        if (!request.has("Name")) {
            request.put("Name", ctx.generatePhysicalName(r.getLogicalId(), QUERY_NAME_MAX, false));
        }
        JsonNode created = MAPPER.valueToTree(call("CreateNamedQuery", request, ctx.region()));
        r.setPhysicalId(text(created, "NamedQueryId"));
        r.getAttributes().put("NamedQueryId", text(created, "NamedQueryId"));
    }

    private void preparedStatement(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        ObjectNode request = take(values, "StatementName", "WorkGroup", "QueryStatement", "Description");
        String id = text(values, "StatementName") + SEPARATOR + text(values, "WorkGroup");
        if (creates) {
            create(PREPARED_STATEMENT, id, request, ctx.region());
            r.setPhysicalId(id);
        } else {
            change(r, null, Map.of(), ctx, () -> call("UpdatePreparedStatement", request, ctx.region()));
        }
    }

    private static ObjectNode tagged(ObjectNode request, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            ArrayNode list = request.putArray("Tags");
            tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        }
        return request;
    }

    private static String arn(AthenaResourceType kind, String name, ProvisionContext ctx) {
        return AwsArnUtils.Arn.of("athena", ctx.region(), ctx.accountId(), kind.prefix() + name).toString();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case DATA_CATALOG -> athena.getDataCatalog(region, physicalId);
            case PREPARED_STATEMENT -> statements.get(region, workGroupOf(physicalId), referenceValue(physicalId));
            case WORK_GROUP -> athena.getWorkGroup(physicalId, region);
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case DATA_CATALOG -> {
                Map<String, String> parameters = new HashMap<>();
                held.path("Parameters").properties().forEach(parameter ->
                        parameters.put(parameter.getKey(), JsonNodes.asText(parameter.getValue())));
                athena.updateDataCatalog(region, physicalId, text(held, "Type"), text(held, "Description"), parameters);
            }
            case PREPARED_STATEMENT -> {
                requireHeld(resourceType, physicalId, region);
                statements.restore(region, MAPPER.convertValue(held, PreparedStatement.class));
            }
            case WORK_GROUP -> athena.restoreWorkGroup(region, physicalId, text(held, "Description"),
                    text(held, "State"), MAPPER.convertValue(held.get("Configuration"), WorkGroupConfiguration.class));
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        }
    }

    @Override
    ObjectNode deletion(String resourceType, String physicalId) {
        ObjectNode request = MAPPER.createObjectNode();
        return switch (resourceType) {
            case DATA_CATALOG -> request.put("Name", physicalId);
            case NAMED_QUERY -> request.put("NamedQueryId", physicalId);
            case PREPARED_STATEMENT -> request.put("StatementName", referenceValue(physicalId))
                    .put("WorkGroup", workGroupOf(physicalId));
            case WORK_GROUP -> request.put("WorkGroup", physicalId);
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
    }

    private static String workGroupOf(String statementId) {
        return statementId.substring(statementId.indexOf(SEPARATOR) + 1);
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (WORK_GROUP.equals(resource.getResourceType())
                && Boolean.parseBoolean(resource.getAttributes().get(RECURSIVE_DELETE_ATTR))) {
            call("DeleteWorkGroup", deletion(WORK_GROUP, resource.getPhysicalId())
                    .put("RecursiveDeleteOption", true), region);
            return;
        }
        super.delete(resource, region);
    }

    @Override
    Object send(String action, JsonNode request, String region) throws Exception {
        return handler.handle(action, request, region).getEntity();
    }

    @Override
    String malformedCode() {
        return "InvalidRequestException";
    }

    /** Athena has one error code for most refusals, so its message tells them apart, as AWS's handlers do. */
    @Override
    boolean taken(AwsException refused) {
        return refused.getMessage() != null && refused.getMessage().contains("already exists");
    }

    @Override
    boolean gone(AwsException refused) {
        return refused.getMessage() != null && refused.getMessage().contains("not found");
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return athena.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        athena.tagResource(arn, tags.entrySet().stream()
                .map(tag -> new WorkGroupTag(tag.getKey(), tag.getValue())).toList());
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        athena.untagResource(arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
