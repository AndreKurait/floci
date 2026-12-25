package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.S3Table;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::S3Tables::Table}. {@code Ref} is the table's name, which an update can change as it can the
 * namespace: the table keeps its ARN, which is its physical ID, and its data.
 */
@ApplicationScoped
public class S3TablesTableCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::S3Tables::Table";
    private static final String GONE = "NotFoundException";
    private static final String RENAME = "s3tables:RenameTable";
    private static final String COMPACTION = "icebergCompaction";
    private static final String SNAPSHOTS = "icebergSnapshotManagement";
    private static final TypeReference<Map<String, Object>> MEMBERS = new TypeReference<>() {
    };

    private final S3TablesService tables;
    private final CfnResourceAccess access;

    @Inject
    public S3TablesTableCfnProvisioner(S3TablesService tables, CfnResourceAccess access) {
        this.tables = tables;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public String referenceValue(String physicalId) {
        if (!AwsArnUtils.isArnFor(physicalId, "s3tables")) {
            return physicalId;
        }
        try {
            return tables.getTableByArn(physicalId, AwsArnUtils.parse(physicalId).region()).getName();
        } catch (AwsException e) {
            if (GONE.equals(e.getErrorCode())) {
                return physicalId;
            }
            throw e;
        }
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
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String region = ctx.region();
        if (creates) {
            createTable(r, values, tags, ctx);
            maintain(r, values, ctx);
        } else {
            requireTagging(r, tags, ctx);
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                moveTable(r, text(values, "Namespace"), text(values, "TableName"), ctx);
                maintain(r, values, ctx);
            });
        }
        S3Table table = tables.getTableByArn(r.getPhysicalId(), region);
        r.getAttributes().put("TableARN", table.getArn());
        r.getAttributes().put("VersionToken", table.getVersionToken());
        r.getAttributes().put("WarehouseLocation", table.getWarehouseLocation());
        settle(r, tags, digest);
    }

    private void createTable(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String bucket = text(values, "TableBucketARN");
        String namespace = text(values, "Namespace");
        String name = text(values, "TableName");
        ObjectNode metadata = metadata(values);
        ObjectNode request = MAPPER.createObjectNode().put("tableBucketARN", bucket).put("namespace", namespace)
                .put("name", name).put("format", text(values, "OpenTableFormat"));
        if (metadata != null) {
            request.set("metadata", metadata);
        }
        if (values.hasNonNull("StorageClassConfiguration")) {
            request.putObject("storageClassConfiguration")
                    .put("storageClass", text(values.get("StorageClassConfiguration"), "StorageClass"));
        }
        if (!tags.isEmpty()) {
            request.set("tags", MAPPER.valueToTree(tags));
        }
        ctx.requireCall(r, "s3tables:CreateTable", request);
        create(TYPE, name, "ConflictException", () -> r.setPhysicalId(tables.createTable(bucket, namespace, name,
                text(request, "format"), members(request.path("metadata")), null,
                members(request.path("storageClassConfiguration")), tags, ctx.region()).getArn()));
    }

    /** The request's {@code metadata} for the template's {@code IcebergMetadata}, null when it has none. */
    private static ObjectNode metadata(JsonNode values) {
        if (!values.hasNonNull("IcebergMetadata")) {
            return null;
        }
        if (values.hasNonNull("WithoutMetadata")) {
            throw new AwsException("ValidationError", "IcebergMetadata and WithoutMetadata are mutually exclusive.",
                    400);
        }
        JsonNode given = values.get("IcebergMetadata");
        ObjectNode metadata = MAPPER.createObjectNode();
        ObjectNode iceberg = metadata.putObject("iceberg");
        if (given.path("IcebergSchema") instanceof ObjectNode schema) {
            iceberg.putObject("schema").set("fields", fields(schema, "SchemaFieldList"));
        }
        if (given.path("IcebergSchemaV2") instanceof ObjectNode schema) {
            ObjectNode nested = iceberg.putObject("schemaV2").put("type", text(schema, "SchemaV2FieldType"));
            nested.set("fields", fields(schema, "SchemaV2FieldList"));
            move(schema, "SchemaId", nested, "schema-id");
            move(schema, "IdentifierFieldIds", nested, "identifier-field-ids");
        }
        if (given.path("IcebergPartitionSpec") instanceof ObjectNode partitions) {
            ObjectNode spec = iceberg.putObject("partitionSpec");
            spec.set("fields", fields(partitions, "Fields"));
            move(partitions, "SpecId", spec, "spec-id");
        }
        if (given.path("IcebergSortOrder") instanceof ObjectNode sort) {
            ObjectNode order = iceberg.putObject("writeOrder");
            order.set("fields", fields(sort, "Fields"));
            move(sort, "OrderId", order, "order-id");
        }
        move(given, "TableProperties", iceberg, "properties");
        return metadata;
    }

    /** The fields {@code list} gives, their members under the names the API has for them. */
    private static JsonNode fields(JsonNode holder, String list) {
        JsonNode fields = BatchCfnKeys.camelCased(holder.path(list));
        fields.forEach(field -> {
            rename((ObjectNode) field, "sourceId", "source-id");
            rename((ObjectNode) field, "fieldId", "field-id");
            rename((ObjectNode) field, "nullOrder", "null-order");
        });
        return fields;
    }

    private static void move(JsonNode from, String name, ObjectNode to, String member) {
        if (from.hasNonNull(name)) {
            to.set(member, from.get(name));
        }
    }

    private static Map<String, Object> members(JsonNode structure) {
        return structure.isObject() ? MAPPER.convertValue(structure, MEMBERS) : null;
    }

    private void moveTable(StackResource r, String namespace, String name, ProvisionContext ctx) {
        S3Table table = tables.getTableByArn(r.getPhysicalId(), ctx.region());
        if (table.getNamespace().equals(namespace) && table.getName().equals(name)) {
            return;
        }
        String bucket = S3TablesService.tableBucketArn(table.getArn());
        ctx.requireUpdateCall(r, RENAME, named(table).put("newNamespaceName", namespace).put("newName", name));
        ctx.undoneBy(r, RENAME, named(table).put("namespace", namespace).put("name", name)
                .put("newNamespaceName", table.getNamespace()).put("newName", table.getName()));
        tables.renameTable(bucket, table.getNamespace(), table.getName(), namespace, name, null, ctx.region());
    }

    private void maintain(StackResource r, JsonNode values, ProvisionContext ctx) {
        putMaintenance(r, COMPACTION, values.path("Compaction"), List.of("TargetFileSizeMB"), ctx);
        putMaintenance(r, SNAPSHOTS, values.path("SnapshotManagement"),
                List.of("MinSnapshotsToKeep", "MaxSnapshotAgeHours"), ctx);
    }

    /** Gives the table the configuration {@code given}; one that the template does not have stays as it is. */
    private void putMaintenance(StackResource r, String type, JsonNode given, List<String> settings,
                                ProvisionContext ctx) {
        if (!given.isObject()) {
            return;
        }
        ObjectNode value = (ObjectNode) BatchCfnKeys.camelCased(take(given, "Status"));
        JsonNode limits = BatchCfnKeys.camelCased(take(given, settings.toArray(String[]::new)));
        if (!limits.isEmpty()) {
            value.putObject("settings").set(type, limits);
        }
        S3Table table = tables.getTableByArn(r.getPhysicalId(), ctx.region());
        Map<String, Object> wanted = members(value);
        if (!wanted.equals(table.getMaintenanceConfigurations().get(type))) {
            ObjectNode request = named(table).put("type", type);
            request.set("value", value);
            ctx.requireCall(r, "s3tables:PutTableMaintenanceConfiguration", request);
            tables.putTableMaintenance(S3TablesService.tableBucketArn(table.getArn()), table.getNamespace(),
                    table.getName(), type, wanted, ctx.region());
        }
    }

    /** Asks for the requests that then give the table {@code tags}. */
    private void requireTagging(StackResource r, Map<String, String> tags, ProvisionContext ctx) {
        Map<String, String> held = heldTags(r.getPhysicalId(), ctx.region());
        Map<String, String> wanted = new LinkedHashMap<>(held);
        wanted.keySet().removeAll(Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx));
        wanted.putAll(tags);
        S3TablesCfnProvisioner.requireTags(r, r.getPhysicalId(), held, wanted, ctx);
    }

    /** The members by which a request names {@code table}. */
    static ObjectNode named(S3Table table) {
        return MAPPER.createObjectNode().put("tableBucketARN", S3TablesService.tableBucketArn(table.getArn()))
                .put("namespace", table.getNamespace()).put("name", table.getName());
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return tables.listTagsForResource(arn, region);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        tables.tagResource(arn, tags, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        tables.untagResource(arn, keys, region);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        S3Table table = tables.getTableByArn(physicalId, region);
        return Map.of("namespace", table.getNamespace(), "name", table.getName(),
                "maintenance", table.getMaintenanceConfigurations());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        tables.restoreTable(physicalId, text(held, "namespace"), text(held, "name"),
                members(held.path("maintenance")), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            S3Table table = tables.getTableByArn(physicalId, region);
            access.require("s3tables:DeleteTable", named(table), region);
            tables.deleteTable(S3TablesService.tableBucketArn(physicalId), table.getNamespace(), table.getName(),
                    region);
        }, GONE);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
