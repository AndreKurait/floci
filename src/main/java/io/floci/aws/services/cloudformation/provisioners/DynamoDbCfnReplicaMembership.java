package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Whether the table of an {@code AWS::DynamoDB::GlobalTable} is a replica of a global table: its {@code TableType}, and
 * the {@code DisassociationProtectionEnabled} of the stack's own Region in {@code Replicas}.
 */
final class DynamoDbCfnReplicaMembership {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String UPDATE_TABLE = "dynamodb:UpdateTable";
    private static final String TABLE_TYPE = "TableType";
    static final String PROTECTION = "DisassociationProtectionEnabled";
    private static final String REGIONAL = "Regional";
    private static final Set<String> TABLE_TYPES = Set.of("GlobalTableReplica", REGIONAL);
    private static final String DISASSOCIATED = "disassociated";

    /**
     * @param protection null when the template does not declare it
     * @param unchanged  whether the update is known to leave the protection as it was
     * @param former     whether the values are those of a former template
     */
    record Declared(boolean regional, Boolean protection, boolean unchanged, boolean former) {

        /** What changes at a table that stays: a protection the template did not change is left as the table has it. */
        Declared ofTable(boolean stays) {
            return stays && unchanged ? new Declared(regional, null, true, former) : this;
        }

        /** Whether the update takes {@code table} out of its global table. */
        boolean disassociates(TableDefinition table) {
            return regional && table != null && isReplica(table);
        }
    }

    private final DynamoDbFacade dynamoDb;

    DynamoDbCfnReplicaMembership(DynamoDbFacade dynamoDb) {
        this.dynamoDb = dynamoDb;
    }

    /**
     * What the template asks for. A {@code TableType} that the previous template had with the same Regions already,
     * from before Floci read it, still has no effect where a new one is refused.
     *
     * @param props the properties with the settings of the replica in the stack's Region as the table's own
     */
    static Declared declared(JsonNode props, ProvisionContext ctx) {
        String tableType = ctx.resolveOptional(props, TABLE_TYPE);
        List<String> others = DynamoDbCfnReplicas.declared(props, ctx.region(), ctx.engine()).replicas();
        AwsException refusal = refusal(tableType, others);
        if (refusal != null && !ctx.takesFormerValues() && !heldBefore(tableType, others, ctx)) {
            throw refusal;
        }
        boolean unchanged = ctx.isUpdate() && ctx.leaves("AWS::DynamoDB::Table", props, PROTECTION);
        boolean former = ctx.takesFormerValues();
        return new Declared(refusal == null && REGIONAL.equals(tableType), protection(props, unchanged || former, ctx),
                unchanged, former);
    }

    /** One that is no boolean has no effect where the stack had it before Floci read it. */
    private static Boolean protection(JsonNode props, boolean held, ProvisionContext ctx) {
        try {
            return ctx.resolveOptionalBoolean(props, PROTECTION);
        } catch (AwsException e) {
            if (held) {
                return null;
            }
            throw e;
        }
    }

    private static AwsException refusal(String tableType, List<String> others) {
        if (tableType != null && !TABLE_TYPES.contains(tableType)) {
            return CfnPropertyTypes.modelValidation("#/TableType: " + tableType + " is not a valid enum value)");
        }
        return !REGIONAL.equals(tableType) || others.isEmpty() ? null : new AwsException("InvalidRequest",
                "TableType Regional cannot be used with replicas in other Regions", 400);
    }

    private static boolean heldBefore(String tableType, List<String> others, ProvisionContext ctx) {
        JsonNode prior = ctx.isUpdate() ? ctx.priorProperties() : null;
        return prior != null && prior.has(TABLE_TYPE)
                && Objects.equals(tableType, ctx.priorEngine().resolve(prior.get(TABLE_TYPE)))
                && others.equals(DynamoDbCfnReplicas.declared(prior, ctx.region(), ctx.priorEngine()).replicas());
    }

    private static boolean isReplica(TableDefinition table) {
        return table.getGlobalTableHomeRegion() != null;
    }

    static void snapshot(TableDefinition table, ObjectNode snapshot) {
        if (isReplica(table)) {
            snapshot.put(PROTECTION, table.isDisassociationProtectionEnabled());
        }
    }

    /**
     * Requires the {@code UpdateTable} request that {@link #apply} makes, and has a rollback ask for the one that puts
     * the protection back; nothing puts a disassociated table back.
     *
     * @param becomesReplica whether the table is one once it has the declared Regions
     */
    static void require(StackResource r, TableDefinition table, boolean becomesReplica, Declared declared,
                        ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode().put("TableName", table.getTableName());
        if (declared.disassociates(table)) {
            request.putArray("ReplicaUpdates").addObject().putObject("Disassociate").put("RegionName", ctx.region())
                    .put("DisassociationMode", "WAIT_FOR_REPLICATION");
            ctx.requireUpdateCall(r, UPDATE_TABLE, request);
        } else if (becomesReplica && changesProtection(table, declared)) {
            ctx.requireUpdateCall(r, UPDATE_TABLE, request.put(PROTECTION, declared.protection()));
            if (isReplica(table)) {
                ctx.undoneBy(r, UPDATE_TABLE, request.deepCopy().put(PROTECTION, !declared.protection()));
            }
        }
    }

    private static boolean changesProtection(TableDefinition table, Declared declared) {
        return declared.protection() != null && declared.protection() != table.isDisassociationProtectionEnabled();
    }

    /**
     * Takes the table out of its global table, which its protection can refuse and no rollback undoes, or gives it the
     * declared protection, which fails for a table that is no replica, as on AWS.
     */
    void apply(StackResource r, Scope scope, String tableName, Declared declared) {
        if (!declared.regional() && declared.protection() == null) {
            return;
        }
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
        if (declared.disassociates(table)) {
            dynamoDb.tables().disassociateReplica(scope, tableName);
            recordDisassociation(r);
        } else if (changesProtection(table, declared) && isReplica(table)) {
            dynamoDb.tables().setDisassociationProtection(scope, tableName, declared.protection());
        } else if (changesProtection(table, declared) && !declared.former()) {
            throw new AwsException("InternalFailure",
                    "Service returned error code InternalFailure (Service: DynamoDb, Status Code: 500)", 500);
        }
    }

    private static void recordDisassociation(StackResource r) {
        String raw = r.getAttributes().get(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        if (raw != null) {
            r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR,
                    ((ObjectNode) MAPPER.readTree(raw)).put(DISASSOCIATED, true).toString());
        }
    }

    /** Refuses the rollback of an update that disassociated the table: it cannot become a replica again, as on AWS. */
    static void requireUndoable(JsonNode snapshot, String tableName) {
        if (snapshot.has(DISASSOCIATED)) {
            throw new AwsException("InvalidRequest", "Table " + tableName + " was disassociated from its global table "
                    + "and cannot be restored as a replica", 400);
        }
    }

    /** Puts the protection of {@link #snapshot} back once the table has its Regions again. */
    void restore(JsonNode snapshot, Scope scope, String tableName) {
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
        if (snapshot.has(PROTECTION) && isReplica(table)
                && snapshot.path(PROTECTION).asBoolean() != table.isDisassociationProtectionEnabled()) {
            dynamoDb.tables().setDisassociationProtection(scope, tableName, snapshot.path(PROTECTION).asBoolean());
        }
    }
}
