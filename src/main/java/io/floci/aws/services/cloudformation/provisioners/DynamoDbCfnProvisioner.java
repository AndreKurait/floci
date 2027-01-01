package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import io.floci.aws.services.dynamodb.DynamoDbConsistencyChange;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbResourceType;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.CapacityUnits;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.PointInTimeRecovery;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputChange;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputSpec;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.TimeToLive;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.WarmUnits;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.KinesisStreamingDestination;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::DynamoDB::Table}, {@code AWS::DynamoDB::GlobalTable} and the CDK legacy
 * global-table custom resource {@code Custom::DynamoDBReplica}.
 *
 * <p>Extracted from the former CloudFormation monolith. A global table is provisioned as a
 * plain table and then its {@code Replicas} property is reconciled against the tracked replica
 * regions: declared regions are added and dropped ones removed, so an UpdateStack that changes the
 * Replicas list converges. The deployment region is served by the table itself and is filtered out
 * rather than tracked as a replica. The replica custom resource is the
 * one the CDK legacy global table ({@code dynamodb.Table.replicationRegions}) emits per replica
 * region. Its provider Lambda only calls UpdateTable with a ReplicaUpdates Create, so that call is
 * applied directly against the DynamoDB service rather than through the async CDK Provider
 * framework, and its delete removes the replica the same way instead of invoking the handler.
 * {@code Ref} of a replica follows CDK's {@code <tableName>-<region>} format.
 *
 * <p>A table's {@code TimeToLiveSpecification} is reconciled against what DescribeTimeToLive
 * reports, so UpdateTimeToLive is called only when the setting differs. Its
 * {@code KinesisStreamSpecification} is reconciled against the table's active Kinesis streaming
 * destinations the same way. An in-place update of an {@code AWS::DynamoDB::Table} or
 * {@code AWS::DynamoDB::GlobalTable} keeps the settings it replaces, including a global table's
 * replica regions, so a failed stack update can put them back.
 * {@code PointInTimeRecoverySpecification} is reconciled and restored too; a global table takes it
 * from its replica in the stack's region. A destination a {@code KinesisStreamSpecification} enables
 * has DynamoDB create the service-linked roles of the operation the generated table records the
 * property putting into force ({@link IamAuthorizedActions#stackPropertyAction}) where the account
 * has none yet, as that operation made directly does ({@link CreatedServiceLinkedRoles}).
 * A table whose deletion protection is on, by the stack or through the DynamoDB API, stays: its delete
 * is refused as DeleteTable refuses it.
 */
@ApplicationScoped
public class DynamoDbCfnProvisioner implements CfnResourceProvisioner {

    static final String TABLE = "AWS::DynamoDB::Table";
    static final String GLOBAL_TABLE = "AWS::DynamoDB::GlobalTable";
    static final String REPLICA = "Custom::DynamoDBReplica";
    private static final String CREATE_ROLE = "iam:CreateServiceLinkedRole";

    private static final Logger LOG = Logger.getLogger(DynamoDbCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TimeToLive TIME_TO_LIVE_OFF = new TimeToLive(false, null);
    private static final PointInTimeRecovery POINT_IN_TIME_RECOVERY_OFF = new PointInTimeRecovery(false, null);
    private static final ThroughputSpec NO_THROUGHPUT = new ThroughputSpec(null, null);
    private static final String PAY_PER_REQUEST = "PAY_PER_REQUEST";

    private static final String REPLICA_TABLE_NAME_ATTR = "TableName";
    private static final String REPLICA_REGION_ATTR = "__FlociDynamoDbReplicaRegion";
    private static final String REPLICA_SKIP_DELETION_ATTR = "__FlociDynamoDbReplicaSkipDeletion";
    private static final int TABLE_NAME_MAX_LENGTH = 255;
    private static final String ATTRIBUTE_DEFINITIONS = "AttributeDefinitions";
    private static final String GLOBAL_SECONDARY_INDEXES = "GlobalSecondaryIndexes";
    private static final String KINESIS_STREAM_SPECIFICATION = "KinesisStreamSpecification";
    private static final String START_STREAMING = "dynamodb:EnableKinesisStreamingDestination";
    private static final String UPDATE_STREAMING = "dynamodb:UpdateKinesisStreamingDestination";
    private static final String STOP_STREAMING = "dynamodb:DisableKinesisStreamingDestination";
    private static final String RESOURCE_POLICY = "ResourcePolicy";
    /** The document this resource last attached, so a reference that now resolves differently is written again. */
    static final String APPLIED_POLICY_ATTR = "__FlociDynamoDbAppliedResourcePolicy";
    /** The document this resource last attached to the table's stream, and that stream's ARN. */
    static final String APPLIED_STREAM_POLICY_ATTR = "__FlociDynamoDbAppliedStreamPolicy";
    static final String APPLIED_STREAM_POLICY_ARN_ATTR = "__FlociDynamoDbAppliedStreamPolicyArn";
    private static final String REPLICAS = "Replicas";
    private static final String PUT_POLICY = "dynamodb:PutResourcePolicy";
    private static final String DELETE_POLICY = "dynamodb:DeleteResourcePolicy";
    private static final String STREAM_SPECIFICATION = "StreamSpecification";
    private static final String STREAM_POLICY_SNAPSHOT = "streamPolicy";
    private static final String DESTINATION_ACTIVE = "ACTIVE";
    private static final int STREAM_ARN_MIN_LENGTH = 37;
    private static final int STREAM_ARN_MAX_LENGTH = 1024;

    /** One Kinesis streaming destination a table should forward to, with its timestamp precision. */
    private record KinesisDestinationSpec(String streamArn, String precision) {
    }

    private final DynamoDbFacade dynamoDb;
    private final DynamoDbOperations operations;
    private final DynamoDbCfnTableShape tableShape;
    private final DynamoDbCfnTableSettings tableSettings;
    private final DynamoDbCfnReplicas replicas;
    private final DynamoDbCfnReplicaMembership membership;
    private final DynamoDbCfnCapacityScaling capacityScaling;
    private final DynamoDbCfnTableImport tableImport;
    private final CfnResourceAccess access;
    private final CreatedServiceLinkedRoles createdRoles;

    @Inject
    public DynamoDbCfnProvisioner(DynamoDbFacade dynamoDb, DynamoDbOperations operations,
                                  ApplicationAutoScalingService scaling, DynamoDbCfnTableImport tableImport,
                                  CfnResourceAccess access, CreatedServiceLinkedRoles createdRoles) {
        this.dynamoDb = dynamoDb;
        this.operations = operations;
        this.tableShape = new DynamoDbCfnTableShape(dynamoDb,
                (scope, request) -> callDynamoDb(scope, "UpdateTable", request));
        this.tableSettings = new DynamoDbCfnTableSettings(tableShape::update, this::callCreatingRoles, access);
        this.replicas = new DynamoDbCfnReplicas(dynamoDb);
        this.membership = new DynamoDbCfnReplicaMembership(dynamoDb);
        this.capacityScaling = new DynamoDbCfnCapacityScaling(scaling);
        this.tableImport = tableImport;
        this.access = access;
        this.createdRoles = createdRoles;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TABLE, GLOBAL_TABLE, REPLICA);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return REPLICA.equals(resourceType) ? Optional.empty()
                : properties.identifying(id -> describeOrNull(dynamoDb.scope(region), id.getFirst()) != null);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return REPLICA.equals(resourceType);
    }

    @Override
    public Set<String> requiredParts(String resourceType) {
        return GLOBAL_TABLE.equals(resourceType) ? Set.of("Replicas[Region]/Tags") : Set.of();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::DynamoDB::Table" -> provisionTable(r, props, ctx, null, replaces(TABLE, props, ctx));
            case "AWS::DynamoDB::GlobalTable" -> provisionGlobalTable(r, props, ctx);
            case "Custom::DynamoDBReplica" -> provisionReplica(r, props, ctx);
            default -> throw new IllegalStateException(
                    "DynamoDbCfnProvisioner received an unsupported type: " + r.getResourceType());
        }
    }

    /**
     * A replica's delete needs the table name and region recorded at create time; the physical id
     * alone only carries them in CDK's {@code <tableName>-<region>} form, which is the fallback.
     */
    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case "Custom::DynamoDBReplica" -> deleteReplica(resource, region);
            default -> delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case "AWS::DynamoDB::Table" -> deleteTable(physicalId, region);
            case "AWS::DynamoDB::GlobalTable" -> {
                requireDeletes(physicalId, region);
                deleteTable(physicalId, region);
                capacityScaling.removeAll(physicalId, region);
            }
            // Nothing to derive from the id alone once the attributes are gone; the replica stays.
            case "Custom::DynamoDBReplica" -> LOG.warnv(
                    "No delete implemented for resource type {0}: {1} is not removed here.",
                    resourceType, physicalId);
            default -> throw new IllegalStateException(
                    "DynamoDbCfnProvisioner received an unsupported type: " + resourceType);
        }
    }

    @Override
    public Optional<String> deleteRefusal(StackResource resource, String region) {
        if (!GLOBAL_TABLE.equals(resource.getResourceType())) {
            return Optional.empty();
        }
        try {
            requireDeletes(resource.getPhysicalId(), region);
            return Optional.empty();
        } catch (AwsException refused) {
            if (!"AccessDenied".equals(refused.getErrorCode())) {
                throw refused;
            }
            return Optional.of(refused.getMessage());
        }
    }

    /** Requires what the delete of a global table takes away beside the table in the stack's Region. */
    private void requireDeletes(String tableName, String region) {
        if (tableName == null || tableName.isBlank() || !access.enforces()) {
            return;
        }
        requireReplicaDeletes(tableName, region);
        capacityScaling.removals(tableName, region)
                .forEach(call -> access.require(call.operation(), call.body(), region));
    }

    /**
     * Requires {@code dynamodb:DeleteTable} on the table in the Region of each replica the delete of a global table
     * takes with it: "The IAM Principal executing the stack operation must have the permissions listed below in all
     * regions where you plan to have a global table replica"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-dynamodb-globaltable.html).
     * Of those, the resource type's schema gives its delete this one to remove a table by. The stack's own Region is
     * asked for as every type's delete is.
     */
    private void requireReplicaDeletes(String tableName, String region) {
        TableDefinition table = describeOrNull(dynamoDb.scope(region), tableName);
        if (table == null) {
            return;
        }
        for (String replica : table.getReplicaRegions()) {
            if (!replica.equals(region)) {
                access.require("dynamodb:DeleteTable", MAPPER.createObjectNode().put("TableName", tableName), replica);
            }
        }
    }

    private void deleteTable(String tableName, String region) {
        // Deletes get no ProvisionContext; the engine and Cloud Control run them as the stack account.
        CfnDeletes.safeDelete("DynamoDB table", tableName,
                () -> dynamoDb.tables().deleteTable(dynamoDb.scope(region), tableName),
                "ResourceNotFoundException");
    }

    /** Provisions the replica in the stack's Region as the table it is, with the settings the template gives it. */
    private void provisionGlobalTable(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean replaces = replaces(GLOBAL_TABLE, props, ctx);
        if (!replaces && changedKeys(props, ctx).contains(ATTRIBUTE_DEFINITIONS)) {
            throw new AwsException("ValidationError",
                    "Changing the type of an attribute is not supported for " + GLOBAL_TABLE + ".", 400);
        }
        // Another table starts with the capacity the template gives it, not with the one the former scaled to.
        TableDefinition current = !replaces && ctx.isUpdate() && ctx.priorPhysicalId() != null
                ? describeOrNull(new Scope(ctx.accountId(), ctx.region()), ctx.priorPhysicalId()) : null;
        JsonNode replica = localReplica(props, ctx.region(), ctx.engine());
        JsonNode prior = ctx.priorProperties();
        JsonNode priorReplica = localReplica(prior, ctx.region(), ctx.priorEngine());
        // Application Auto Scaling reaches the native backend's tables alone.
        DynamoDbCfnCapacityScaling.Declared scaled = !dynamoDb.tables().keepsTableSettings() ? null
                : new DynamoDbCfnCapacityScaling.Declared(
                        DynamoDbCfnGlobalTable.scaling(props, replica, ctx.engine()),
                        DynamoDbCfnGlobalTable.scaling(prior, priorReplica, ctx.priorEngine()));
        JsonNode before = DynamoDbCfnGlobalTable.asTable(prior, priorReplica, ctx.priorEngine(), current);
        JsonNode now = DynamoDbCfnGlobalTable.asTable(props, replica, ctx.engine(), current);
        provisionTable(r, now, ctx.as(TABLE, before, now), scaled, replaces);
    }

    private TableDefinition describeOrNull(Scope scope, String tableName) {
        try {
            return dynamoDb.tables().describeTable(scope, tableName);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    /**
     * @param scaled   the capacities a global table's template scales, or null where none can be
     * @param replaces what {@link #replaces} says of the resource's own type
     */
    private void provisionTable(StackResource r, JsonNode props, ProvisionContext ctx,
                                DynamoDbCfnCapacityScaling.Declared scaled, boolean replaces) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(engine);
        JsonNode protection = props != null
                ? types.read("DeletionProtectionEnabled", props.get("DeletionProtectionEnabled"),
                        CfnPropertyTypes.propertyShape(TABLE, "DeletionProtectionEnabled")) : null;
        types.finish();
        boolean protectionManaged = protection != null || ctx.previouslyDeclared("DeletionProtectionEnabled");
        boolean desiredProtection = protection != null && protection.booleanValue();
        String explicitName = ctx.resolveOptional(props, "TableName");
        // Without a replacement, an update without a TableName keeps the name generated on create
        // rather than minting another: a fresh name here created a second table on every
        // UpdateStack and re-pointed Ref at it. A replacing update gets a fresh generated name.
        String tableName = replaces && (explicitName == null || explicitName.isBlank())
                ? ctx.generatePhysicalName(r.getLogicalId(), TABLE_NAME_MAX_LENGTH, false)
                : ctx.stablePhysicalName(explicitName, r.getLogicalId(), TABLE_NAME_MAX_LENGTH, false);
        // A named table cannot be replaced under the same name.
        if (replaces && ctx.reusesPriorEntity(tableName)) {
            throw CfnExceptions.customNamedReplacement(tableName);
        }
        JsonNode ttlSpec = props != null ? engine.resolveNode(props.get("TimeToLiveSpecification")) : null;
        boolean ttlDeclared = ttlSpec != null && !ttlSpec.isNull();
        if (ttlDeclared) {
            CfnPropertyTypes.requireType("TimeToLiveSpecification", ttlSpec, JsonNodeType.OBJECT);
        }
        // A stack that never declared TTL leaves it alone, as AWS does, so TTL set outside the stack
        // survives an update; removing a block the previous template declared turns TTL off.
        boolean ttlManaged = ttlDeclared || ctx.previouslyDeclared("TimeToLiveSpecification");
        TimeToLive desiredTtl = ttlDeclared ? declaredTimeToLive(ttlSpec, engine) : TIME_TO_LIVE_OFF;
        // Point-in-time recovery follows TTL: a stack that never declared it leaves it alone, and removing the
        // block the previous template declared turns it off.
        JsonNode pitrSpec = props != null ? engine.resolveNode(props.get("PointInTimeRecoverySpecification")) : null;
        boolean pitrDeclared = pitrSpec != null && !pitrSpec.isNull();
        boolean pitrManaged = pitrDeclared || ctx.previouslyDeclared("PointInTimeRecoverySpecification");
        PointInTimeRecovery desiredPitr = pitrDeclared
                ? declaredPointInTimeRecovery(pitrSpec, ctx) : POINT_IN_TIME_RECOVERY_OFF;
        JsonNode kinesisSpec = props != null ? engine.resolveNode(props.get(KINESIS_STREAM_SPECIFICATION)) : null;
        boolean kinesisDeclared = kinesisSpec != null && !kinesisSpec.isNull();
        if (kinesisDeclared) {
            CfnPropertyTypes.requireType(KINESIS_STREAM_SPECIFICATION, kinesisSpec, JsonNodeType.OBJECT);
        }
        boolean kinesisManaged = kinesisDeclared || ctx.previouslyDeclared(KINESIS_STREAM_SPECIFICATION);
        List<KinesisDestinationSpec> desiredKinesis = kinesisDeclared
                ? List.of(declaredKinesisDestination(kinesisSpec, engine))
                : List.of();

        boolean plainTable = TABLE.equals(r.getResourceType());
        boolean globalTable = GLOBAL_TABLE.equals(r.getResourceType());
        // A global table's policy lives on each replica: the one in the stack's Region is this table's.
        DynamoDbCfnReplicas.Regions regions = globalTable
                ? DynamoDbCfnReplicas.declared(props, region, engine) : null;
        if (globalTable) {
            DynamoDbCfnReplicas.requireValid(props, regions, ctx);
        }
        JsonNode ownReplica = globalTable ? localReplica(props, region, engine) : null;
        DynamoDbCfnReplicaMembership.Declared member = globalTable
                ? DynamoDbCfnReplicaMembership.declared(props, ctx) : null;
        String desiredPolicy = plainTable ? declaredResourcePolicy(props, engine)
                : globalTable ? declaredResourcePolicy(ownReplica, engine) : null;
        boolean policyManaged = plainTable ? desiredPolicy != null || ctx.previouslyDeclared(RESOURCE_POLICY)
                : globalTable && (desiredPolicy != null || r.getAttributes().containsKey(APPLIED_POLICY_ATTR));
        // The stream's policy is the StreamSpecification's, or a global table's own replica's
        // ReplicaStreamSpecification's. A stack that never declared one leaves the stream's alone.
        JsonNode streamPolicySpec = plainTable ? (props != null ? props.get(STREAM_SPECIFICATION) : null)
                : ownReplica != null ? ownReplica.get("ReplicaStreamSpecification") : null;
        String desiredStreamPolicy = declaredStreamPolicy(streamPolicySpec, engine);
        boolean streamPolicyManaged = (plainTable || globalTable)
                && (desiredStreamPolicy != null || r.getAttributes().containsKey(APPLIED_STREAM_POLICY_ATTR));
        ThroughputSpec tableThroughput = declaredThroughput(props, "#", ctx);
        Map<String, ThroughputSpec> indexThroughput = new LinkedHashMap<>();
        DynamoDbCfnTableSettings.Settings settings = dynamoDb.tables().keepsTableSettings()
                ? DynamoDbCfnTableSettings.declared(props, ctx) : null;
        JsonNode sseSpec = props != null ? engine.resolveNode(props.get("SSESpecification")) : null;

        List<KeySchemaElement> keySchema = new ArrayList<>();
        List<AttributeDefinition> attrDefs = new ArrayList<>();
        List<GlobalSecondaryIndex> gsis = new ArrayList<>();
        List<LocalSecondaryIndex> lsis = new ArrayList<>();

        if (props != null && props.has("KeySchema")) {
            for (JsonNode ks : props.get("KeySchema")) {
                String attrName = engine.resolve(ks.get("AttributeName"));
                String keyType = engine.resolve(ks.get("KeyType"));
                keySchema.add(new KeySchemaElement(attrName, keyType));
            }
        }
        if (props != null && props.has("AttributeDefinitions")) {
            for (JsonNode ad : props.get("AttributeDefinitions")) {
                String attrName = engine.resolve(ad.get("AttributeName"));
                String attrType = engine.resolve(ad.get("AttributeType"));
                attrDefs.add(new AttributeDefinition(attrName, attrType));
            }
        }

        if (props != null && props.has(GLOBAL_SECONDARY_INDEXES)) {
            int indexPosition = 0;
            for (JsonNode gsiNode : props.get(GLOBAL_SECONDARY_INDEXES)) {
                String indexName = engine.resolve(gsiNode.get("IndexName"));
                List<KeySchemaElement> gsiKeySchema = new ArrayList<>();
                if (gsiNode.has("KeySchema")) {
                    for (JsonNode ks : gsiNode.get("KeySchema")) {
                        String attrName = engine.resolve(ks.get("AttributeName"));
                        String keyType = engine.resolve(ks.get("KeyType"));
                        gsiKeySchema.add(new KeySchemaElement(attrName, keyType));
                    }
                }
                String projectionType = "ALL";
                JsonNode projection = gsiNode.get("Projection");
                if (projection != null && projection.has("ProjectionType")) {
                    projectionType = engine.resolve(projection.get("ProjectionType"));
                }
                GlobalSecondaryIndex gsi = new GlobalSecondaryIndex(indexName, gsiKeySchema, null, projectionType,
                        nonKeyAttributes(projection, engine));
                ThroughputSpec declared = declaredThroughput(gsiNode, "#/GlobalSecondaryIndexes/" + indexPosition, ctx);
                if (declared.capacity() != null) {
                    gsi.setProvisionedThroughput(new ProvisionedThroughput(
                            declared.capacity().readCapacityUnits(), declared.capacity().writeCapacityUnits()));
                }
                if (declared.warm() != null) {
                    gsi.setWarmReadUnitsPerSecond(declared.warm().readUnitsPerSecond());
                    gsi.setWarmWriteUnitsPerSecond(declared.warm().writeUnitsPerSecond());
                }
                indexThroughput.put(indexName, declared);
                gsis.add(gsi);
                indexPosition++;
            }
        }

        if (props != null && props.has("LocalSecondaryIndexes")) {
            for (JsonNode lsiNode : props.get("LocalSecondaryIndexes")) {
                String indexName = engine.resolve(lsiNode.get("IndexName"));
                List<KeySchemaElement> lsiKeySchema = new ArrayList<>();
                if (lsiNode.has("KeySchema")) {
                    for (JsonNode ks : lsiNode.get("KeySchema")) {
                        String attrName = engine.resolve(ks.get("AttributeName"));
                        String keyType = engine.resolve(ks.get("KeyType"));
                        lsiKeySchema.add(new KeySchemaElement(attrName, keyType));
                    }
                }
                String projectionType = "ALL";
                JsonNode projection = lsiNode.get("Projection");
                if (projection != null && projection.has("ProjectionType")) {
                    projectionType = engine.resolve(projection.get("ProjectionType"));
                }
                lsis.add(new LocalSecondaryIndex(indexName, lsiKeySchema, null, projectionType,
                        nonKeyAttributes(projection, engine)));
            }
        }

        if (keySchema.isEmpty()) {
            keySchema.add(new KeySchemaElement("id", "HASH"));
            attrDefs.add(new AttributeDefinition("id", "S"));
        }

        Scope scope = new Scope(ctx.accountId(), region);
        boolean onDemand = PAY_PER_REQUEST.equals(ctx.resolveOptional(props, "BillingMode"));
        boolean declaresCapacity = tableThroughput.capacity() != null
                || indexThroughput.values().stream().anyMatch(spec -> spec.capacity() != null);
        if (onDemand && declaresCapacity) {
            throw new AwsException("InvalidRequest",
                    "Property ProvisionedThroughput can't be used with PAY_PER_REQUEST BillingMode.", 400);
        }
        if (plainTable && !onDemand && (tableThroughput.capacity() == null
                || indexThroughput.values().stream().anyMatch(spec -> spec.capacity() == null))) {
            throw new AwsException("InvalidRequest", "Property ProvisionedThroughput cannot be empty", 400);
        }
        boolean throughputDeclared = isDeclared(tableThroughput) || indexThroughput.values().stream()
                .anyMatch(DynamoDbCfnProvisioner::isDeclared);
        // DynamoDB Local has no ImportTable, so its table is made empty.
        JsonNode importSource = plainTable && props != null && dynamoDb.tables().keepsTableSettings()
                ? engine.resolveNodeOmittingNoValue(props.get("ImportSourceSpecification")) : null;
        List<VectorIndex> vectorIndexes = props != null && dynamoDb.tables().keepsTableSettings()
                ? DynamoDbCfnVectorIndexes.read(engine.resolveNodeOmittingNoValue(props.get("VectorIndexes")))
                : List.of();
        DynamoDbCfnTableShape.Shape newShape = new DynamoDbCfnTableShape.Shape(onDemand, tableThroughput.capacity(),
                attrDefs, gsis, vectorIndexes);
        boolean throughputPending = false;
        JsonNode started = null;
        boolean own = ctx.reusesPriorEntity(tableName);
        // An update finds its table here. CreateTable is not asked whether it exists: it checks the keys first, and a
        // table made before Floci checked their order may have them in another one.
        TableDefinition table = own ? describeOrNull(scope, tableName) : null;
        TableDefinition made = null;
        boolean asksForReplicas = globalTable && access.enforces();
        TableDefinition standing = asksForReplicas ? table : null;
        if (standing != null) {
            requireReplicaChanges(r, standing, regions, member.ofTable(own), ctx);
        }
        if (asksForReplicas) {
            requireReplicaTags(r, scope, standing, tableName, props, ctx);
            if (desiredTtl.enabled()) {
                requireAddedTimeToLive(standing, tableName, regions, ctx);
            }
            if (scaled != null) {
                requireCapacityScaling(r, standing != null, tableName, scaled, ctx);
            }
        }
        if (table == null) {
            if (ctx.isUpdate() && (own || describeOrNull(scope, tableName) == null)) {
                ctx.requireCreate(r, props, !own && describeOrNull(scope, ctx.priorPhysicalId()) != null);
            }
            try {
                if (declares(importSource)) {
                    if (!lsis.isEmpty()) {
                        throw new AwsException("ValidationException",
                                "A table imported from S3 cannot be created with local secondary indexes.", 400);
                    }
                    started = tableImport.start(scope, importSource,
                            DynamoDbCfnTableShape.creationParameters(tableName, keySchema, newShape));
                    table = identified(tableName, started);
                    throughputPending = true;
                } else if (!vectorIndexes.isEmpty()) {
                    table = identified(tableName, callDynamoDb(scope, "CreateTable",
                            DynamoDbCfnTableShape.createTableRequest(tableName, keySchema, newShape, lsis))
                            .path("TableDescription"));
                    throughputPending = true;
                } else if (throughputDeclared) {
                    table = dynamoDb.tables().createTable(scope, tableName, keySchema, attrDefs, onDemand,
                            tableThroughput, gsis, lsis);
                } else {
                    table = onDemand
                            ? dynamoDb.tables().createOnDemandTable(scope, tableName, keySchema, attrDefs, gsis, lsis)
                            : dynamoDb.tables().createTable(scope, tableName, keySchema, attrDefs, null, null, gsis,
                                    lsis);
                }
                made = table;
            } catch (AwsException e) {
                if (!"ResourceInUseException".equals(e.getErrorCode())) {
                    throw e;
                }
                throw CfnExceptions.alreadyExists(r.getResourceType(), tableName);
            }
        }

        TableDefinition createdTable = made;
        boolean created = createdTable != null;
        BooleanSupplier gone = () -> dynamoDb.tables().hasGone(scope, createdTable);
        try {
            if (started != null) {
                tableImport.await(scope, JsonNodes.asText(started.path("ImportArn")));
            } else if (throughputPending) {
                tableShape.awaitActive(scope, tableName);
            }
            // The calls below go to whatever has the name by then, and the clean-up is to take this one alone.
            if (created) {
                CfnRollback.requireThere(r.getResourceType(), tableName, gone);
            }
            // The requests above carry no warm throughput of the table.
            if (throughputPending) {
                table = reconcileThroughput(scope, tableName, dynamoDb.tables().describeTable(scope, tableName),
                        tableThroughput, indexThroughput);
            }
            // CreateTable takes SSESpecification itself; applied right after it, a refused SSEType
            // still leaves no table, as the failure below deletes the one this attempt created.
            if (created && sseSpec != null && "true".equalsIgnoreCase(ctx.resolveOptional(sseSpec, "SSEEnabled"))) {
                table = dynamoDb.tables().enableServerSideEncryption(scope, tableName,
                        ctx.resolveOptional(sseSpec, "SSEType"), ctx.resolveOptional(sseSpec, "KMSMasterKeyId"));
            }
            // TTL is read when the template declares it, and on an in-place update for the rollback
            // snapshot, so UpdateTimeToLive is called only when something differs. A rename of an
            // enabled TTL attribute fails here, and the snapshot is taken here, before anything changes.
            // A table this attempt created has no prior state to snapshot; a failure deletes it instead.
            boolean inPlaceUpdate = !created && ctx.reusesPriorEntity(tableName);
            // CloudFormation changes only what the template changed. Any other setting stays as it is on the table,
            // though it was changed outside the stack: nobody was asked whether they may write that one.
            Predicate<String> left = name -> inPlaceUpdate && ctx.leaves(TABLE, props, name);
            boolean ttlApplies = ttlManaged && !left.test("TimeToLiveSpecification");
            TimeToLive currentTtl = null;
            if (ttlDeclared || inPlaceUpdate) {
                currentTtl = dynamoDb.tables().timeToLive(scope, tableName);
                if (ttlApplies) {
                    requireTimeToLiveChangeAllowed(currentTtl, desiredTtl);
                }
            }
            PointInTimeRecovery currentPitr = pitrManaged || inPlaceUpdate
                    ? dynamoDb.tables().pointInTimeRecovery(scope, tableName) : null;
            Map<String, String> currentTags = dynamoDb.tables().listTagsOfResource(scope, table.getTableArn());
            // The policy is written when the table is new, when the update edited or removed the block, or when the
            // block resolves to another document than the one attached last (a reference to a replaced resource).
            // A policy changed outside the stack survives an update that leaves the document as it was, and one that a
            // skipped rollback left stays, too.
            boolean leavesPolicy = left.test(plainTable ? RESOURCE_POLICY : REPLICAS);
            boolean policyApplies = policyManaged
                    && (created || !ctx.isUpdate() || policyEdited(ctx.changes(TABLE, props))
                    || !Objects.equals(desiredPolicy, r.getAttributes().get(APPLIED_POLICY_ATTR))
                    && (desiredPolicy != null || globalTable && !leavesPolicy));
            boolean leavesStream = left.test(STREAM_SPECIFICATION);
            boolean leavesStreamPolicy = leavesStream && (plainTable || leavesPolicy);
            boolean streamPolicyApplies = streamPolicyManaged && (desiredStreamPolicy != null || !leavesStreamPolicy);
            if (policyApplies && inPlaceUpdate) {
                requirePolicyWrite(r, table.getTableArn(), desiredPolicy, r.getAttributes().get(APPLIED_POLICY_ATTR),
                        ctx);
            }
            if (streamPolicyApplies && leavesStream && table.isStreamEnabled()) {
                requirePolicyWrite(r, table.getStreamArn(), desiredStreamPolicy,
                        appliedStreamPolicy(r, table.getStreamArn()), ctx);
            }
            if (inPlaceUpdate && kinesisManaged && !left.test(KINESIS_STREAM_SPECIFICATION)) {
                requireKinesisDestinations(r, table, desiredKinesis, ctx);
            }
            List<GlobalSecondaryIndex> declaredIndexes = left.test(GLOBAL_SECONDARY_INDEXES)
                    ? standing(gsis, table) : gsis;
            if (inPlaceUpdate) {
                DynamoDbCfnTableShape.requireIndexChangeAllowed(table, declaredIndexes, vectorIndexes,
                        previousIndexes(ctx));
            }
            if (inPlaceUpdate) {
                String priorPolicy = policyApplies
                        ? dynamoDb.tables().resourcePolicy(scope, tableName).orElse(null)
                        : null;
                snapshotBeforeUpdate(r, ctx, scope, tableName, table, currentTtl, currentPitr, kinesisManaged,
                        policyApplies, priorPolicy, streamPolicyManaged ? streamPolicySnapshot(r, scope, table) : null,
                        scaled == null ? null : capacityScaling.snapshot(tableName, scaled, region));
                if (asksForReplicas) {
                    if (!member.disassociates(table)) {
                        undoneByFormerReplicas(r, table, regions, currentTtl, props, ctx);
                    }
                }
                if (scaled != null) {
                    capacityScaling.removeDropped(tableName, scaled, region);
                }
            }

            Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, engine);
            if (!inPlaceUpdate) {
                MovedTags.Calls calls = tagCalls(table.getTableArn(), region);
                CfnRollback.reconcileTags(currentTags, currentTags.keySet(), tags, calls.untag(), calls.tag());
                if (ctx.isUpdate()) {
                    MovedTags.record(r, tags);
                }
            } else if (!left.test("Tags")) {
                MovedTags.move(r, tags, MovedTags.owned(r, "Tags", ctx), ctx, table.getTableArn(), this::tagCalls);
            }
            // A new table gets its replicas once it is there, so what a policy says of its tags counts.
            if (asksForReplicas && standing == null) {
                requireReplicaChanges(r, table, regions, member, ctx);
            }

            // A stack that never declared a policy leaves the table's alone; removing a block the previous
            // template declared detaches the policy it attached.
            if (policyApplies) {
                reconcileResourcePolicy(scope, tableName, desiredPolicy);
                recordAppliedPolicy(r, desiredPolicy);
            }

            if (inPlaceUpdate) {
                Set<String> previousIndexes = previousIndexes(ctx);
                Kind billingMode = ctx.changes(TABLE, props).kindOf("BillingMode");
                table = tableShape.moveTo(scope, tableName, table, new DynamoDbCfnTableShape.Shape(
                        billingMode == null || billingMode == Kind.UNCHANGED ? null : onDemand,
                        tableThroughput.capacity(), attrDefs, declaredIndexes, vectorIndexes),
                        previousIndexes::contains);
                Kind encryption = ctx.changes(TABLE, props).kindOf("SSESpecification");
                if (encryption != null && encryption != Kind.UNCHANGED) {
                    boolean enabled = sseSpec != null
                            && "true".equalsIgnoreCase(ctx.resolveOptional(sseSpec, "SSEEnabled"));
                    table = setEncryption(scope, tableName, table, enabled,
                            enabled ? ctx.resolveOptional(sseSpec, "SSEType") : null,
                            enabled ? ctx.resolveOptional(sseSpec, "KMSMasterKeyId") : null);
                }
            }
            if (inPlaceUpdate) {
                JsonNode priorProperties = ctx.isUpdate() ? ctx.priorProperties() : null;
                Map<String, ThroughputSpec> changedIndexes = new LinkedHashMap<>();
                if (!left.test(GLOBAL_SECONDARY_INDEXES)) {
                    indexThroughput.forEach((indexName, spec) -> changedIndexes.put(indexName,
                            withChangedWarm(spec, priorIndex(priorProperties, indexName, ctx), ctx)));
                }
                ThroughputSpec changed = withChangedWarm(tableThroughput, priorProperties, ctx);
                table = reconcileThroughput(scope, tableName, table, left.test("ProvisionedThroughput")
                        ? new ThroughputSpec(null, changed.warm()) : changed, changedIndexes);
            }
            if (settings != null) {
                table = tableSettings.apply(scope, tableName, table, settings.without(left));
            }

            // A template that declares StreamSpecification wants a stream. Unlike the DynamoDB API,
            // the CloudFormation property carries no StreamEnabled flag: declaring the block IS the
            // request, so its presence alone turns the stream on. Without this the table is created
            // streamless and an event source mapping polls its ARN forever.
            //
            // Removing the block on an update is the inverse request: the stream is reconciled off,
            // or a table updated out of streaming would keep emitting records to whatever still holds
            // its ARN.
            JsonNode streamSpec = props != null ? props.path(STREAM_SPECIFICATION) : null;
            if (!left.test(STREAM_SPECIFICATION)) {
                if (streamSpec != null && streamSpec.isObject()) {
                    String viewType = streamSpec.has("StreamViewType")
                            ? engine.resolve(streamSpec.get("StreamViewType"))
                            : null;
                    table = dynamoDb.tables().enableStream(scope, tableName, viewType);
                } else if (table.isStreamEnabled()) {
                    table = dynamoDb.tables().disableStream(scope, tableName);
                }
            }
            if (streamPolicyApplies) {
                reconcileStreamPolicy(r, scope, tableName, table, desiredStreamPolicy, created || !ctx.isUpdate(), ctx);
            }

            // TimeToLiveSpecification is reconciled like the stream: declaring it enabled turns TTL on
            // for the attribute, and Enabled false or a block removed on an update turns it off.
            boolean disassociates = globalTable && member.disassociates(table);
            if (inPlaceUpdate && !disassociates && DynamoDbCfnReplicas.endsStrongConsistency(table, regions)) {
                replicas.reconcile(scope, tableName, regions);
            }
            if (ttlApplies && currentTtl != null) {
                reconcileTimeToLive(scope, tableName, currentTtl, desiredTtl);
            }
            boolean pitrApplies = pitrManaged && currentPitr != null && !left.test("PointInTimeRecoverySpecification");
            boolean dropsHistory = pitrApplies && dropsHistory(currentPitr, desiredPitr);
            if (pitrApplies && !dropsHistory) {
                reconcilePointInTimeRecovery(scope, tableName, currentPitr, desiredPitr);
            }

            if (kinesisManaged && !left.test(KINESIS_STREAM_SPECIFICATION)) {
                table = reconcileKinesisDestinations(scope, tableName, table, desiredKinesis, true);
            }

            r.setPhysicalId(tableName);
            r.getAttributes().put("Arn", table.getTableArn());
            // Only the global table's registry schema declares TableId read-only; a plain table exposes
            // Arn and StreamArn alone, so publishing it there would accept a Fn::GetAtt CloudFormation
            // rejects. DescribeTable reports the same value, so Fn::GetAtt and the API agree.
            if (GLOBAL_TABLE.equals(r.getResourceType())) {
                r.getAttributes().put("TableId", table.getTableId());
                if (!disassociates) {
                    List<String> added = DynamoDbCfnReplicas.changes(table, regions).added();
                    replicas.reconcile(scope, tableName, regions);
                    createReplicationRole(tableName, added);
                }
                reportUnattachedReplicaPolicies(tableName, props, ctx);
            }
            if (scaled != null) {
                capacityScaling.apply(tableName, scaled, region);
            }
            // Turned on last, so that the table a failure above leaves to delete never has it.
            if (protectionManaged && !left.test("DeletionProtectionEnabled")) {
                reconcileDeletionProtection(scope, tableName, table, desiredProtection);
            }
            // After what can be refused, as nothing puts a disassociated table back.
            if (globalTable) {
                membership.apply(r, scope, tableName, member.ofTable(inPlaceUpdate));
            }
            // The last change: a rollback does not bring back the history, and the disassociation can be refused.
            if (dropsHistory) {
                reconcilePointInTimeRecovery(scope, tableName, currentPitr, desiredPitr);
            }
            // Only a live stream has an ARN worth handing to Fn::GetAtt. Publishing one unconditionally
            // resolved to nothing on a streamless table; publishing the retained ARN of a stream that
            // has since been switched off would resolve to something no longer running. An update
            // starts from the previous attributes, so the stale entry has to be removed rather than
            // merely left unwritten.
            publishStreamArn(r, table);
            if (created) {
                CfnRollback.requireThere(r.getResourceType(), tableName, gone);
            }
            // The table the prior physical id named is deleted once the update commits, and the new
            // one is removed if the update rolls back.
            ReplacementCleanup.record(r, ctx, attributesBefore, replaces);
        } catch (RuntimeException failure) {
            // A table this attempt created would outlive the failure otherwise: the create rollback
            // deletes only a resource that carries its physical id, and a replacing update puts the
            // previous resource back. A table an in-place update changes is kept.
            // DeletionPolicy Retain does not keep it: AWS validates the tags and the stream inside
            // CreateTable, so on AWS such a failure leaves no table to retain.
            if (created) {
                CfnRollback.removeCreated(r, ctx, tableName, failure, gone,
                        () -> dynamoDb.tables().deleteCreated(scope, createdTable));
            }
            throw failure;
        }
    }

    /** The attributes an index with the projection type INCLUDE projects beside its keys. */
    private static List<String> nonKeyAttributes(JsonNode projection, CloudFormationTemplateEngine engine) {
        List<String> names = new ArrayList<>();
        JsonNode declared = projection == null ? null
                : engine.resolveNodeOmittingNoValue(projection.path("NonKeyAttributes"));
        if (declared != null && declared.isArray()) {
            declared.forEach(name -> names.add(JsonNodes.asText(name)));
        }
        return names;
    }

    /** Those of {@code indexes} that {@code table} has. */
    private static List<GlobalSecondaryIndex> standing(List<GlobalSecondaryIndex> indexes, TableDefinition table) {
        return indexes.stream().filter(index -> table.findGsi(index.getIndexName()).isPresent()).toList();
    }

    private static boolean declares(JsonNode property) {
        return property != null && property.isObject();
    }

    /** The global secondary and vector indexes the previous template declared; one made outside the stack stays. */
    private static Set<String> previousIndexes(ProvisionContext ctx) {
        Set<String> names = new HashSet<>();
        for (String indexes : List.of(GLOBAL_SECONDARY_INDEXES, "VectorIndexes")) {
            members(ctx.priorProperties(), indexes, "IndexName", ctx.priorEngine()::resolveNode).keySet()
                    .forEach(name -> names.add(JsonNodes.asText(name)));
        }
        return names;
    }

    /** So a change set says {@code Replacement: True} for a table that {@link #provisionTable} makes anew. */
    @Override
    public Map<String, CfnReplacement> conditionalReplacements(String resourceType, JsonNode priorProperties,
                                                               JsonNode properties) {
        Map<String, CfnReplacement> replacements = new HashMap<>();
        if (TABLE.equals(resourceType) || GLOBAL_TABLE.equals(resourceType)) {
            changedKeys(priorProperties, UnaryOperator.identity(), properties, UnaryOperator.identity()).stream()
                    .filter(property -> replacesFor(resourceType, property))
                    .forEach(property -> replacements.put(property, CfnReplacement.ALWAYS));
        }
        return replacements;
    }

    /**
     * Whether the update makes another table. The engine's change decides: TableName and an ordinary table's
     * ImportSourceSpecification are create-only in the registry. So does a change of the keys or the local secondary
     * indexes, which DynamoDB cannot make to a table.
     */
    private static boolean replaces(String resourceType, JsonNode props, ProvisionContext ctx) {
        return ctx.isUpdate() && ctx.priorPhysicalId() != null
                && (changedKeys(props, ctx).stream().anyMatch(property -> replacesFor(resourceType, property))
                || ctx.changes(resourceType, props).requiresReplacement());
    }

    /**
     * Whether a change of {@code property} that DynamoDB cannot make replaces the table. The registry's conditional
     * create-only properties of a global table are KeySchema and LocalSecondaryIndexes, and
     * "the resource will be replaced if it cannot be updated"
     * (https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-schema.html), but not
     * AttributeDefinitions.
     */
    private static boolean replacesFor(String resourceType, String property) {
        return TABLE.equals(resourceType) || !ATTRIBUTE_DEFINITIONS.equals(property);
    }

    private static Set<String> changedKeys(JsonNode props, ProvisionContext ctx) {
        return ctx.priorProperties() == null || ctx.priorPhysicalId() == null ? Set.of()
                : changedKeys(ctx.priorProperties(), ctx.replacementEngine()::resolveNode, props,
                        ctx.engine()::resolveNode);
    }

    /**
     * The properties with a change that DynamoDB cannot make to a table: of the keys, the local secondary indexes or an
     * attribute's type. An attribute that is added or removed belongs to a global secondary index.
     */
    private static Set<String> changedKeys(JsonNode prior, UnaryOperator<JsonNode> resolvePrior, JsonNode props,
                                           UnaryOperator<JsonNode> resolve) {
        Set<String> changed = new HashSet<>();
        if (!members(prior, "KeySchema", "AttributeName", resolvePrior)
                .equals(members(props, "KeySchema", "AttributeName", resolve))) {
            changed.add("KeySchema");
        }
        if (!localIndexes(prior, resolvePrior).equals(localIndexes(props, resolve))) {
            changed.add("LocalSecondaryIndexes");
        }
        Map<JsonNode, JsonNode> types = members(props, ATTRIBUTE_DEFINITIONS, "AttributeName", resolve);
        members(prior, ATTRIBUTE_DEFINITIONS, "AttributeName", resolvePrior).forEach((name, type) -> {
            if (!type.equals(types.getOrDefault(name, type))) {
                changed.add(ATTRIBUTE_DEFINITIONS);
            }
        });
        return changed;
    }

    /**
     * The local secondary indexes by their name, each with its keys by theirs: the order of a table's or an index's
     * HASH and RANGE key says nothing, so putting them in order is no reason to make the table anew.
     */
    private static Map<JsonNode, List<Object>> localIndexes(JsonNode props, UnaryOperator<JsonNode> resolve) {
        Map<JsonNode, List<Object>> indexes = new HashMap<>();
        members(props, "LocalSecondaryIndexes", "IndexName", resolve).forEach((name, index) -> {
            Map<String, JsonNode> rest = new HashMap<>();
            index.properties().forEach(member -> rest.put(member.getKey(), member.getValue()));
            Map<JsonNode, JsonNode> keys = members(index, "KeySchema", "AttributeName", UnaryOperator.identity());
            if (!keys.isEmpty()) {
                rest.remove("KeySchema");
            }
            indexes.put(name, List.of(rest, keys));
        });
        return indexes;
    }

    /** The members of a list property by their name, resolved as far as {@code resolve} does. */
    private static Map<JsonNode, JsonNode> members(JsonNode props, String property, String name,
                                                   UnaryOperator<JsonNode> resolve) {
        Map<JsonNode, JsonNode> members = new HashMap<>();
        JsonNode list = props == null ? null : resolve.apply(props.get(property));
        if (list != null && list.isArray()) {
            list.forEach(member -> members.put(member.path(name), member));
        }
        return members;
    }

    /** CreateTable's encryption settings as an update gives them. A table that is not encrypted by them is left alone. */
    private TableDefinition setEncryption(Scope scope, String tableName, TableDefinition table, boolean enabled,
                                          String type, String key) {
        if (enabled) {
            return dynamoDb.tables().enableServerSideEncryption(scope, tableName, type, key);
        }
        if (!table.isSseEnabled()) {
            return table;
        }
        ObjectNode request = MAPPER.createObjectNode().put("TableName", tableName);
        request.putObject("SSESpecification").put("Enabled", false);
        callDynamoDb(scope, "UpdateTable", request);
        return dynamoDb.tables().describeTable(scope, tableName);
    }

    /**
     * Reads the {@code ProvisionedThroughput} and {@code WarmThroughput} of a table or an index. Each
     * object needs its members, as CloudFormation requires: both capacity units, and at least one
     * warm member, so an empty {@code WarmThroughput} object fails.
     */
    private static ThroughputSpec declaredThroughput(JsonNode owner, String pointer, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        CapacityUnits capacity = null;
        JsonNode provisioned = owner == null ? null : engine.resolveNode(owner.get("ProvisionedThroughput"));
        if (provisioned != null && !provisioned.isNull()) {
            CfnPropertyTypes.requireType("ProvisionedThroughput", provisioned, JsonNodeType.OBJECT);
            String capacityPointer = pointer + "/ProvisionedThroughput";
            capacity = new CapacityUnits(requiredUnits(provisioned, "ReadCapacityUnits", capacityPointer, ctx),
                    requiredUnits(provisioned, "WriteCapacityUnits", capacityPointer, ctx));
        }
        WarmUnits warm = null;
        JsonNode warmNode = owner == null ? null : engine.resolveNode(owner.get("WarmThroughput"));
        if (warmNode != null && !warmNode.isNull()) {
            CfnPropertyTypes.requireType("WarmThroughput", warmNode, JsonNodeType.OBJECT);
            String warmPointer = pointer + "/WarmThroughput";
            Long read = optionalUnits(warmNode, "ReadUnitsPerSecond", warmPointer, ctx);
            Long write = optionalUnits(warmNode, "WriteUnitsPerSecond", warmPointer, ctx);
            if (read == null && write == null) {
                throw requiredProperty("ReadUnitsPerSecond");
            }
            warm = new WarmUnits(read, write);
        }
        return new ThroughputSpec(capacity, warm);
    }

    private static long requiredUnits(JsonNode owner, String member, String pointer, ProvisionContext ctx) {
        Long units = optionalUnits(owner, member, pointer, ctx);
        if (units == null) {
            throw requiredProperty(member);
        }
        return units;
    }

    private static AwsException requiredProperty(String member) {
        return new AwsException("InvalidRequest", "Required property [" + member + "] not found", 400);
    }

    /**
     * CloudFormation sends WarmThroughput in an UpdateTable only when the template's value changed
     * from the previous template, so a value the template kept is dropped here even when the table
     * has since grown past it.
     */
    private static ThroughputSpec withChangedWarm(ThroughputSpec desired, JsonNode priorOwner,
                                                  ProvisionContext ctx) {
        if (desired.warm() == null) {
            return desired;
        }
        JsonNode prior = priorOwner == null ? null : ctx.priorEngine().resolveNode(priorOwner.get("WarmThroughput"));
        if (prior == null || !prior.isObject() || !sameUnits(desired.warm().readUnitsPerSecond(),
                prior.get("ReadUnitsPerSecond")) || !sameUnits(desired.warm().writeUnitsPerSecond(),
                prior.get("WriteUnitsPerSecond"))) {
            return desired;
        }
        return new ThroughputSpec(desired.capacity(), null);
    }

    private static boolean sameUnits(Long desired, JsonNode prior) {
        boolean priorDeclared = prior != null && !prior.isNull();
        return desired == null ? !priorDeclared : priorDeclared && JsonNodes.asLong(prior, 0L) == desired;
    }

    private static JsonNode priorIndex(JsonNode priorProperties, String indexName, ProvisionContext ctx) {
        JsonNode indexes = priorProperties == null ? null
                : ctx.priorEngine().resolveNode(priorProperties.get(GLOBAL_SECONDARY_INDEXES));
        if (indexes == null || !indexes.isArray()) {
            return null;
        }
        for (JsonNode index : indexes) {
            if (indexName.equals(ctx.priorEngine().resolve(index.get("IndexName")))) {
                return index;
            }
        }
        return null;
    }

    private static Long optionalUnits(JsonNode owner, String member, String pointer, ProvisionContext ctx) {
        JsonNode declared = owner.get(member);
        if (declared != null && declared.isArray()) {
            throw CfnPropertyTypes.templateMismatch(member, "Integer", "JSONArray");
        }
        BigInteger units = ctx.resolveOptionalBigInteger(owner, member);
        if (units != null && units.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            throw CfnPropertyTypes.modelValidation(pointer + "/" + member
                    + ": expected type: Integer, found: String" + CfnPropertyTypes.INTEGER_RANGE_HINT + ")");
        }
        return units == null ? null : units.longValue();
    }

    private static boolean isDeclared(ThroughputSpec spec) {
        return spec.capacity() != null || spec.warm() != null;
    }

    /**
     * Changes the capacity and warm throughput of the table and of its existing indexes that differ
     * from what the template declares, in one UpdateTable. A declared warm value equal to the current
     * one is not sent, and a lower one is left for the API to refuse. An on-demand table has no
     * capacity to change.
     */
    private TableDefinition reconcileThroughput(Scope scope, String tableName, TableDefinition table,
                                                ThroughputSpec tableDesired,
                                                Map<String, ThroughputSpec> indexesDesired) {
        boolean provisioned = !PAY_PER_REQUEST.equals(table.getBillingMode());
        ThroughputSpec tableChange = changedThroughput(tableDesired, table.getProvisionedThroughput(),
                table.getWarmReadUnitsPerSecond(), table.getWarmWriteUnitsPerSecond(), provisioned);
        Map<String, ThroughputSpec> indexChanges = new LinkedHashMap<>();
        for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
            ThroughputSpec desired = indexesDesired.get(gsi.getIndexName());
            if (desired == null) {
                continue;
            }
            ThroughputSpec change = changedThroughput(desired, gsi.getProvisionedThroughput(),
                    table.gsiWarmReadUnits(gsi), table.gsiWarmWriteUnits(gsi), provisioned);
            if (change != null) {
                indexChanges.put(gsi.getIndexName(), change);
            }
        }
        if (tableChange == null && indexChanges.isEmpty()) {
            return table;
        }
        return dynamoDb.tables().updateThroughput(scope, tableName,
                new ThroughputChange(tableChange != null ? tableChange : NO_THROUGHPUT, indexChanges));
    }

    private static ThroughputSpec changedThroughput(ThroughputSpec desired, ProvisionedThroughput current,
                                                    long currentWarmRead, long currentWarmWrite,
                                                    boolean provisioned) {
        CapacityUnits capacity = desired.capacity();
        if (!provisioned || capacity == null || current != null
                && capacity.readCapacityUnits() == current.getReadCapacityUnits()
                && capacity.writeCapacityUnits() == current.getWriteCapacityUnits()) {
            capacity = null;
        }
        WarmUnits warm = desired.warm();
        if (warm != null && (warm.readUnitsPerSecond() == null || warm.readUnitsPerSecond() == currentWarmRead)
                && (warm.writeUnitsPerSecond() == null || warm.writeUnitsPerSecond() == currentWarmWrite)) {
            warm = null;
        }
        return capacity == null && warm == null ? null : new ThroughputSpec(capacity, warm);
    }

    /** What tells the table that the answer to its create describes from another one of the name. */
    private static TableDefinition identified(String tableName, JsonNode description) {
        TableDefinition table = new TableDefinition();
        table.setTableName(tableName);
        table.setTableId(JsonNodes.asText(description.path("TableId")));
        return table;
    }

    private JsonNode callDynamoDb(Scope scope, String action, ObjectNode request) {
        try {
            return operations.execute(new Call(scope, Api.DYNAMODB, action, request)).successBody();
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("DynamoDB " + action + " failed", failure);
        }
    }

    /**
     * As {@link #callDynamoDb}, with the service-linked role the request has DynamoDB create as the caller where the
     * account has none yet: that of Contributor Insights with the first request that enables them.
     */
    private void callCreatingRoles(Scope scope, String action, ObjectNode request) {
        String operation = "dynamodb:" + action;
        access.requireAction(CREATE_ROLE, operation, request, scope.region());
        callDynamoDb(scope, action, request);
        createdRoles.create(operation, request);
    }

    private void reconcileDeletionProtection(Scope scope, String tableName, TableDefinition table, boolean enabled) {
        if (table.isDeletionProtectionEnabled() != enabled) {
            callDynamoDb(scope, "UpdateTable", MAPPER.createObjectNode()
                    .put("TableName", tableName).put("DeletionProtectionEnabled", enabled));
        }
    }

    private static void publishStreamArn(StackResource r, TableDefinition table) {
        if (table.isStreamEnabled() && table.getStreamArn() != null) {
            r.getAttributes().put("StreamArn", table.getStreamArn());
        } else {
            r.getAttributes().remove("StreamArn");
        }
    }

    private MovedTags.Calls tagCalls(String tableArn, String region) {
        Scope scope = new Scope(AwsArnUtils.parse(tableArn).accountId(), region);
        return new MovedTags.Calls(() -> dynamoDb.tables().listTagsOfResource(scope, tableArn),
                keys -> dynamoDb.tables().untagResource(scope, tableArn, keys),
                tags -> dynamoDb.tables().tagResource(scope, tableArn, tags));
    }

    /**
     * {@code Enabled} is required and may arrive as the string {@code "true"}, so it goes through
     * the engine. Both checks run before the table is created, as AWS validates the template
     * before any resource exists. The failures carry the error code AWS CloudFormation reports.
     */
    private static TimeToLive declaredTimeToLive(JsonNode spec, CloudFormationTemplateEngine engine) {
        JsonNode enabledNode = spec.get("Enabled");
        if (enabledNode == null || enabledNode.isNull()) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (#/TimeToLiveSpecification: required key [Enabled] not found)", 400);
        }
        String enabledText = engine.resolve(enabledNode);
        if (!"true".equalsIgnoreCase(enabledText) && !"false".equalsIgnoreCase(enabledText)) {
            throw new AwsException("InvalidRequest", "Model validation failed (#/TimeToLiveSpecification/Enabled:"
                    + " expected type: Boolean, found: String)", 400);
        }
        boolean enabled = Boolean.parseBoolean(enabledText);
        String attributeName = spec.has("AttributeName") ? engine.resolve(spec.get("AttributeName")) : null;
        if (enabled && (attributeName == null || attributeName.isBlank())) {
            throw new AwsException("InvalidRequest", "Invalid request provided: AttributeName property of"
                    + " TimeToLiveSpecification is required when TTL status is enabled or when enabling TTL.", 400);
        }
        return new TimeToLive(enabled, attributeName);
    }

    /**
     * DynamoDB refuses to enable a second attribute while one is enabled, and CloudFormation
     * renames one by disabling TTL in an update and enabling the new attribute in a later one. The
     * failure carries the handler message and error code AWS CloudFormation reports.
     */
    private static void requireTimeToLiveChangeAllowed(TimeToLive current, TimeToLive desired) {
        if (desired.enabled() && current.enabled() && !desired.attributeName().equals(current.attributeName())) {
            throw new AwsException("InvalidRequest", "Invalid request provided: Cannot change time-to-live attribute"
                    + " name. To update this property, you must first disable TTL then enable TTL with the new"
                    + " attribute name.", 400);
        }
    }

    /**
     * The policy document a table's {@code ResourcePolicy} declares, as the JSON text PutResourcePolicy takes, or
     * null when the template declares none. CloudFormation requires the block's {@code PolicyDocument}.
     */
    private static String declaredResourcePolicy(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode spec = props != null ? engine.resolveNode(props.get(RESOURCE_POLICY)) : null;
        if (spec == null || spec.isNull()) {
            return null;
        }
        CfnPropertyTypes.requireType(RESOURCE_POLICY, spec, JsonNodeType.OBJECT);
        if (!spec.hasNonNull("PolicyDocument")) {
            throw CfnPropertyTypes.modelValidation("#/ResourcePolicy: required key [PolicyDocument] not found)");
        }
        // The document is resolved here, strictly, from the template's own node: an intrinsic that resolves
        // to nothing would otherwise be stored as text and change what the statements match.
        JsonNode declared = props.get(RESOURCE_POLICY);
        JsonNode document = declared.hasNonNull("PolicyDocument") ? declared.get("PolicyDocument")
                : spec.get("PolicyDocument");
        return engine.resolveJsonAttributeStrict(document);
    }

    /** The policy document a stream specification's {@code ResourcePolicy} declares, or null when it declares none. */
    private static String declaredStreamPolicy(JsonNode streamSpec, CloudFormationTemplateEngine engine) {
        return streamSpec != null && streamSpec.isObject() ? declaredResourcePolicy(streamSpec, engine) : null;
    }

    /**
     * The entry of a global table's {@code Replicas} for the stack's Region, the replica this table is, as the template
     * spells it, so its policy document resolves strictly; null when the template lists none. An entry the template
     * chooses with an intrinsic the stack hands over as written ({@code Fn::Select}, {@code Fn::FindInMap}) is the
     * entry it chooses, its members still as written.
     */
    private static JsonNode localReplica(JsonNode props, String region, CloudFormationTemplateEngine engine) {
        JsonNode declared = props != null ? engine.resolvePropertyShape(props.get(REPLICAS)) : null;
        JsonNode replicas = declared == null || declared.isArray() ? declared : engine.resolveNode(declared);
        if (replicas == null || !replicas.isArray()) {
            return null;
        }
        for (JsonNode entry : replicas) {
            JsonNode replica = engine.resolvePropertyShape(entry);
            if (replica != null && region.equals(engine.resolve(replica.path("Region")))) {
                return replica;
            }
        }
        return null;
    }

    /**
     * Says, as a stack event and in the log, which policies of a global table's other replicas, and of their streams,
     * are not attached: a replica in another Region has no table of its own here, only a place in this table's replica
     * list, so a Deny in either protects nothing.
     */
    private static void reportUnattachedReplicaPolicies(String tableName, JsonNode props, ProvisionContext ctx) {
        JsonNode replicas = props != null ? ctx.engine().resolveNode(props.get(REPLICAS)) : null;
        if (replicas == null || !replicas.isArray()) {
            return;
        }
        List<String> unattached = new ArrayList<>();
        for (JsonNode replica : replicas) {
            String region = ctx.engine().resolve(replica.path("Region"));
            if (ctx.region().equals(region)) {
                continue;
            }
            if (replica.hasNonNull(RESOURCE_POLICY)) {
                unattached.add("the ResourcePolicy of the replica in " + region);
            }
            if (replica.path("ReplicaStreamSpecification").hasNonNull(RESOURCE_POLICY)) {
                unattached.add("the stream ResourcePolicy of the replica in " + region);
            }
        }
        reportNotAttached(tableName, unattached, "Floci keeps a replica in another Region in this table's replica"
                + " list, with no table of its own", ctx);
    }

    /** Says, as a stack event and in the log, which of the table's declared policies are not attached, and why. */
    private static void reportNotAttached(String tableName, List<String> unattached, String why,
                                          ProvisionContext ctx) {
        if (unattached.isEmpty()) {
            return;
        }
        String reason = String.join(", ", unattached) + " not attached: " + why;
        LOG.warnv("DynamoDB table {0}: {1}", tableName, reason);
        ProvisionContext.report(ctx.progress(), tableName, ctx.isUpdate() ? "UPDATE_IN_PROGRESS" : "CREATE_IN_PROGRESS",
                reason);
    }

    private static void recordAppliedPolicy(StackResource r, String policy) {
        if (policy == null) {
            r.getAttributes().remove(APPLIED_POLICY_ATTR);
        } else {
            r.getAttributes().put(APPLIED_POLICY_ATTR, policy);
        }
    }

    /**
     * Requires what giving the table or stream {@code holder} the policy {@code desired} needs, or taking the one off
     * that the stack attached there. After a skipped rollback the templates do not tell that the update does so.
     */
    private static void requirePolicyWrite(StackResource r, String holder, String desired, String applied,
                                           ProvisionContext ctx) {
        if (Objects.equals(desired, applied)) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", holder);
        ctx.requireUpdateCall(r, desired == null ? DELETE_POLICY : PUT_POLICY, request);
        ctx.undoneBy(r, applied == null ? DELETE_POLICY : PUT_POLICY, request);
    }

    /** The policy the stack attached to {@code streamArn} last, or null when it attached none there. */
    private static String appliedStreamPolicy(StackResource r, String streamArn) {
        return streamArn.equals(r.getAttributes().get(APPLIED_STREAM_POLICY_ARN_ATTR))
                ? r.getAttributes().get(APPLIED_STREAM_POLICY_ATTR) : null;
    }

    private static boolean policyEdited(PropertyChanges changes) {
        PropertyChanges.Kind kind = changes.kindOf(RESOURCE_POLICY);
        return kind != null && kind != PropertyChanges.Kind.UNCHANGED;
    }

    /**
     * Attaches the declared stream policy to the table's stream, or detaches the one this resource attached there when
     * the template no longer declares one. It is written when the table is new, when the stream is not the one it was
     * last attached to, or when the declaration resolves to another document than the one attached last, so a policy
     * changed outside the stack survives an update that leaves the document as it was. A stream switched off keeps its
     * policy, as on AWS, and a policy declared for a table with no stream is reported as not attached.
     */
    private void reconcileStreamPolicy(StackResource r, Scope scope, String tableName, TableDefinition table,
                                       String desired, boolean fresh, ProvisionContext ctx) {
        String streamArn = table.isStreamEnabled() ? table.getStreamArn() : null;
        if (streamArn == null) {
            if (desired != null) {
                reportNotAttached(tableName, List.of("the stream ResourcePolicy"), "the table has no stream", ctx);
            }
            return;
        }
        boolean sameStream = streamArn.equals(r.getAttributes().get(APPLIED_STREAM_POLICY_ARN_ATTR));
        if (!fresh && sameStream && Objects.equals(desired, r.getAttributes().get(APPLIED_STREAM_POLICY_ATTR))) {
            return;
        }
        putStreamPolicy(scope, streamArn, desired, sameStream);
        recordAppliedStreamPolicy(r, desired, streamArn);
    }

    /** Attaches {@code policy} to the stream, or detaches the stream's when it is null and {@code detach} holds. */
    private void putStreamPolicy(Scope scope, String streamArn, String policy, boolean detach) {
        if (policy != null) {
            dynamoDb.tables().putStreamResourcePolicy(scope, streamArn, policy);
        } else if (detach) {
            detachStreamPolicy(scope, streamArn);
        }
    }

    /** As {@link #putStreamPolicy}, for a policy the stream or the one before it had. */
    private void restoreStreamPolicy(Scope scope, String streamArn, String policy, boolean detach) {
        if (policy != null) {
            dynamoDb.tables().restoreStreamResourcePolicy(scope, streamArn, policy);
        } else if (detach) {
            detachStreamPolicy(scope, streamArn);
        }
    }

    private void detachStreamPolicy(Scope scope, String streamArn) {
        if (dynamoDb.tables().streamResourcePolicy(scope, streamArn).isPresent()) {
            dynamoDb.tables().deleteStreamResourcePolicy(scope, streamArn);
        }
    }

    private static void recordAppliedStreamPolicy(StackResource r, String policy, String streamArn) {
        if (policy == null) {
            r.getAttributes().remove(APPLIED_STREAM_POLICY_ATTR);
            r.getAttributes().remove(APPLIED_STREAM_POLICY_ARN_ATTR);
        } else {
            r.getAttributes().put(APPLIED_STREAM_POLICY_ATTR, policy);
            r.getAttributes().put(APPLIED_STREAM_POLICY_ARN_ATTR, streamArn);
        }
    }

    /**
     * The stream the table has before an update, its policy, and the policy this resource attached last, so
     * {@link #rollbackUpdate} can put the stream's policy back.
     */
    private ObjectNode streamPolicySnapshot(StackResource r, Scope scope, TableDefinition table) {
        String streamArn = table.isStreamEnabled() ? table.getStreamArn() : null;
        return MAPPER.createObjectNode()
                .put("streamArn", streamArn)
                .put("policy", streamArn != null
                        ? dynamoDb.tables().streamResourcePolicy(scope, streamArn).orElse(null) : null)
                .put("applied", r.getAttributes().get(APPLIED_STREAM_POLICY_ATTR))
                .put("appliedArn", r.getAttributes().get(APPLIED_STREAM_POLICY_ARN_ATTR));
    }

    /**
     * Puts back the stream policy a failed update changed. The stream the update found gets the policy it had back; a
     * stream the rollback had to start again, as the update switched the stream off, gets the policy this resource had
     * attached, so a Deny the previous template declared still holds.
     */
    private void restoreStreamPolicy(StackResource r, Scope scope, TableDefinition table, JsonNode prior) {
        String applied = prior.path("applied").stringValue(null);
        String streamArn = table.isStreamEnabled() ? table.getStreamArn() : null;
        if (streamArn == null || streamArn.equals(prior.path("streamArn").stringValue(null))) {
            if (streamArn != null) {
                restoreStreamPolicy(scope, streamArn, prior.path("policy").stringValue(null), true);
            }
            recordAppliedStreamPolicy(r, applied, prior.path("appliedArn").stringValue(null));
        } else {
            restoreStreamPolicy(scope, streamArn, applied, false);
            recordAppliedStreamPolicy(r, applied, streamArn);
        }
    }

    /** Attaches {@code desired}, or detaches the table's policy when it is null; a table without one is left alone. */
    private void reconcileResourcePolicy(Scope scope, String tableName, String desired) {
        if (desired != null) {
            dynamoDb.tables().putResourcePolicy(scope, tableName, desired);
        } else if (dynamoDb.tables().resourcePolicy(scope, tableName).isPresent()) {
            dynamoDb.tables().deleteResourcePolicy(scope, tableName);
        }
    }

    /**
     * The declared PointInTimeRecoverySpecification: whether recovery is on, and the period in days while it is. A
     * block that turns recovery on without a period asks for the default one.
     */
    private static PointInTimeRecovery declaredPointInTimeRecovery(JsonNode spec, ProvisionContext ctx) {
        CfnPropertyTypes.requireType("PointInTimeRecoverySpecification", spec, JsonNodeType.OBJECT);
        requireScalar(spec, "PointInTimeRecoveryEnabled", "Boolean", ctx);
        requireScalar(spec, "RecoveryPeriodInDays", "Integer", ctx);
        boolean enabled = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(spec, "PointInTimeRecoveryEnabled"));
        Integer period = ctx.resolveOptionalInt(spec, "RecoveryPeriodInDays");
        if (period != null && (period < 1 || period > DynamoDbService.MAX_RECOVERY_PERIOD_DAYS)) {
            throw CfnPropertyTypes.modelValidation("#/PointInTimeRecoverySpecification/RecoveryPeriodInDays: " + period
                    + " is not between 1 and " + DynamoDbService.MAX_RECOVERY_PERIOD_DAYS + ")");
        }
        DynamoDbService.requireRecoveryPeriodOnlyWhenEnabled(enabled, period);
        if (!enabled) {
            return POINT_IN_TIME_RECOVERY_OFF;
        }
        return new PointInTimeRecovery(true, period != null ? period : DynamoDbService.DEFAULT_RECOVERY_PERIOD_DAYS);
    }

    /** Refuses a list or an object, which would otherwise resolve to blank and read as an omitted member. */
    static void requireScalar(JsonNode spec, String member, String type, ProvisionContext ctx) {
        JsonNode value = ctx.engine().resolveNodeOmittingNoValue(spec.get(member));
        if (value != null && value.isContainer()) {
            throw CfnPropertyTypes.templateMismatch(member, type, value.isArray() ? "JSONArray" : "JSONObject");
        }
    }

    /** Whether {@code desired} gives up times that {@code current} can restore the table to. */
    private static boolean dropsHistory(PointInTimeRecovery current, PointInTimeRecovery desired) {
        return current.enabled() && (!desired.enabled()
                || desired.recoveryPeriodInDays() < current.recoveryPeriodInDays());
    }

    /** Calls UpdateContinuousBackups only when the table's recovery setting differs from the desired one. */
    private void reconcilePointInTimeRecovery(Scope scope, String tableName, PointInTimeRecovery current,
                                              PointInTimeRecovery desired) {
        boolean same = desired.enabled() == current.enabled()
                && (!desired.enabled() || desired.recoveryPeriodInDays() == null
                || desired.recoveryPeriodInDays().equals(current.recoveryPeriodInDays()));
        if (!same) {
            dynamoDb.tables().updatePointInTimeRecovery(scope, tableName, desired.enabled(),
                    desired.recoveryPeriodInDays());
        }
    }

    /** Calls UpdateTimeToLive only when the table's setting differs; disabling names the current attribute. */
    private void reconcileTimeToLive(Scope scope, String tableName, TimeToLive current, TimeToLive desired) {
        if (desired.enabled() && !current.enabled()) {
            dynamoDb.tables().updateTimeToLive(scope, tableName, desired.attributeName(), true);
        } else if (!desired.enabled() && current.enabled()) {
            dynamoDb.tables().updateTimeToLive(scope, tableName, current.attributeName(), false);
        }
    }

    /**
     * Runs before the table is created, as AWS validates the template before any resource exists. An
     * empty {@code StreamArn} is present, so it passes here and fails the API's length check later.
     */
    private static KinesisDestinationSpec declaredKinesisDestination(JsonNode spec,
                                                                     CloudFormationTemplateEngine engine) {
        JsonNode streamArnNode = spec.get("StreamArn");
        String streamArn = streamArnNode == null || streamArnNode.isNull() ? null : engine.resolve(streamArnNode);
        if (streamArn == null) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (#/KinesisStreamSpecification: required key [StreamArn] not found)", 400);
        }
        JsonNode precisionNode = spec.get("ApproximateCreationDateTimePrecision");
        String precision = precisionNode == null || precisionNode.isNull()
                ? KinesisStreamingDestination.PRECISION_MILLISECOND
                : engine.resolve(precisionNode);
        if (!KinesisStreamingDestination.PRECISION_MILLISECOND.equals(precision)
                && !KinesisStreamingDestination.PRECISION_MICROSECOND.equals(precision)) {
            throw new AwsException("InvalidRequest", "Model validation failed"
                    + " (#/KinesisStreamSpecification/ApproximateCreationDateTimePrecision:"
                    + " failed validation constraint for keyword [enum])", 400);
        }
        return new KinesisDestinationSpec(streamArn, precision);
    }

    private static List<KinesisDestinationSpec> activeKinesisDestinations(TableDefinition table) {
        List<KinesisDestinationSpec> active = new ArrayList<>();
        for (KinesisStreamingDestination destination : table.getKinesisStreamingDestinations()) {
            if (DESTINATION_ACTIVE.equals(destination.getDestinationStatus())) {
                active.add(new KinesisDestinationSpec(destination.getStreamArn(),
                        destination.getApproximateCreationDateTimePrecision()));
            }
        }
        return active;
    }

    /** The destinations a table loses, keeps with another precision and gets where it is to have others. */
    private record KinesisChanges(List<KinesisDestinationSpec> stopped, List<KinesisDestinationSpec> updated,
                                  List<KinesisDestinationSpec> started) {

        static KinesisChanges of(List<KinesisDestinationSpec> active, List<KinesisDestinationSpec> desired) {
            List<KinesisDestinationSpec> given = desired.stream()
                    .filter(destination -> !active.contains(destination)).toList();
            return new KinesisChanges(
                    active.stream().filter(each -> !containsStream(desired, each.streamArn())).toList(),
                    given.stream().filter(each -> containsStream(active, each.streamArn())).toList(),
                    given.stream().filter(each -> !containsStream(active, each.streamArn())).toList());
        }
    }

    /** Requires the requests by which {@link #reconcileKinesisDestinations} changes the destinations of the table. */
    private static void requireKinesisDestinations(StackResource r, TableDefinition table,
                                                   List<KinesisDestinationSpec> desired, ProvisionContext ctx) {
        KinesisChanges changes = KinesisChanges.of(activeKinesisDestinations(table), desired);
        String name = table.getTableName();
        changes.stopped().forEach(destination -> ctx.requireMove(r, STOP_STREAMING, START_STREAMING,
                kinesisStreamingRequest(name, destination)));
        changes.updated().forEach(destination -> ctx.requireMove(r, UPDATE_STREAMING, UPDATE_STREAMING,
                kinesisStreamingRequest(name, destination)));
        changes.started().forEach(destination -> ctx.requireMove(r, START_STREAMING, STOP_STREAMING,
                kinesisStreamingRequest(name, destination)));
    }

    /**
     * Leaves exactly the desired destinations active. A destination whose precision alone differs is
     * updated in place, as CloudFormation does with one UpdateKinesisStreamingDestination call. The
     * active list is copied first: the service may hand back the stored table, whose destination list
     * the calls below change.
     * {@code fromTemplate} checks every declared {@code StreamArn} as the AWS handler does, whether
     * or not the table already forwards to it; a rollback restores destinations the table already had
     * and enables them as they were.
     */
    private TableDefinition reconcileKinesisDestinations(Scope scope, String tableName, TableDefinition table,
                                                         List<KinesisDestinationSpec> desired,
                                                         boolean fromTemplate) {
        KinesisChanges changes = KinesisChanges.of(activeKinesisDestinations(table), desired);
        if (fromTemplate) {
            desired.forEach(destination -> requireUsableStreamArn(tableName, destination.streamArn()));
            changes.started().forEach(destination -> requireKinesisStreamingRoles(scope, tableName, destination));
        }
        for (KinesisDestinationSpec destination : changes.stopped()) {
            table = dynamoDb.tables().disableKinesisStreamingDestination(scope, tableName, destination.streamArn());
        }
        for (KinesisDestinationSpec destination : changes.updated()) {
            table = dynamoDb.tables().updateKinesisStreamingDestination(scope, tableName,
                    destination.streamArn(), destination.precision());
        }
        for (KinesisDestinationSpec destination : changes.started()) {
            if (fromTemplate) {
                table = enableKinesisDestination(scope, tableName, destination);
                createKinesisStreamingRoles(tableName, destination);
            } else {
                table = dynamoDb.tables().enableKinesisStreamingDestination(scope, tableName,
                        destination.streamArn(), destination.precision());
                recreateKinesisStreamingRoles(scope, tableName, destination);
            }
        }
        return table;
    }

    /**
     * Has DynamoDB create each service-linked role of the operation the generated table records a
     * {@code KinesisStreamSpecification} putting into force, where the stack's account has none yet, as that
     * operation's request made directly has it made once it succeeds. The table records it of a plain table; the
     * handlers of a global table have the same operation and {@code iam:CreateServiceLinkedRole}.
     */
    private void createKinesisStreamingRoles(String tableName, KinesisDestinationSpec destination) {
        createdRoles.create(IamAuthorizedActions.stackPropertyAction(TABLE, KINESIS_STREAM_SPECIFICATION),
                kinesisStreamingRequest(tableName, destination));
    }

    /**
     * Requires {@code iam:CreateServiceLinkedRole} on each role {@link #createKinesisStreamingRoles} would have made,
     * as the operation's request made directly needs it. Asked before anything of the table's destinations changes.
     */
    private void requireKinesisStreamingRoles(Scope scope, String tableName, KinesisDestinationSpec destination) {
        access.requireAction(CREATE_ROLE, IamAuthorizedActions.stackPropertyAction(TABLE,
                KINESIS_STREAM_SPECIFICATION), kinesisStreamingRequest(tableName, destination), scope.region());
    }

    /**
     * Has the roles of a destination a rollback turned on again made where the account no longer has them. The
     * rollback of a stack that may not have them made goes on without: the table had its destination before.
     */
    private void recreateKinesisStreamingRoles(Scope scope, String tableName, KinesisDestinationSpec destination) {
        try {
            requireKinesisStreamingRoles(scope, tableName, destination);
        } catch (AwsException refused) {
            if (!"AccessDenied".equals(refused.getErrorCode())) {
                throw refused;
            }
            LOG.warnv("The rollback of table {0} does not have the role of its Kinesis destination made: {1}",
                    tableName, refused.getMessage());
            return;
        }
        createKinesisStreamingRoles(tableName, destination);
    }

    private static ObjectNode kinesisStreamingRequest(String tableName, KinesisDestinationSpec destination) {
        ObjectNode request = MAPPER.createObjectNode().put("TableName", tableName)
                .put("StreamArn", destination.streamArn());
        request.putObject("EnableKinesisStreamingConfiguration")
                .put("ApproximateCreationDateTimePrecision", destination.precision());
        return request;
    }

    /**
     * Has DynamoDB create the service-linked role that replicates a table to the Regions {@code added}, where the
     * account has none yet, as the {@code UpdateTable} request that adds them does. What the stack is asked for with
     * that request ({@link #requireReplicaChanges}, {@link #requireReplicaUpdates}) has the role's creation in it.
     */
    private void createReplicationRole(String tableName, List<String> added) {
        if (!added.isEmpty()) {
            createdRoles.create("dynamodb:UpdateTable",
                    replicaUpdates(tableName, added, List.of(), DynamoDbConsistencyChange.NONE));
        }
    }

    /**
     * Fails the way the AWS handler does. A {@code StreamArn} outside the API's 37 to 1024 characters
     * fails EnableKinesisStreamingDestination's own validation. Any other value that is not a Kinesis
     * stream ARN, such as a stream's name from {@code Ref}, never becomes active, so the table does
     * not stabilize.
     */
    private static void requireUsableStreamArn(String tableName, String streamArn) {
        String violation = SmithyValidationErrors.lengthOutOfRange("streamArn", streamArn,
                STREAM_ARN_MIN_LENGTH, STREAM_ARN_MAX_LENGTH);
        if (violation != null) {
            throw SmithyValidationErrors.exception("InvalidRequest", violation);
        }
        if (!AwsArnUtils.isArnFor(streamArn, "kinesis")) {
            throw notStabilized(tableName);
        }
    }

    /** A stream that does not exist, as the table's account and region see it, never becomes active either. */
    private TableDefinition enableKinesisDestination(Scope scope, String tableName,
                                                     KinesisDestinationSpec destination) {
        try {
            return dynamoDb.tables().enableKinesisStreamingDestination(scope, tableName, destination.streamArn(),
                    destination.precision());
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                throw notStabilized(tableName);
            }
            throw e;
        }
    }

    private static AwsException notStabilized(String tableName) {
        return new AwsException("NotStabilized", "Resource of type '" + TABLE + "' with identifier '" + tableName
                + "' did not stabilize.", 400);
    }

    private static boolean containsStream(List<KinesisDestinationSpec> destinations, String streamArn) {
        return destinations.stream().anyMatch(destination -> destination.streamArn().equals(streamArn));
    }

    /**
     * Keeps the stream setting, TTL setting, recovery setting, active Kinesis streaming
     * destinations, deletion protection, indexes, billing mode, encryption and capacity a table or
     * global table has before an in-place update changes them, plus the replica regions and scaled
     * capacities of a global table, with the account and region that address it, its resource policy
     * when the update writes it, and its stream's policy when the stack manages it, so
     * {@link #rollbackUpdate} can put them back. Warm throughput is not kept, as it cannot be lowered.
     */
    private static void snapshotBeforeUpdate(StackResource r, ProvisionContext ctx, Scope scope,
                                             String tableName, TableDefinition table, TimeToLive ttl,
                                             PointInTimeRecovery pitr, boolean kinesisManaged,
                                             boolean policyApplies, String resourcePolicy,
                                             ObjectNode streamPolicy, ArrayNode scaling) {
        ObjectNode snapshot = snapshotOf(r, scope, tableName, table, ttl, pitr, kinesisManaged, policyApplies,
                resourcePolicy, streamPolicy, scaling);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private static ObjectNode snapshotOf(StackResource r, Scope scope, String tableName, TableDefinition table,
                                         TimeToLive ttl, PointInTimeRecovery pitr, boolean kinesisManaged,
                                         boolean policyApplies, String resourcePolicy, ObjectNode streamPolicy,
                                         JsonNode scaling) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("accountId", scope.accountId());
        snapshot.put("region", scope.region());
        snapshot.put("tableName", tableName);
        snapshot.put("streamEnabled", table.isStreamEnabled());
        snapshot.put("streamViewType", table.getStreamViewType());
        snapshot.put("streamArn", table.getStreamArn());
        snapshot.put("ttlEnabled", ttl.enabled());
        snapshot.put("ttlAttributeName", ttl.attributeName());
        snapshot.put("pitrEnabled", pitr.enabled());
        if (pitr.recoveryPeriodInDays() != null) {
            snapshot.put("pitrRecoveryPeriodInDays", pitr.recoveryPeriodInDays());
        }
        if (policyApplies) {
            snapshot.put(RESOURCE_POLICY, resourcePolicy);
            snapshot.put(APPLIED_POLICY_ATTR, r.getAttributes().get(APPLIED_POLICY_ATTR));
        }
        if (streamPolicy != null) {
            snapshot.set(STREAM_POLICY_SNAPSHOT, streamPolicy);
        }
        if (!PAY_PER_REQUEST.equals(table.getBillingMode()) && table.getProvisionedThroughput() != null) {
            snapshot.set("tableCapacity", capacityNode(table.getProvisionedThroughput()));
            ObjectNode indexCapacities = snapshot.putObject("indexCapacities");
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                indexCapacities.set(gsi.getIndexName(), capacityNode(gsi.getProvisionedThroughput()));
            }
        }
        if (scaling != null) {
            snapshot.set("capacityScaling", scaling);
        }
        snapshot.put("deletionProtectionEnabled", table.isDeletionProtectionEnabled());
        if (GLOBAL_TABLE.equals(r.getResourceType())) {
            DynamoDbCfnReplicas.snapshot(table, snapshot);
            DynamoDbCfnReplicaMembership.snapshot(table, snapshot);
        }
        snapshot.set("shape", DynamoDbCfnTableShape.snapshot(table));
        snapshot.set("settings", DynamoDbCfnTableSettings.snapshot(table));
        snapshot.putObject("encryption").put("enabled", table.isSseEnabled()).put("type", table.getSseType())
                .put("key", table.getKmsMasterKeyArn());
        if (kinesisManaged) {
            ArrayNode destinations = snapshot.putArray("kinesisDestinations");
            for (KinesisDestinationSpec destination : activeKinesisDestinations(table)) {
                destinations.addObject()
                        .put("streamArn", destination.streamArn())
                        .put("precision", destination.precision());
            }
        }
        return snapshot;
    }

    private static ObjectNode capacityNode(ProvisionedThroughput throughput) {
        return MAPPER.createObjectNode()
                .put("read", throughput.getReadCapacityUnits())
                .put("write", throughput.getWriteCapacityUnits());
    }

    private static CapacityUnits capacityUnits(JsonNode node) {
        return new CapacityUnits(JsonNodes.asLong(node.path("read"), 0L), JsonNodes.asLong(node.path("write"), 0L));
    }

    /**
     * An in-place update that failed after its snapshot may already have changed the table, so the
     * engine keeps this attempt for {@link #rollbackUpdate} instead of putting the previous resource
     * back over it. A failure before the snapshot changed nothing and is left to the engine.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * The engine calls this for every resource once a stack update commits. A committed update is
     * never rolled back, so its snapshot is dropped here: left on the resource, a retried rollback
     * of a later update would put the table back to its state before this one.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, before -> {
            Scope scope = new Scope(CfnRollback.snapshotText(before, "accountId"),
                    CfnRollback.snapshotText(before, "region"));
            String tableName = CfnRollback.snapshotText(before, "tableName");
            TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
            boolean policyApplies = before.has(RESOURCE_POLICY);
            return snapshotOf(resource, scope, tableName, table, dynamoDb.tables().timeToLive(scope, tableName),
                    dynamoDb.tables().pointInTimeRecovery(scope, tableName), before.has("kinesisDestinations"),
                    policyApplies, policyApplies ? dynamoDb.tables().resourcePolicy(scope, tableName).orElse(null) : null,
                    before.has(STREAM_POLICY_SNAPSHOT) ? streamPolicySnapshot(resource, scope, table) : null,
                    before.has("capacityScaling")
                            ? capacityScaling.now(tableName, before.path("capacityScaling"), scope.region()) : null);
        });
    }

    /**
     * Puts back the tags, indexes, billing mode, encryption, capacity, deletion protection, stream
     * setting, TTL setting, recovery setting, resource policy, stream policy, Kinesis streaming
     * destinations, replica regions and disassociation protection an in-place
     * {@code AWS::DynamoDB::Table} or {@code AWS::DynamoDB::GlobalTable} update changed. All of them
     * go back or none is claimed: restoring one alone would report a rollback while the others stayed
     * changed. A disassociated table cannot become a replica again, so its rollback fails, as on AWS.
     * A snapshot without destinations or replica regions leaves them as they are. A replacing update is
     * undone by its recorded replacement. The snapshot is spent only once the restore succeeded: a restore that
     * throws leaves it in place for the next attempt.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the DynamoDB table update snapshot for "
                    + resource.getLogicalId(), e);
        }
        Scope scope = new Scope(JsonNodes.asText(snapshot.path("accountId")), JsonNodes.asText(snapshot.path("region")));
        String tableName = JsonNodes.asText(snapshot.path("tableName"));
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);

        MovedTags.restore(resource, this::tagCalls);
        if (CfnRollback.takeTagsAlone(snapshot)) {
            resource.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
            return true;
        }

        if (snapshot.has("shape")) {
            table = tableShape.moveTo(scope, tableName, table, DynamoDbCfnTableShape.fromSnapshot(snapshot.get("shape")),
                    index -> true);
            JsonNode encryption = snapshot.path("encryption");
            boolean enabled = encryption.path("enabled").asBoolean(false);
            String key = CfnRollback.snapshotText(encryption, "key");
            if (enabled != table.isSseEnabled() || enabled && !Objects.equals(key, table.getKmsMasterKeyArn())) {
                table = setEncryption(scope, tableName, table, enabled, CfnRollback.snapshotText(encryption, "type"), key);
            }
        }
        if (snapshot.has("tableCapacity")) {
            Map<String, ThroughputSpec> priorIndexes = new LinkedHashMap<>();
            snapshot.path("indexCapacities").properties().forEach(index -> priorIndexes.put(index.getKey(),
                    new ThroughputSpec(capacityUnits(index.getValue()), null)));
            table = reconcileThroughput(scope, tableName, table,
                    new ThroughputSpec(capacityUnits(snapshot.get("tableCapacity")), null), priorIndexes);
        }
        if (snapshot.has("settings") && dynamoDb.tables().keepsTableSettings()) {
            table = tableSettings.apply(scope, tableName, table,
                    DynamoDbCfnTableSettings.fromSnapshot(snapshot.get("settings")));
        }

        if (JsonNodes.asBoolean(snapshot.path("streamEnabled"), false)) {
            String priorStream = snapshot.path("streamArn").stringValue(null);
            table = dynamoDb.tables().restoreStream(scope, tableName, priorStream,
                    snapshot.path("streamViewType").stringValue(null));
            if (priorStream != null && !priorStream.equals(table.getStreamArn())) {
                LOG.warnv("The rollback of table {0} left it with stream {1}. A trigger that reads the earlier stream {2} "
                        + "gets no new records until it is replaced", tableName, table.getStreamArn(), priorStream);
            }
        } else if (table.isStreamEnabled()) {
            table = dynamoDb.tables().disableStream(scope, tableName);
        }

        DynamoDbCfnReplicas.Regions regions = DynamoDbCfnReplicas.fromSnapshot(snapshot);
        if (DynamoDbCfnReplicas.endsStrongConsistency(table, regions)) {
            replicas.reconcile(scope, tableName, regions);
        }
        TimeToLive priorTtl = new TimeToLive(JsonNodes.asBoolean(snapshot.path("ttlEnabled"), false),
                snapshot.path("ttlAttributeName").stringValue(null));
        TimeToLive currentTtl = dynamoDb.tables().timeToLive(scope, tableName);
        requireTimeToLiveChangeAllowed(currentTtl, priorTtl);
        reconcileTimeToLive(scope, tableName, currentTtl, priorTtl);
        if (snapshot.has("pitrEnabled")) {
            Integer priorPeriod = snapshot.hasNonNull("pitrRecoveryPeriodInDays")
                    ? snapshot.path("pitrRecoveryPeriodInDays").asInt() : null;
            reconcilePointInTimeRecovery(scope, tableName, dynamoDb.tables().pointInTimeRecovery(scope, tableName),
                    new PointInTimeRecovery(JsonNodes.asBoolean(snapshot.path("pitrEnabled"), false), priorPeriod));
        }

        if (snapshot.has(STREAM_POLICY_SNAPSHOT)) {
            restoreStreamPolicy(resource, scope, table, snapshot.get(STREAM_POLICY_SNAPSHOT));
        }

        if (snapshot.has(RESOURCE_POLICY)) {
            String priorPolicy = snapshot.path(RESOURCE_POLICY).stringValue(null);
            if (priorPolicy != null) {
                dynamoDb.tables().restoreResourcePolicy(scope, tableName, priorPolicy);
            } else {
                dynamoDb.tables().deleteResourcePolicy(scope, tableName);
            }
            recordAppliedPolicy(resource, snapshot.path(APPLIED_POLICY_ATTR).stringValue(null));
        }

        if (snapshot.has("kinesisDestinations")) {
            List<KinesisDestinationSpec> priorDestinations = new ArrayList<>();
            for (JsonNode destination : snapshot.path("kinesisDestinations")) {
                priorDestinations.add(new KinesisDestinationSpec(JsonNodes.asText(destination.path("streamArn")),
                        JsonNodes.asText(destination.path("precision"))));
            }
            table = reconcileKinesisDestinations(scope, tableName, table, priorDestinations, false);
        }

        if (snapshot.has("deletionProtectionEnabled")) {
            reconcileDeletionProtection(scope, tableName, table,
                    snapshot.path("deletionProtectionEnabled").asBoolean());
        }
        DynamoDbCfnReplicaMembership.requireUndoable(snapshot, tableName);
        if (regions != null) {
            replicas.reconcile(scope, tableName, regions);
            membership.restore(snapshot, scope, tableName);
        }
        if (snapshot.has("capacityScaling")) {
            capacityScaling.restore(tableName, snapshot.get("capacityScaling"), scope.region());
        }
        publishStreamArn(resource, table);
        resource.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void provisionReplica(StackResource r, JsonNode props, ProvisionContext ctx) {
        String tableName = ctx.resolveOptional(props, "TableName");
        String replicaRegion = ctx.resolveOptional(props, "Region");
        if (tableName == null || tableName.isBlank()) {
            throw new AwsException("ValidationError",
                    "Custom::DynamoDBReplica " + r.getLogicalId() + " is missing TableName", 400);
        }
        if (replicaRegion == null || replicaRegion.isBlank()) {
            throw new AwsException("ValidationError",
                    "Custom::DynamoDBReplica " + r.getLogicalId() + " is missing Region", 400);
        }
        String priorTableName = r.getAttributes().get(REPLICA_TABLE_NAME_ATTR);
        String priorRegion = r.getAttributes().get(REPLICA_REGION_ATTR);
        if (priorRegion == null || priorRegion.isBlank()) {
            priorRegion = replicaRegionFromPhysicalId(
                    r.getPhysicalId(), priorTableName != null ? priorTableName : tableName);
        }
        List<String> removeRegions = priorRegion != null
                && !priorRegion.isBlank()
                && !priorRegion.equals(replicaRegion)
                ? List.of(priorRegion)
                : List.of();
        // Validate and persist replacement as one operation so an old-replica removal failure
        // cannot leave the new replica applied while the resource still points at the old region.
        requireReplicaUpdates(tableName, List.of(replicaRegion), removeRegions, ctx.region());
        dynamoDb.tables().applyReplicaUpdates(
                new Scope(ctx.accountId(), ctx.region()), tableName, List.of(replicaRegion), removeRegions);
        createReplicationRole(tableName, List.of(replicaRegion));
        r.setPhysicalId(tableName + "-" + replicaRegion);
        r.getAttributes().put(REPLICA_TABLE_NAME_ATTR, tableName);
        r.getAttributes().put(REPLICA_REGION_ATTR, replicaRegion);
        r.getAttributes().put(REPLICA_SKIP_DELETION_ATTR,
                Boolean.toString(Boolean.TRUE.equals(
                        parseBooleanOrNull(ctx.resolveOptional(props, "SkipReplicaDeletion")))));
    }

    private void deleteReplica(StackResource r, String region) {
        Map<String, String> attributes = r.getAttributes() != null ? r.getAttributes() : Map.of();
        if (Boolean.parseBoolean(attributes.get(REPLICA_SKIP_DELETION_ATTR))) {
            LOG.debugv("Keeping replica for retained Custom::DynamoDBReplica {0}", r.getLogicalId());
            return;
        }
        String tableName = attributes.get(REPLICA_TABLE_NAME_ATTR);
        String replicaRegion = attributes.get(REPLICA_REGION_ATTR);
        if (replicaRegion == null || replicaRegion.isBlank()) {
            replicaRegion = replicaRegionFromPhysicalId(r.getPhysicalId(), tableName);
        }
        if (tableName == null || tableName.isBlank() || replicaRegion == null || replicaRegion.isBlank()) {
            return;
        }
        // Removing a replica the table no longer has is already a no-op in the service, so the one
        // "already gone" case is the table itself; anything else must reach the stack as DELETE_FAILED.
        String removedTableName = tableName;
        String removedRegion = replicaRegion;
        // Ambient stack account, as in delete(String, String, String).
        Scope scope = dynamoDb.scope(region);
        CfnDeletes.safeDelete("DynamoDB replica", removedTableName + "-" + removedRegion, () -> {
            // Fails for a table that is gone, for which there is no request to ask for.
            dynamoDb.tables().describeTable(scope, removedTableName);
            requireReplicaUpdates(removedTableName, List.of(), List.of(removedRegion), region);
            dynamoDb.tables().applyReplicaUpdates(scope, removedTableName, List.of(), List.of(removedRegion));
        }, "ResourceNotFoundException");
    }

    /**
     * Requires what the {@code UpdateTable} request that adds and removes these replicas needs. The provider function
     * of the custom resource makes it with its own role on AWS. Floci makes it in its place without calling the
     * function, so it is the stack that has to be allowed to.
     */
    private void requireReplicaUpdates(String tableName, List<String> add, List<String> remove, String region) {
        access.require("dynamodb:UpdateTable", replicaUpdates(tableName, add, remove, DynamoDbConsistencyChange.NONE),
                region);
    }

    /**
     * Requires what the {@code UpdateTable} requests need that give a global table the declared replicas and witness, an
     * added replica's actions in its own Region among it, and that give the table its protection from leaving the global
     * table or take it out.
     */
    private static void requireReplicaChanges(StackResource r, TableDefinition table,
                                              DynamoDbCfnReplicas.Regions declared,
                                              DynamoDbCfnReplicaMembership.Declared member, ProvisionContext ctx) {
        DynamoDbCfnReplicaMembership.require(r, table, !declared.replicas().isEmpty(), member, ctx);
        if (member.disassociates(table)) {
            return;
        }
        DynamoDbCfnReplicas.Changes changes = DynamoDbCfnReplicas.changes(table, declared);
        DynamoDbConsistencyChange consistency = DynamoDbCfnReplicas.consistency(table, declared);
        if (!changes.isEmpty() || !consistency.equals(DynamoDbConsistencyChange.NONE)) {
            ctx.requireUpdateCall(r, "dynamodb:UpdateTable",
                    replicaUpdates(table.getTableName(), changes.added(), changes.removed(), consistency));
        }
    }

    /**
     * Requires what giving the replicas of a global table their tags needs, which are those of each one's entry in
     * {@code Replicas}. The table {@code standing} in the stack's Region is asked for as its tags change; those a new
     * one is made with its CreateTable is asked for. A replica in another Region is asked for there as its entry
     * changes, since it has no table here that holds its tags, and with all of them when it is added.
     */
    private void requireReplicaTags(StackResource r, Scope scope, TableDefinition standing, String tableName,
                                    JsonNode props, ProvisionContext ctx) {
        Map<String, Map<String, String>> declared = replicaTags(props, ctx.engine());
        Map<String, Map<String, String>> before = ctx.isUpdate()
                ? replicaTags(ctx.priorProperties(), ctx.priorEngine()) : Map.of();
        declared.forEach((region, tags) -> {
            if (!region.equals(ctx.region())) {
                String replica = replicaArn(region, tableName, ctx);
                boolean added = standing == null || !standing.getReplicaRegions().contains(region);
                tagRequests(replica, added ? Map.of() : before.getOrDefault(region, Map.of()), tags)
                        .forEach((operation, body) -> ctx.requireUpdateCallIn(region, operation, body));
            }
        });
        if (standing != null && !ctx.leaves(TABLE, props, "Tags")) {
            String home = standing.getTableArn();
            Map<String, String> desired = parseCfnTags(props != null ? props.get("Tags") : null, ctx.engine());
            Map<String, String> current = MovedTags.touched(dynamoDb.tables().listTagsOfResource(scope, home),
                    MovedTags.owned(r, "Tags", ctx), desired);
            tagRequests(home, current, desired).forEach((operation, body) -> ctx.requireUpdateCall(r, operation, body));
            tagRequests(home, desired, current).forEach((operation, body) -> ctx.undoneBy(r, operation, body));
        }
    }

    /**
     * Has the rollback ask for the requests that give {@code table} its replicas and witness back, with what a replica
     * that returns gets in its Region, and that put the tags of its replicas back.
     */
    private void undoneByFormerReplicas(StackResource r, TableDefinition table, DynamoDbCfnReplicas.Regions declared,
                                        TimeToLive timeToLive, JsonNode props, ProvisionContext ctx) {
        String tableName = table.getTableName();
        DynamoDbCfnReplicas.Changes changes = DynamoDbCfnReplicas.changes(table, declared);
        DynamoDbConsistencyChange consistency = DynamoDbCfnReplicas.consistencyBack(table, declared);
        if (!changes.isEmpty() || !consistency.equals(DynamoDbConsistencyChange.NONE)) {
            ctx.undoneBy(r, "dynamodb:UpdateTable",
                    replicaUpdates(tableName, changes.removed(), changes.added(), consistency));
        }
        if (timeToLive.enabled()) {
            changes.removed().forEach(region -> ctx.undoneByIn(region, r, "dynamodb:UpdateTimeToLive",
                    MAPPER.createObjectNode().put("TableName", tableName)));
        }
        Map<String, Map<String, String>> given = replicaTags(props, ctx.engine());
        replicaTags(ctx.priorProperties(), ctx.priorEngine()).forEach((region, former) -> {
            if (table.getReplicaRegions().contains(region)) {
                tagRequests(replicaArn(region, tableName, ctx),
                        changes.removed().contains(region) ? Map.of() : given.getOrDefault(region, Map.of()), former)
                        .forEach((operation, body) -> ctx.undoneByIn(region, r, operation, body));
            }
        });
    }

    private static String replicaArn(String region, String tableName, ProvisionContext ctx) {
        return AwsArnUtils.Arn.of("dynamodb", region, ctx.accountId(), DynamoDbResourceType.TABLE.resource(tableName))
                .toString();
    }

    /**
     * Requires UpdateTimeToLive on the table in the Region of each replica that is added, which the table's setting is
     * applied to as well. A change of the setting is asked for in the Regions of the replicas the table has.
     */
    private static void requireAddedTimeToLive(TableDefinition standing, String tableName,
                                               DynamoDbCfnReplicas.Regions declared, ProvisionContext ctx) {
        List<String> added = standing == null ? declared.replicas()
                : DynamoDbCfnReplicas.changes(standing, declared).added();
        added.forEach(region -> ctx.requireUpdateCallIn(region, "dynamodb:UpdateTimeToLive",
                MAPPER.createObjectNode().put("TableName", tableName)));
    }

    /**
     * Requires what the capacities the template scales, or no longer does, change with Application Auto Scaling: "When
     * using provisioned billing mode, CloudFormation will create an auto scaling policy on each of your replicas", for
     * which AWS lists that service's actions among the type's permissions
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-dynamodb-globaltable.html).
     * A capacity that has what the template says needs nothing. A rollback deletes a table that is not {@code standing}
     * yet, and for another needs what putting its capacities back changes.
     */
    private void requireCapacityScaling(StackResource r, boolean standing, String tableName,
                                        DynamoDbCfnCapacityScaling.Declared scaled, ProvisionContext ctx) {
        capacityScaling.changes(tableName, scaled, ctx.region())
                .forEach(call -> ctx.requireUpdateCall(r, call.operation(), call.body()));
        if (standing) {
            capacityScaling.undoing(tableName, scaled, ctx.region())
                    .forEach(call -> ctx.undoneBy(r, call.operation(), call.body()));
        }
    }

    /** The tags each entry of {@code Replicas} gives, by its Region. */
    private Map<String, Map<String, String>> replicaTags(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, Map<String, String>> tags = new LinkedHashMap<>();
        JsonNode replicas = props == null ? null : engine.resolveNode(props.get(REPLICAS));
        if (replicas != null && replicas.isArray()) {
            for (JsonNode replica : replicas) {
                String region = engine.resolve(replica.path("Region"));
                if (region != null && !region.isBlank()) {
                    tags.put(region, parseCfnTags(replica.get("Tags"), engine));
                }
            }
        }
        return tags;
    }

    /** The requests, by operation, that give {@code arn} the tags {@code desired} in place of {@code current}. */
    private static Map<String, ObjectNode> tagRequests(String arn, Map<String, String> current,
                                                       Map<String, String> desired) {
        Map<String, ObjectNode> requests = new LinkedHashMap<>();
        ObjectNode given = MAPPER.createObjectNode().put("ResourceArn", arn);
        ArrayNode tags = given.putArray("Tags");
        desired.forEach((key, value) -> {
            if (!value.equals(current.get(key))) {
                tags.addObject().put("Key", key).put("Value", value);
            }
        });
        if (!tags.isEmpty()) {
            requests.put("dynamodb:TagResource", given);
        }
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            ObjectNode taken = MAPPER.createObjectNode().put("ResourceArn", arn);
            stale.forEach(taken.putArray("TagKeys")::add);
            requests.put("dynamodb:UntagResource", taken);
        }
        return requests;
    }

    private static ObjectNode replicaUpdates(String tableName, List<String> add, List<String> remove,
                                             DynamoDbConsistencyChange consistency) {
        ObjectNode request = MAPPER.createObjectNode().put("TableName", tableName);
        ArrayNode updates = request.putArray("ReplicaUpdates");
        remove.forEach(replica -> updates.addObject().putObject("Delete").put("RegionName", replica));
        add.forEach(replica -> updates.addObject().putObject("Create").put("RegionName", replica));
        if (consistency.mode() != null) {
            request.put("MultiRegionConsistency", consistency.mode());
        }
        if (consistency.witnessAdded() != null) {
            request.putArray("GlobalTableWitnessUpdates").addObject().putObject("Create")
                    .put("RegionName", consistency.witnessAdded());
        } else if (consistency.witnessRemoved() != null) {
            request.putArray("GlobalTableWitnessUpdates").addObject().putObject("Delete")
                    .put("RegionName", consistency.witnessRemoved());
        }
        return request;
    }

    private static String replicaRegionFromPhysicalId(String physicalId, String tableName) {
        if (physicalId == null || physicalId.isBlank()) {
            return null;
        }
        String prefix = tableName + "-";
        return tableName != null && !tableName.isBlank() && physicalId.startsWith(prefix)
                ? physicalId.substring(prefix.length())
                : physicalId;
    }

    private static Boolean parseBooleanOrNull(String value) {
        return (value == null || value.isBlank()) ? null : Boolean.valueOf(value);
    }

    private Map<String, String> parseCfnTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        tagsNode = engine.resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = engine.resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}
