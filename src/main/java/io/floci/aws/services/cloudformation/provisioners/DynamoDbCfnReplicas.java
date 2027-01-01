package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.dynamodb.DynamoDbConsistencyChange;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The Regions of an {@code AWS::DynamoDB::GlobalTable} beside the stack's: the other {@code Replicas}, their
 * {@code MultiRegionConsistency} and the witness.
 */
final class DynamoDbCfnReplicas {

    private static final String CONSISTENCY = "MultiRegionConsistency";
    private static final String WITNESSES = "GlobalTableWitnesses";

    /** Null members are not declared. */
    record Regions(List<String> replicas, String mode, String witness) {}

    /** The Regions a table's replicas are added in and removed from. */
    record Changes(List<String> added, List<String> removed) {

        boolean isEmpty() {
            return added.isEmpty() && removed.isEmpty();
        }
    }

    private final DynamoDbFacade dynamoDb;

    DynamoDbCfnReplicas(DynamoDbFacade dynamoDb) {
        this.dynamoDb = dynamoDb;
    }

    static Regions declared(JsonNode props, String localRegion, CloudFormationTemplateEngine engine) {
        List<String> replicas = new ArrayList<>();
        for (String region : regions(props, "Replicas", engine)) {
            if (!region.equals(localRegion) && !replicas.contains(region)) {
                replicas.add(region);
            }
        }
        List<String> witnesses = regions(props, WITNESSES, engine);
        String mode = props == null || !props.has(CONSISTENCY) ? "" : engine.resolve(props.get(CONSISTENCY));
        return new Regions(replicas, mode.isBlank() ? null : mode, witnesses.isEmpty() ? null : witnesses.getFirst());
    }

    /**
     * Refuses a consistency and witnesses that AWS makes no global table of the {@code declared} Regions with. A stack
     * that has them already keeps them.
     */
    static void requireValid(JsonNode props, Regions declared, ProvisionContext ctx) {
        if (props == null || ctx.takesFormerValues()
                || ctx.leaves(DynamoDbCfnProvisioner.GLOBAL_TABLE, props, CONSISTENCY, WITNESSES)) {
            return;
        }
        DynamoDbCfnProvisioner.requireScalar(props, CONSISTENCY, "String", ctx);
        String mode = ctx.resolveOptionalWritten(props, CONSISTENCY);
        if (mode != null && !DynamoDbConsistencyChange.MODES.contains(mode)) {
            throw CfnPropertyTypes.modelValidation("#/" + CONSISTENCY + ": " + mode + " is not a valid enum value)");
        }
        JsonNode witness = witness(props, ctx);
        if (witness != null && !DynamoDbConsistencyChange.STRONG.equals(mode)) {
            throw new AwsException("InvalidRequest",
                    "Witnesses are not supported for global tables with MultiRegionConsistency set to EVENTUAL", 400);
        }
        if (mode != null && declared.replicas().isEmpty()) {
            throw new AwsException("InvalidRequest", "You cannot specify the MultiRegionConsistency property for a "
                    + "GlobalTable resource with only one region", 400);
        }
        if (witness != null && ctx.resolveOptionalWritten(witness, "Region") == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("globalTableWitnessUpdates.1.member.create.regionName"));
        }
    }

    private static JsonNode witness(JsonNode props, ProvisionContext ctx) {
        JsonNode witnesses = ctx.engine().resolvePropertyShape(props.get(WITNESSES));
        if (witnesses == null || witnesses.isNull()) {
            return null;
        }
        CfnPropertyTypes.requireType(WITNESSES, witnesses, JsonNodeType.ARRAY);
        if (witnesses.size() != 1) {
            throw CfnPropertyTypes.modelValidation("#/" + WITNESSES + ": expected "
                    + (witnesses.isEmpty() ? "minimum" : "maximum") + " item count: 1, found: " + witnesses.size() + ")");
        }
        JsonNode witness = ctx.engine().resolvePropertyShape(witnesses.get(0));
        CfnPropertyTypes.requireType("0", witness, JsonNodeType.OBJECT);
        DynamoDbCfnProvisioner.requireScalar(witness, "Region", "String", ctx);
        return witness;
    }

    private static List<String> regions(JsonNode props, String property, CloudFormationTemplateEngine engine) {
        List<String> regions = new ArrayList<>();
        JsonNode members = props == null ? null : engine.resolveNode(props.get(property));
        if (members != null && members.isArray()) {
            for (JsonNode member : members) {
                String region = engine.resolve(member.path("Region"));
                if (region != null && !region.isBlank()) {
                    regions.add(region);
                }
            }
        }
        return regions;
    }

    static void snapshot(TableDefinition table, ObjectNode snapshot) {
        table.getReplicaRegions().forEach(snapshot.putArray("replicaRegions")::add);
        snapshot.put("multiRegionConsistency", table.getMultiRegionConsistency());
        snapshot.put("witnessRegion", table.getWitnessRegion());
    }

    /** The Regions {@link #snapshot} kept, or null for a snapshot without them. */
    static Regions fromSnapshot(JsonNode snapshot) {
        return !snapshot.has("replicaRegions") ? null : new Regions(
                snapshot.get("replicaRegions").valueStream().map(JsonNodes::asText).toList(),
                CfnRollback.snapshotText(snapshot, "multiRegionConsistency"),
                CfnRollback.snapshotText(snapshot, "witnessRegion"));
    }

    /** Whether the table gives up strong consistency, and with it the limits it puts on the table's other settings. */
    static boolean endsStrongConsistency(TableDefinition table, Regions declared) {
        return declared != null && strong(table) && declared.replicas().isEmpty();
    }

    private static boolean strong(TableDefinition table) {
        return DynamoDbConsistencyChange.STRONG.equals(table.getMultiRegionConsistency());
    }

    /** What {@link #reconcile} does to the replicas of {@code table}. */
    static Changes changes(TableDefinition table, Regions declared) {
        List<String> existing = table.getReplicaRegions();
        return new Changes(declared.replicas().stream().filter(region -> !existing.contains(region)).toList(),
                existing.stream().filter(region -> !declared.replicas().contains(region)).toList());
    }

    /**
     * Gives the table the declared Regions: those it lacks are added and those no longer declared are removed, in one
     * request. The stack's Region is served by the table itself. A table that declares no other replica is a regional
     * table, as on AWS.
     */
    void reconcile(Scope scope, String tableName, Regions declared) {
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
        Changes changes = changes(table, declared);
        DynamoDbConsistencyChange consistency = consistency(table, declared);
        if (!consistency.equals(DynamoDbConsistencyChange.NONE)) {
            dynamoDb.tables().applyReplicaUpdates(scope, tableName, changes.added(), changes.removed(),
                    consistency);
        } else if (!changes.isEmpty()) {
            dynamoDb.tables().applyReplicaUpdates(scope, tableName, changes.added(), changes.removed());
        }
    }

    /** What puts the consistency of {@code table} back once it has the declared Regions. */
    static DynamoDbConsistencyChange consistencyBack(TableDefinition table, Regions declared) {
        DynamoDbConsistencyChange change = consistency(table, declared);
        return new DynamoDbConsistencyChange(
                endsStrongConsistency(table, declared) ? DynamoDbConsistencyChange.STRONG : null,
                change.witnessRemoved(), change.witnessAdded());
    }

    /** What the table's consistency has to change by; the service refuses what AWS does not allow. */
    static DynamoDbConsistencyChange consistency(TableDefinition table, Regions declared) {
        boolean staysStrong = strong(table) && !declared.replicas().isEmpty();
        boolean sameMode = declared.mode() == null
                || DynamoDbConsistencyChange.STRONG.equals(declared.mode()) == staysStrong;
        String witness = table.getWitnessRegion();
        return new DynamoDbConsistencyChange(sameMode ? null : declared.mode(),
                declared.witness() == null || declared.witness().equals(witness) ? null : declared.witness(),
                witness == null || witness.equals(declared.witness()) ? null : witness);
    }
}
