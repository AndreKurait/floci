package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.CapacityUnits;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputChange;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputSpec;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.DynamoDbCreateCalls.onDemandCreate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The DynamoDB CFN provisioner in isolation: the exact {@code Fn::GetAtt} keys the registry
 * schema declares, the delete contract for each of its three types, the
 * {@code TimeToLiveSpecification} reconcile, and the snapshot a failed table update rolls back
 * from. The stream and replica
 * behaviour keeps its own coverage in {@code DynamoDbStreamSpecificationCfnProvisionerTest} and
 * {@code DynamoDbReplicaCfnProvisionerTest}, which reach this class through the fixture, and
 * {@code KinesisStreamSpecification} in {@code DynamoDbKinesisStreamSpecificationCfnProvisionerTest}.
 */
class DynamoDbCfnProvisionerTest {

    private static final String TABLE_NAME = "orders";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/" + TABLE_NAME;
    private static final String TABLE_ID = "2d4c5c3a-1b6e-4a1d-9f0a-7b1c2d3e4f50";
    private static final String STREAM_ARN = TABLE_ARN + "/stream/2026-01-01T00:00:00.000";
    private static final String TTL_PROPS = "{\"TableName\":\"orders\","
            + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
            + "{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}";

    private final DynamoDbService dynamoDb = mock(DynamoDbService.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final NativeDynamoDbBackend backend = new NativeDynamoDbBackend(null, null, null, dynamoDb, null, null, mapper);
    private final ApplicationAutoScalingService scaling = mock(ApplicationAutoScalingService.class);
    private final DynamoDbCfnProvisioner provisioner = new DynamoDbCfnProvisioner(
            new DynamoDbFacade(backend, backend, new RegionResolver("us-east-1", "000000000000")), call -> {
                throw new AssertionError("Unexpected DynamoDB wire operation: " + call.action());
            }, scaling, null, CfnResourceAccesses.unchecked(), mock(CreatedServiceLinkedRoles.class));

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : node.toString();
        });
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolvePropertyShape(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    /** The update path: the same engine plus the physical id the previous provision assigned. */
    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId);
    }

    /** The update path, with the properties the previous template declared. */
    private ProvisionContext updateCtx(String priorPhysicalId, String priorProperties) throws Exception {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId, event -> { }, props(priorProperties));
    }

    /** Each update that DynamoDB cannot make to a table, and those beside it that it can. */
    @Test
    void aChangeOfTheKeysIsPreviewedAsAReplacement() throws Exception {
        String partition = "{'AttributeName':'pk','KeyType':'HASH'}";
        String sort = "{'AttributeName':'sk','KeyType':'RANGE'}";
        assertEquals(Map.of("KeySchema", CfnReplacement.ALWAYS), preview("'pk','KeyType'", "'by','KeyType'"));
        assertEquals(Map.of("KeySchema", CfnReplacement.ALWAYS), preview("," + sort, ""));
        assertEquals(Map.of("AttributeDefinitions", CfnReplacement.ALWAYS),
                preview("'by','AttributeType':'S'", "'by','AttributeType':'N'"));
        assertEquals(Map.of("LocalSecondaryIndexes", CfnReplacement.ALWAYS), preview("'ALL'", "'KEYS_ONLY'"));

        assertEquals(Map.of(), preview(partition + "," + sort, sort + "," + partition), "the same keys");
        assertEquals(Map.of(), preview("{'AttributeName':'pk'},{'AttributeName':'by'}",
                "{'AttributeName':'by'},{'AttributeName':'pk'}"), "the same keys of an index");
        assertEquals(Map.of("LocalSecondaryIndexes", CfnReplacement.ALWAYS),
                preview("{'AttributeName':'pk'},{'AttributeName':'by'}", "{'AttributeName':'pk'},{'AttributeName':'on'}"));
        assertEquals(Map.of(), preview(",{'AttributeName':'on','AttributeType':'S'}", ""), "the attribute of an index");
        assertEquals(Map.of(), preview("{'AttributeName':'pk','AttributeType'",
                "{'AttributeName':'new','AttributeType':'S'},{'AttributeName':'pk','AttributeType'"), "one for a new index");
        assertEquals(Map.of(), preview("PAY_PER_REQUEST", "PROVISIONED"));
    }

    /** By the conditional create-only properties of the type's registry schema, which has no AttributeDefinitions. */
    @Test
    void aChangeOfAGlobalTablesKeysIsPreviewedAsAReplacement() throws Exception {
        String type = "AWS::DynamoDB::GlobalTable";
        assertEquals(Map.of("KeySchema", CfnReplacement.ALWAYS), preview(type, "'pk','KeyType'", "'by','KeyType'"));
        assertEquals(Map.of("LocalSecondaryIndexes", CfnReplacement.ALWAYS), preview(type, "'ALL'", "'KEYS_ONLY'"));
        assertEquals(Map.of(), preview(type, "'by','AttributeType':'S'", "'by','AttributeType':'N'"));
    }

    private Map<String, CfnReplacement> preview(String before, String after) throws Exception {
        return preview("AWS::DynamoDB::Table", before, after);
    }

    private Map<String, CfnReplacement> preview(String type, String before, String after) throws Exception {
        String table = """
                {'BillingMode':'PAY_PER_REQUEST','AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'S'},\
                {'AttributeName':'sk','AttributeType':'S'},{'AttributeName':'by','AttributeType':'S'},\
                {'AttributeName':'on','AttributeType':'S'}],
                 'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},{'AttributeName':'sk','KeyType':'RANGE'}],
                 'LocalSecondaryIndexes':[{'IndexName':'sorted','KeySchema':[{'AttributeName':'pk'},{'AttributeName':'by'}],
                   'Projection':{'ProjectionType':'ALL'}}]}""";
        assertTrue(table.contains(before), before);
        return provisioner.conditionalReplacements(type, props(table.replace('\'', '"')),
                props(table.replace(before, after).replace('\'', '"')));
    }

    private TableDefinition table(boolean streamed) {
        TableDefinition table = new TableDefinition();
        table.setTableName(TABLE_NAME);
        table.setTableArn(TABLE_ARN);
        table.setTableId(TABLE_ID);
        table.setBillingMode("PAY_PER_REQUEST");
        if (streamed) {
            table.setStreamEnabled(true);
            table.setStreamArn(STREAM_ARN);
            table.setStreamViewType("NEW_AND_OLD_IMAGES");
        }
        return table;
    }

    private TableDefinition keyedTable(boolean streamed) {
        TableDefinition table = table(streamed);
        table.setKeySchema(List.of(new KeySchemaElement("pk", "HASH")));
        table.setAttributeDefinitions(List.of(new AttributeDefinition("pk", "S")));
        return table;
    }

    @Test
    void ownsExactlyTheThreeDynamoDbTypes() {
        assertEquals(Set.of("AWS::DynamoDB::Table", "AWS::DynamoDB::GlobalTable", "Custom::DynamoDBReplica"),
                provisioner.resourceTypes());
    }

    @Test
    void deletingAGlobalTableEndsTheScalingOfItsCapacitiesAlone() {
        when(scaling.describeScalableTargets("dynamodb", List.of(), null, "us-east-1")).thenReturn(List.of(
                target("table/" + TABLE_NAME, "dynamodb:table:ReadCapacityUnits"),
                target("table/" + TABLE_NAME + "/index/byDate", "dynamodb:index:WriteCapacityUnits"),
                target("table/" + TABLE_NAME + "-other", "dynamodb:table:ReadCapacityUnits")));

        provisioner.delete("AWS::DynamoDB::Table", TABLE_NAME, "us-east-1");
        verify(scaling, never()).deregisterScalableTarget(any(), any(), any(), any());

        provisioner.delete("AWS::DynamoDB::GlobalTable", TABLE_NAME, "us-east-1");
        verify(scaling).deregisterScalableTarget("dynamodb", "table/" + TABLE_NAME,
                "dynamodb:table:ReadCapacityUnits", "us-east-1");
        verify(scaling).deregisterScalableTarget("dynamodb", "table/" + TABLE_NAME + "/index/byDate",
                "dynamodb:index:WriteCapacityUnits", "us-east-1");
        verify(scaling, times(2)).deregisterScalableTarget(any(), any(), any(), any());
    }

    private static ScalableTarget target(String resourceId, String dimension) {
        ScalableTarget target = new ScalableTarget();
        target.setResourceId(resourceId);
        target.setScalableDimension(dimension);
        return target;
    }

    /** The registry schema declares only Arn and StreamArn read-only on a plain table; TableId belongs to the global table. */
    @Test
    void tablePublishesOnlyArnWithoutAStream() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"), ctx());

        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals(Set.of("Arn"), r.getAttributes().keySet());
        assertEquals(TABLE_ARN, r.getAttributes().get("Arn"));
    }

    @Test
    void globalTableIsProvisionedAsATableAndPublishesTableId() throws Exception {
        when(dynamoDb.createTable(anyString(), anyList(), anyList(), any(), any(), anyList(), anyList(), anyString()))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\"}"), ctx());

        verify(dynamoDb).createTable(eq(TABLE_NAME), anyList(), anyList(), any(), any(), anyList(), anyList(),
                eq("us-east-1"));
        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals(Set.of("Arn", "TableId"), r.getAttributes().keySet());
        assertEquals(TABLE_ID, r.getAttributes().get("TableId"));
        // No Replicas declared and none tracked, so nothing to reconcile.
        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    @Test
    void globalTableCreateAddsDeclaredReplicaRegionsFilteringTheDeploymentRegion() throws Exception {
        when(dynamoDb.createTable(anyString(), anyList(), anyList(), any(), any(), anyList(), anyList(), anyString()))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"Replicas\":["
                + "{\"Region\":\"us-east-1\"},{\"Region\":\"us-west-2\"},{\"Region\":\"eu-west-1\"}]}"), ctx());

        // us-east-1 is the deployment region served by the table itself, so it is filtered out.
        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2", "eu-west-1"), List.of(), "us-east-1");
    }

    @Test
    void globalTableUpdateAddsNewReplicasAndRemovesDroppedOnes() throws Exception {
        when(dynamoDb.createTable(anyString(), anyList(), anyList(), any(), any(), anyList(), anyList(), anyString()))
                .thenReturn(table(false));
        TableDefinition existing = table(false);
        existing.setReplicaRegions(new ArrayList<>(List.of("us-west-2", "eu-west-1")));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(existing);
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"Replicas\":["
                + "{\"Region\":\"us-west-2\"},{\"Region\":\"ap-south-1\"}]}"), updateCtx(TABLE_NAME));

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("ap-south-1"), List.of("eu-west-1"), "us-east-1");
    }

    @Test
    void globalTableWithUnchangedReplicasSkipsTheReplicaUpdate() throws Exception {
        when(dynamoDb.createTable(anyString(), anyList(), anyList(), any(), any(), anyList(), anyList(), anyString()))
                .thenReturn(table(false));
        TableDefinition existing = table(false);
        existing.setReplicaRegions(new ArrayList<>(List.of("us-west-2")));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(existing);
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"Replicas\":[{\"Region\":\"us-west-2\"}]}"),
                updateCtx(TABLE_NAME));

        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    private static final String DENY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":\"*\",\"Action\":\"dynamodb:DeleteItem\",\"Resource\":\"*\"}]}";

    private static String globalProps(String localReplica, String otherReplica) {
        return "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\",\"Replicas\":["
                + "{\"Region\":\"us-east-1\"" + localReplica + "},{\"Region\":\"us-west-2\"" + otherReplica + "}]}";
    }

    private static String replicaPolicy(String document) {
        return ",\"ResourcePolicy\":{\"PolicyDocument\":" + document + "}";
    }

    private ProvisionContext ctxWithEvents(List<StackEvent> events, String priorPhysicalId) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(), create.stackName(),
                priorPhysicalId, events::add, null, null);
    }

    /** A global table's policy is each replica's: the one in the stack's Region is this table's, and is attached. */
    @Test
    void aGlobalTableAttachesThePolicyOfItsOwnRegionsReplica() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");

        provisioner.provision(r, props(globalProps(replicaPolicy(DENY), "")), ctx());

        verify(dynamoDb).putResourcePolicy(TABLE_NAME, DENY, "us-east-1");
        assertEquals(DENY, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR));
    }

    @Test
    void aGlobalTableUpdateThatRemovesItsReplicasPolicyDetachesIt() throws Exception {
        existingTable(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        when(dynamoDb.resourcePolicyOf(TABLE_NAME, "us-east-1")).thenReturn(Optional.of(DENY));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, DENY);

        provisioner.provision(r, props(globalProps("", "")),
                updateCtx(TABLE_NAME, globalProps(replicaPolicy(DENY), "")));

        verify(dynamoDb).deleteResourcePolicy(TABLE_NAME, null, "us-east-1");
        assertFalse(r.getAttributes().containsKey(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR));
    }

    @Test
    void aGlobalTableUpdateThatLeavesItsReplicasPolicyAsItWasDoesNotWriteIt() throws Exception {
        existingTable(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, DENY);

        provisioner.provision(r, props(globalProps(replicaPolicy(DENY), "")),
                updateCtx(TABLE_NAME, globalProps(replicaPolicy(DENY), "")));

        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        verify(dynamoDb, never()).deleteResourcePolicy(anyString(), any(), anyString());
    }

    /** Another Region's replica has no table here, so its policy is not attached, and a stack event says so. */
    @Test
    void anotherRegionsReplicaPolicyIsReportedAsNotAttached() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        List<StackEvent> events = new ArrayList<>();

        provisioner.provision(r, props(globalProps("", replicaPolicy(DENY)
                + ",\"ReplicaStreamSpecification\":{\"ResourcePolicy\":{\"PolicyDocument\":" + DENY + "}}")),
                ctxWithEvents(events, null));

        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        assertEquals(List.of("the ResourcePolicy of the replica in us-west-2, the stream ResourcePolicy of the replica"
                + " in us-west-2 not attached: Floci keeps a replica in another Region in this table's replica list,"
                + " with no table of its own"),
                events.stream().map(StackEvent::getResourceStatusReason).toList());
    }

    private static final String STREAM_DENY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":\"*\",\"Action\":\"dynamodb:GetRecords\",\"Resource\":\"*\"}]}";
    private static final String STREAM_DENY_ITERATOR = STREAM_DENY.replace("GetRecords", "GetShardIterator");
    /** The stream a table switched off and on again starts, with a label of its own. */
    private static final String NEXT_STREAM_ARN = TABLE_ARN + "/stream/2026-02-01T00:00:00.000";

    private static String streamedProps(String streamPolicy) {
        return "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\",\"StreamSpecification\":{"
                + "\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"" + streamPolicy + "}}";
    }

    private static StackResource withAppliedStreamPolicy(StackResource r, String policy, String streamArn) {
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR, policy);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR, streamArn);
        return r;
    }

    private TableDefinition streamedAs(String streamArn) {
        TableDefinition table = table(true);
        table.setStreamArn(streamArn);
        return table;
    }

    /** A stream's policy is attached to the stream the table has, and recorded with that stream's ARN. */
    @Test
    void aTablesStreamPolicyIsAttachedToItsStream() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        List<StackEvent> events = new ArrayList<>();

        provisioner.provision(r, props(streamedProps(replicaPolicy(STREAM_DENY))), ctxWithEvents(events, null));

        verify(dynamoDb).putStreamResourcePolicy(STREAM_ARN, STREAM_DENY, "us-east-1");
        assertEquals(STREAM_DENY, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR));
        assertEquals(STREAM_ARN, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR));
        assertEquals(List.of(), events);
    }

    @Test
    void anUpdateThatRemovesTheStreamPolicyDetachesIt() throws Exception {
        existingTable(table(true));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        when(dynamoDb.streamResourcePolicyOf(STREAM_ARN, "us-east-1")).thenReturn(Optional.of(STREAM_DENY));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);

        provisioner.provision(r, props(streamedProps("")),
                updateCtx(TABLE_NAME, streamedProps(replicaPolicy(STREAM_DENY))));

        verify(dynamoDb).deleteStreamResourcePolicy(STREAM_ARN, "us-east-1");
        verify(dynamoDb, never()).putStreamResourcePolicy(anyString(), anyString(), anyString());
        assertFalse(r.getAttributes().containsKey(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR));
        assertFalse(r.getAttributes().containsKey(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR));
    }

    /** A policy changed outside the stack survives an update that leaves the stream's declared document as it was. */
    @Test
    void anUpdateThatLeavesTheStreamPolicyAsItWasDoesNotWriteIt() throws Exception {
        existingTable(table(true));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);

        provisioner.provision(r, props(streamedProps(replicaPolicy(STREAM_DENY))),
                updateCtx(TABLE_NAME, streamedProps(replicaPolicy(STREAM_DENY))));

        verify(dynamoDb, never()).putStreamResourcePolicy(anyString(), anyString(), anyString());
        verify(dynamoDb, never()).deleteStreamResourcePolicy(anyString(), anyString());
    }

    /** One that a skipped rollback left is in neither template, and nobody asks for the right to take it off. */
    @Test
    void anUpdateThatLeavesTheStreamLeavesItThePolicyOfASkippedRollback() throws Exception {
        existingTable(table(true));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);

        provisioner.provision(r, props(streamedProps("")), updateCtx(TABLE_NAME, streamedProps("")));

        verify(dynamoDb, never()).deleteStreamResourcePolicy(anyString(), anyString());
        assertEquals(STREAM_DENY, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR));
    }

    /** A stack whose template declared a stream policy before Floci attached one gets it on its next update. */
    @Test
    void aStreamPolicyDeclaredBeforeItWasAttachedIsAttachedOnTheNextUpdate() throws Exception {
        existingTable(table(true));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props(streamedProps(replicaPolicy(STREAM_DENY))),
                updateCtx(TABLE_NAME, streamedProps(replicaPolicy(STREAM_DENY))));

        verify(dynamoDb).putStreamResourcePolicy(STREAM_ARN, STREAM_DENY, "us-east-1");
    }

    /** A stream started again is a new stream without a policy, so the declared one is attached to it. */
    @Test
    void aStreamStartedAgainGetsTheDeclaredPolicy() throws Exception {
        existingTable(table(false));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1"))
                .thenReturn(streamedAs(NEXT_STREAM_ARN));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);

        provisioner.provision(r, props(streamedProps(replicaPolicy(STREAM_DENY))),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"));

        verify(dynamoDb).putStreamResourcePolicy(NEXT_STREAM_ARN, STREAM_DENY, "us-east-1");
        assertEquals(NEXT_STREAM_ARN, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR));
    }

    /** Removing StreamSpecification switches the stream off; as on AWS, the stream keeps its policy. */
    @Test
    void removingTheStreamSpecificationLeavesTheStreamItsPolicy() throws Exception {
        existingTable(table(true));
        when(dynamoDb.disableStream(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"),
                updateCtx(TABLE_NAME, streamedProps(replicaPolicy(STREAM_DENY))));

        verify(dynamoDb).disableStream(TABLE_NAME, "us-east-1");
        verify(dynamoDb, never()).deleteStreamResourcePolicy(anyString(), anyString());
        verify(dynamoDb, never()).putStreamResourcePolicy(anyString(), anyString(), anyString());
    }

    @Test
    void aRolledBackUpdatePutsTheStreamsPreviousPolicyBack() throws Exception {
        existingTable(table(true));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        when(dynamoDb.streamResourcePolicyOf(STREAM_ARN, "us-east-1")).thenReturn(Optional.of(STREAM_DENY));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);
        provisioner.provision(r, props(streamedProps(replicaPolicy(STREAM_DENY_ITERATOR))),
                updateCtx(TABLE_NAME, streamedProps(replicaPolicy(STREAM_DENY))));
        verify(dynamoDb).putStreamResourcePolicy(STREAM_ARN, STREAM_DENY_ITERATOR, "us-east-1");
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dynamoDb).restoreStreamResourcePolicy(STREAM_ARN, STREAM_DENY, "us-east-1");
        assertEquals(STREAM_DENY, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR));
        assertEquals(STREAM_ARN, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR));
    }

    /** An update that switched the stream off is undone by a new stream, which gets the policy the stack had attached. */
    @Test
    void aRolledBackUpdateThatSwitchedTheStreamOffAttachesThePolicyToTheStreamStartedAgain() throws Exception {
        existingTable(table(true));
        when(dynamoDb.disableStream(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        when(dynamoDb.streamResourcePolicyOf(STREAM_ARN, "us-east-1")).thenReturn(Optional.of(STREAM_DENY));
        StackResource r = withAppliedStreamPolicy(resource("AWS::DynamoDB::Table", "Orders"), STREAM_DENY, STREAM_ARN);
        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"),
                updateCtx(TABLE_NAME, streamedProps(replicaPolicy(STREAM_DENY))));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1"))
                .thenReturn(streamedAs(NEXT_STREAM_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dynamoDb).restoreStreamResourcePolicy(NEXT_STREAM_ARN, STREAM_DENY, "us-east-1");
        verify(dynamoDb, never()).deleteStreamResourcePolicy(anyString(), anyString());
        assertEquals(NEXT_STREAM_ARN, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR));
    }

    /** A global table's stream policy is its own Region's replica's ReplicaStreamSpecification's. */
    @Test
    void aGlobalTableAttachesItsOwnReplicasStreamPolicyToItsStream() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        List<StackEvent> events = new ArrayList<>();

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"StreamSpecification\":{\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"},\"Replicas\":["
                + "{\"Region\":\"us-east-1\",\"ReplicaStreamSpecification\":{" + replicaPolicy(STREAM_DENY).substring(1)
                + "}},{\"Region\":\"us-west-2\"}]}"), ctxWithEvents(events, null));

        verify(dynamoDb).putStreamResourcePolicy(STREAM_ARN, STREAM_DENY, "us-east-1");
        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        assertEquals(List.of(), events);
    }

    @Test
    void aStreamPolicyOfATableWithoutAStreamIsReportedAsNotAttached() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        List<StackEvent> events = new ArrayList<>();

        provisioner.provision(r, props(globalProps(",\"ReplicaStreamSpecification\":{"
                + replicaPolicy(STREAM_DENY).substring(1) + "}", "")), ctxWithEvents(events, null));

        verify(dynamoDb, never()).putStreamResourcePolicy(anyString(), anyString(), anyString());
        assertEquals(List.of("the stream ResourcePolicy not attached: the table has no stream"),
                events.stream().map(StackEvent::getResourceStatusReason).toList());
    }

    @Test
    void streamedTablePublishesStreamArn() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"StreamSpecification\":"
                + "{\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"}}"), ctx());

        assertEquals(Set.of("Arn", "StreamArn"), r.getAttributes().keySet());
        assertEquals(STREAM_ARN, r.getAttributes().get("StreamArn"));
    }

    @Test
    void tableDeleteTreatsResourceNotFoundAsAlreadyGone() {
        doThrow(new AwsException("ResourceNotFoundException", "Requested resource not found", 400))
                .when(dynamoDb).deleteTable("missing", "us-east-1");

        provisioner.delete("AWS::DynamoDB::Table", "missing", "us-east-1");

        verify(dynamoDb).deleteTable("missing", "us-east-1");
    }

    @Test
    void tableDeletePropagatesAnyOtherError() {
        doThrow(new AwsException("InternalServerError", "boom", 500))
                .when(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::DynamoDB::Table", TABLE_NAME, "us-east-1"));

        assertEquals("InternalServerError", e.getErrorCode());
    }

    @Test
    void globalTableDeleteRemovesTheTable() {
        provisioner.delete("AWS::DynamoDB::GlobalTable", TABLE_NAME, "us-east-1");

        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
    }

    @Test
    void replicaDeleteWithCreateTimeAttributesRemovesTheReplicaRegion() {
        StackResource r = resource("Custom::DynamoDBReplica", "Replica");
        r.setPhysicalId("orders-us-west-2");
        r.getAttributes().put("TableName", TABLE_NAME);
        r.getAttributes().put("__FlociDynamoDbReplicaRegion", "us-west-2");
        r.getAttributes().put("__FlociDynamoDbReplicaSkipDeletion", "false");

        provisioner.delete(r, "us-east-1");

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");
    }

    @Test
    void replicaDeleteWithoutAttributesFallsBackToTheCdkPhysicalId() {
        StackResource r = resource("Custom::DynamoDBReplica", "Replica");
        r.setPhysicalId("orders-us-west-2");
        r.getAttributes().put("TableName", TABLE_NAME);

        provisioner.delete(r, "us-east-1");

        verify(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");
    }

    /** Only a table that is already gone is "already deleted"; any other failure must reach the stack as DELETE_FAILED. */
    @Test
    void replicaDeletePropagatesAnythingButANotFoundTable() {
        StackResource r = resource("Custom::DynamoDBReplica", "Replica");
        r.setPhysicalId("orders-us-west-2");
        r.getAttributes().put("TableName", TABLE_NAME);
        r.getAttributes().put("__FlociDynamoDbReplicaRegion", "us-west-2");
        doThrow(new AwsException("ValidationException", "Replica RegionName must not be empty", 400))
                .when(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));
        assertEquals("ValidationException", e.getErrorCode());

        doThrow(new AwsException("ResourceNotFoundException", "Requested resource not found", 400))
                .when(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of(), List.of("us-west-2"), "us-east-1");

        provisioner.delete(r, "us-east-1");
    }

    @Test
    void replicaDeleteByIdAloneLeavesTheReplicaInPlace() {
        provisioner.delete("Custom::DynamoDBReplica", "orders-us-west-2", "us-east-1");

        verifyNoInteractions(dynamoDb);
    }

    @Test
    void tableDeleteThroughTheResourceOverloadUsesTheIdPath() {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.delete(r, "us-east-1");

        verify(dynamoDb).deleteTable(TABLE_NAME, "us-east-1");
        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    @Test
    void unsupportedTypeIsRejectedOnProvisionAndDelete() throws Exception {
        StackResource r = resource("AWS::SQS::Queue", "Queue");
        JsonNode props = props("{}");
        ProvisionContext ctx = ctx();

        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, props, ctx));
        assertThrows(IllegalStateException.class, () -> provisioner.delete("AWS::SQS::Queue", "q", "us-east-1"));
        verifyNoInteractions(dynamoDb);
    }

    /**
     * A table without an explicit TableName keeps the name generated on create: regenerating one
     * on every UpdateStack created a second table and re-pointed Ref at it.
     */
    @Test
    void updateWithoutExplicitNameReusesTheGeneratedName() throws Exception {
        String priorName = "my-stack-Orders-0123456789ab";
        TableDefinition existing = table(false);
        existing.setTableName(priorName);
        when(onDemandCreate(dynamoDb, priorName, "us-east-1"))
                .thenThrow(new AwsException("ResourceInUseException", "Table already exists", 400));
        when(dynamoDb.describeTable(priorName, "us-east-1")).thenReturn(existing);
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(priorName);

        provisioner.provision(r, props("{\"BillingMode\":\"PAY_PER_REQUEST\"}"), updateCtx(priorName));

        assertEquals(priorName, r.getPhysicalId());
        onDemandCreate(verify(dynamoDb, never()), priorName, "us-east-1");
        verify(dynamoDb, atLeastOnce()).describeTable(priorName, "us-east-1");
    }

    @Test
    void tagsAreAppliedAndStaleOnesRemoved() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("old", "1", "env", "dev"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                ctx());

        verify(dynamoDb).untagResource(TABLE_ARN, List.of("old"), "us-east-1");
        verify(dynamoDb).tagResource(TABLE_ARN, Map.of("env", "prod"), "us-east-1");
    }

    private TableDefinition withTimeToLive(TableDefinition table, String attributeName) {
        table.setTtlEnabled(true);
        table.setTtlAttributeName(attributeName);
        return table;
    }

    /** The update path: the table already exists and reports {@code current}. */
    private void existingTable(TableDefinition current) {
        when(onDemandCreate(dynamoDb))
                .thenThrow(new AwsException("ResourceInUseException", "Table already exists", 400));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(current);
    }

    @Test
    void createWithTimeToLiveEnablesItOnce() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}"), ctx());

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
    }

    @Test
    void enabledGivenAsAStringIsResolvedThroughTheEngine() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        ProvisionContext ctx = ctx();
        when(ctx.engine().resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node != null && node.has("Ref")) {
                return "true";
            }
            return node == null ? null : node.asString();
        });
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":{\"Ref\":\"TtlOn\"}}}"), ctx);

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
    }

    @Test
    void updateWithTheSameTimeToLiveMakesNoTimeToLiveCall() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}"), updateCtx(TABLE_NAME));

        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
    }

    @Test
    void updateWithEnabledFalseDisablesTheCurrentAttribute() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":{\"Enabled\":false}}"),
                updateCtx(TABLE_NAME));

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
    }

    @Test
    void updateThatRemovesTheTimeToLiveBlockDisablesIt() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\"}"), updateCtx(TABLE_NAME, TTL_PROPS));

        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
    }

    private static final String PITR_PROPS = "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
            + "\"PointInTimeRecoverySpecification\":{\"PointInTimeRecoveryEnabled\":true,\"RecoveryPeriodInDays\":14}}";

    private static TableDefinition withPointInTimeRecovery(TableDefinition table, int days) {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryRecoveryPeriodInDays(days);
        return table;
    }

    @Test
    void createWithPointInTimeRecoveryTurnsItOnWithItsPeriod() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props(PITR_PROPS), ctx());

        verify(dynamoDb).updateContinuousBackups(TABLE_NAME, true, 14, "us-east-1");
    }

    @Test
    void anUpdateThatMatchesPointInTimeRecoveryMakesNoCall() throws Exception {
        existingTable(withPointInTimeRecovery(table(false), 14));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props(PITR_PROPS), updateCtx(TABLE_NAME));

        verify(dynamoDb, never()).updateContinuousBackups(anyString(), anyBoolean(), any(), anyString());
    }

    @Test
    void anUpdateThatDropsTheRecoveryPeriodGoesBackToTheDefaultPeriod() throws Exception {
        existingTable(withPointInTimeRecovery(table(false), 14));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props(PITR_PROPS.replace(",\"RecoveryPeriodInDays\":14", "")),
                updateCtx(TABLE_NAME, PITR_PROPS));

        verify(dynamoDb).updateContinuousBackups(TABLE_NAME, true, 35, "us-east-1");
    }

    @Test
    void anUpdateThatRemovesThePointInTimeRecoveryBlockTurnsItOff() throws Exception {
        existingTable(withPointInTimeRecovery(table(false), 14));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"),
                updateCtx(TABLE_NAME, PITR_PROPS));

        verify(dynamoDb).updateContinuousBackups(TABLE_NAME, false, null, "us-east-1");
    }

    /** As measured on AWS: TTL enabled outside a stack that never declared it survives a tag-only update. */
    @Test
    void updateOfAStackThatNeverDeclaredTimeToLiveLeavesItAlone() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"));

        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
    }

    private static final String POLICY_PROPS = "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
            + "\"ResourcePolicy\":{\"PolicyDocument\":{\"Version\":\"2012-10-17\"}}}";

    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\"}";

    @Test
    void createWithAResourcePolicyAttachesItsDocument() throws Exception {
        when(onDemandCreate(dynamoDb)).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props(POLICY_PROPS), ctx());

        verify(dynamoDb).putResourcePolicy(TABLE_NAME, "{\"Version\":\"2012-10-17\"}", "us-east-1");
    }

    @Test
    void updateThatRemovesTheResourcePolicyBlockDetachesIt() throws Exception {
        existingTable(table(false));
        when(dynamoDb.resourcePolicyOf(TABLE_NAME, "us-east-1")).thenReturn(Optional.of("{}"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"),
                updateCtx(TABLE_NAME, POLICY_PROPS));

        verify(dynamoDb).deleteResourcePolicy(TABLE_NAME, null, "us-east-1");
    }

    @Test
    void updateOfAStackThatNeverDeclaredAResourcePolicyLeavesItAlone() throws Exception {
        existingTable(table(false));
        when(dynamoDb.resourcePolicyOf(TABLE_NAME, "us-east-1")).thenReturn(Optional.of("{}"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                updateCtx(TABLE_NAME, "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\"}"));

        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        verify(dynamoDb, never()).deleteResourcePolicy(anyString(), any(), anyString());
    }

    @Test
    void updateThatLeavesTheResourcePolicyBlockAsItWasDoesNotWriteIt() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, DOCUMENT);

        provisioner.provision(r, props(POLICY_PROPS), updateCtx(TABLE_NAME, POLICY_PROPS));

        verify(dynamoDb, never()).putResourcePolicy(anyString(), anyString(), anyString());
        verify(dynamoDb, never()).deleteResourcePolicy(anyString(), any(), anyString());
    }

    /** The policy may be from an earlier version, and one that is refused today. */
    @Test
    void aRolledBackUpdatePutsTheTablesPreviousPolicyBackUnchecked() throws Exception {
        String earlier = "{\"Statement\":[{\"Effect\":\"Allow\",\"NotPrincipal\":\"*\"}]}";
        existingTable(table(false));
        when(dynamoDb.resourcePolicyOf(TABLE_NAME, "us-east-1")).thenReturn(Optional.of(earlier));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, earlier);
        provisioner.provision(r, props(POLICY_PROPS), updateCtx(TABLE_NAME, POLICY_PROPS));
        verify(dynamoDb).putResourcePolicy(TABLE_NAME, DOCUMENT, "us-east-1");

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dynamoDb).restoreResourcePolicy(TABLE_NAME, earlier, "us-east-1");
        assertEquals(earlier, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR));
    }

    /** A document whose template text is unchanged still changes when a reference in it resolves to a new value. */
    @Test
    void updateWhoseUnchangedBlockResolvesToANewDocumentWritesIt() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR, "{\"Version\":\"old-role\"}");

        provisioner.provision(r, props(POLICY_PROPS), updateCtx(TABLE_NAME, POLICY_PROPS));

        verify(dynamoDb).putResourcePolicy(TABLE_NAME, DOCUMENT, "us-east-1");
        assertEquals(DOCUMENT, r.getAttributes().get(DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR));
    }

    @Test
    void aResourcePolicyWithAnUnresolvedReferenceFailsBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"ResourcePolicy\":{\"PolicyDocument\":{\"Version\":\"2012-10-17\"}}}");
        ProvisionContext ctx = ctx();
        when(ctx.engine().resolveJsonAttributeStrict(any())).thenThrow(
                new AwsException("ValidationError", "Policy document contains unresolved CloudFormation intrinsics", 400));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("ValidationError", e.getErrorCode());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void aResourcePolicyWithoutADocumentFailsModelValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"ResourcePolicy\":{}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/ResourcePolicy: required key [PolicyDocument] not found)",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void timeToLiveWithoutEnabledFailsModelValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":{\"AttributeName\":\"exp\"}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/TimeToLiveSpecification: required key [Enabled] not found)",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void timeToLiveWithANonBooleanEnabledFailsModelValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":"
                + "{\"AttributeName\":\"exp\",\"Enabled\":\"tru\"}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/TimeToLiveSpecification/Enabled: expected type: Boolean,"
                + " found: String)", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void aBooleanTimeToLiveFailsTemplateValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":false}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("Property [TimeToLiveSpecification] expected type: JSONObject, found: String", e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void aListTimeToLiveFailsTemplateValidationBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":[]}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("Property [TimeToLiveSpecification] expected type: JSONObject, found: JSONArray",
                e.getMessage());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void anUpdateWithANonObjectTimeToLiveLeavesTheDeclaredOneEnabled() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":\"off\"}");
        ProvisionContext ctx = updateCtx(TABLE_NAME, TTL_PROPS);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
    }

    /** CloudFormation renames a TTL attribute by disabling it in one update and enabling the new one in a later one. */
    @Test
    void updateThatRenamesAnEnabledTimeToLiveAttributeFailsBeforeChangingAnything() throws Exception {
        existingTable(withTimeToLive(table(false), "expiresAt"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        // Left by an earlier successful update; it must not make the engine skip its own restore.
        r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, "{}");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}],"
                + "\"TimeToLiveSpecification\":{\"AttributeName\":\"deleteAfter\",\"Enabled\":true}}");
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Invalid request provided: Cannot change time-to-live attribute name. To update this property,"
                + " you must first disable TTL then enable TTL with the new attribute name.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
        verify(dynamoDb, never()).updateTimeToLive(anyString(), any(), anyBoolean(), anyString());
        verify(dynamoDb, never()).tagResource(anyString(), any(), anyString());
        assertFalse(provisioner.retainsFailedUpdateState(r));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    /**
     * The table's own update fails after it changed the tags and the stream. The engine must keep
     * this attempt, snapshot included, and hand it to rollbackUpdate rather than put the previous
     * resource back and report a rollback that never happened.
     */
    @Test
    void inPlaceUpdateThatFailsAfterItsSnapshotIsRetainedAndRolledBack() throws Exception {
        existingTable(table(true));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "dev"));
        when(dynamoDb.disableStream(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        doThrow(new AwsException("InternalServerError", "boom", 500))
                .when(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put("Arn", TABLE_ARN);
        r.getAttributes().put("StreamArn", STREAM_ARN);
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}],"
                + "\"TimeToLiveSpecification\":{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}");
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals(TABLE_ARN, r.getAttributes().get("Arn"));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());

        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "prod"));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dynamoDb).tagResource(TABLE_ARN, Map.of("env", "dev"), "us-east-1");
        verify(dynamoDb).restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb, never()).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    private void createdTableWhoseTimeToLiveCallFails() {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        doThrow(new AwsException("LimitExceededException", "boom", 400))
                .when(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
    }

    @Test
    void createThatFailsAfterCreatingTheTableDeletesIt() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        verify(dynamoDb).deleteCreated(any(), eq("us-east-1"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /** The backend here has no table service, so turning protection on would fail with another error. */
    @Test
    void createThatFailsDeletesTheTableBeforeItIsProtected() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props(TTL_PROPS.replaceFirst("\\{", "{\"DeletionProtectionEnabled\":true,"));
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        verify(dynamoDb).deleteCreated(any(), eq("us-east-1"));
    }

    @Test
    void replacingUpdateThatFailsDeletesTheNewTableAndLeavesTheOldOne() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId("orders-v1");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx("orders-v1");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        verify(dynamoDb).deleteCreated(any(), eq("us-east-1"));
        verify(dynamoDb, never()).deleteTable("orders-v1", "us-east-1");
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /** The create of an imported table and of one with vector indexes is waited for, and the wait looks by name. */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void aTableThatIsWaitedForIsTheOneThatItsCreateMade(boolean imported, boolean replaced) throws Exception {
        TableDefinition found = keyedTable(false);
        found.setTableId(replaced ? "another" : "made");
        found.setTableStatus(replaced ? "ACTIVE" : "CREATING");
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenAnswer(call -> {
            if (!replaced) {
                Thread.currentThread().interrupt();
            }
            return found;
        });
        when(dynamoDb.hasGone(any(), eq("us-east-1"))).thenAnswer(call ->
                !found.getTableId().equals(call.<TableDefinition>getArgument(0).getTableId()));
        DynamoDbOperations operations = call -> new Reply(200, props(switch (call.action()) {
            case "CreateTable" -> "{\"TableDescription\": {\"TableId\": \"made\"}}";
            case "ImportTable" -> "{\"ImportTableDescription\": {\"ImportArn\": \"import\", \"TableId\": \"made\"}}";
            default -> "{\"ImportTableDescription\": {\"ImportStatus\": \"%s\"}}"
                    .formatted(replaced ? "COMPLETED" : "FAILED");
        }), Map.of());
        DynamoDbCfnProvisioner provisioner = new DynamoDbCfnProvisioner(
                new DynamoDbFacade(backend, backend, new RegionResolver("us-east-1", "000000000000")), operations,
                scaling, new DynamoDbCfnTableImport(operations, CfnResourceAccesses.unchecked(),
                        mock(CfnOperationCaller.class)), CfnResourceAccesses.unchecked(),
                mock(CreatedServiceLinkedRoles.class));
        JsonNode props = props("""
                {"TableName": "orders", "BillingMode": "PAY_PER_REQUEST",
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}], %s}
                """.formatted(imported ? """
                "ImportSourceSpecification": {"InputFormat": "CSV", "S3BucketSource": {"S3Bucket": "items"}}"""
                : """
                "VectorIndexes": [{"IndexName": "near", "VectorAttribute": {"AttributeName": "embedding"},
                  "Dimensions": 3, "DistanceFunction": "COSINE", "Projection": {"ProjectionType": "KEYS_ONLY"}}]"""));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        Thread.interrupted();
        assertEquals(replaced ? "NotFound" : imported ? "GeneralServiceException" : "NotStabilized", e.getErrorCode());
        verify(dynamoDb).deleteCreated(argThat(made -> "made".equals(made.getTableId())), eq("us-east-1"));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /** The table an in-place update changes is never deleted by its failure. */
    @Test
    void failureOnATableThisAttemptDidNotCreateDeletesNothing() throws Exception {
        existingTable(table(false));
        doThrow(new AwsException("LimitExceededException", "boom", 400))
                .when(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", true, "us-east-1");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx(TABLE_NAME);
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    // Catches: a create or a rename that goes on with the table CreateTable refused to make again.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aTableSomebodyElseMadeIsNotTakenOver(boolean renamed) throws Exception {
        existingTable(table(false));
        ProvisionContext ctx = renamed ? updateCtx("orders-v1") : ctx();
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(ctx.priorPhysicalId());
        JsonNode props = props(TTL_PROPS);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("Resource of type 'AWS::DynamoDB::Table' with identifier 'orders' already exists.",
                refused.getMessage());
        assertEquals(ctx.priorPhysicalId(), r.getPhysicalId());
        verify(dynamoDb, never()).updateTimeToLive(anyString(), anyString(), anyBoolean(), anyString());
        verify(dynamoDb, never()).tagResource(anyString(), anyMap(), anyString());
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    /** A cleanup that fails leaves the table to the engine's create rollback, which retries the delete. */
    @Test
    void createWhoseCleanupFailsLeavesTheTableOwnedForTheStackRollback() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        doThrow(new AwsException("InternalServerError", "delete failed", 500))
                .when(dynamoDb).deleteCreated(any(), eq("us-east-1"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        assertEquals(TABLE_NAME, r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /**
     * The engine puts the previous resource back after a failed update and never learns the new
     * table, so one that stays is named by what the next cleanup deletes.
     */
    @Test
    void aReplacementThatCannotBeDeletedEitherIsLeftToTheCleanup() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        doThrow(new AwsException("InternalServerError", "delete failed", 500))
                .when(dynamoDb).deleteCreated(any(), eq("us-east-1"));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId("orders-v1");
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx("orders-v1");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("LimitExceededException", e.getErrorCode());
        assertEquals(1, e.getSuppressed().length);
        ProvisionContexts.assertLeftToTheCleanup(r, TABLE_NAME);
    }

    /**
     * The update target was deleted outside the stack, so this attempt created it again. That table
     * is this attempt's to delete, and there is no prior state to snapshot for a rollback.
     */
    @Test
    void updateThatRecreatesAMissingTableAndFailsDeletesItAndKeepsNoSnapshot() throws Exception {
        createdTableWhoseTimeToLiveCallFails();
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1"))
                .thenThrow(new AwsException("ResourceNotFoundException", "gone", 400)).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        JsonNode props = props(TTL_PROPS);
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        verify(dynamoDb).deleteCreated(any(), eq("us-east-1"));
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    @Test
    void successfulCreateLeavesNoOwnershipMarker() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");

        provisioner.provision(r, props(TTL_PROPS), ctx());

        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());
    }

    @Test
    void enabledTimeToLiveWithoutAnAttributeNameFailsBeforeTheTableIsCreated() throws Exception {
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        JsonNode props = props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"TimeToLiveSpecification\":{\"Enabled\":true}}");
        ProvisionContext ctx = ctx();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Invalid request provided: AttributeName property of TimeToLiveSpecification is required"
                + " when TTL status is enabled or when enabling TTL.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
        verifyNoInteractions(dynamoDb);
    }

    @Test
    void rollbackUpdateRestoresTagsStreamAndTimeToLive() throws Exception {
        existingTable(table(true));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "dev"));
        when(dynamoDb.disableStream(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put("StreamArn", STREAM_ARN);
        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}],"
                + "\"TimeToLiveSpecification\":{\"AttributeName\":\"expiresAt\",\"Enabled\":true}}"),
                updateCtx(TABLE_NAME));
        // The table as the update left it: retagged, streamless and expiring.
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "prod"));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(withTimeToLive(table(false), "expiresAt"));
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(table(true));

        boolean rolledBack = provisioner.rollbackUpdate(r);

        assertTrue(rolledBack);
        verify(dynamoDb).tagResource(TABLE_ARN, Map.of("env", "dev"), "us-east-1");
        verify(dynamoDb).restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
        assertEquals(STREAM_ARN, r.getAttributes().get("StreamArn"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackUpdateTurnsPointInTimeRecoveryBackOffWhenTheUpdateTurnedItOn() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        provisioner.provision(r, props(PITR_PROPS), updateCtx(TABLE_NAME));
        // The table as the update left it: recovery on for 14 days.
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(withPointInTimeRecovery(table(false), 14));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dynamoDb).updateContinuousBackups(TABLE_NAME, false, null, "us-east-1");
    }

    @Test
    void rollbackUpdateThatFailsKeepsTheSnapshotForTheNextAttempt() throws Exception {
        existingTable(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId(TABLE_NAME);
        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"),
                updateCtx(TABLE_NAME));
        when(dynamoDb.listTagsOfResource(TABLE_ARN, "us-east-1")).thenReturn(Map.of("env", "prod"));
        doThrow(new AwsException("InternalServerError", "boom", 500))
                .when(dynamoDb).untagResource(TABLE_ARN, List.of("env"), "us-east-1");

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }

    /**
     * A snapshot describes the update in flight. One left by an earlier update is dropped, so a
     * replacing update, which takes none, cannot roll the new table back to the old one's state.
     */
    @Test
    void replacingUpdateDropsAStaleSnapshotAndReportsNoRollback() throws Exception {
        when(onDemandCreate(dynamoDb))
                .thenReturn(table(false));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(table(false));
        StackResource r = resource("AWS::DynamoDB::Table", "Orders");
        r.setPhysicalId("orders-v1");
        r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, "{}");

        provisioner.provision(r, props("{\"TableName\":\"orders\","
                + "\"BillingMode\":\"PAY_PER_REQUEST\"}"), updateCtx("orders-v1"));

        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void globalTableSingleReplicaRollbackRestoresOriginalStreamAndSkipsReplicaUpdates() throws Exception {
        TableDefinition prior = keyedTable(true);
        existingTable(prior);
        TableDefinition updatedStream = keyedTable(true);
        updatedStream.setStreamArn(TABLE_ARN + "/stream/2026-02-01T00:00:00.000");
        updatedStream.setStreamViewType("KEYS_ONLY");
        when(dynamoDb.enableStream(TABLE_NAME, "KEYS_ONLY", "us-east-1")).thenReturn(updatedStream);
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        r.getAttributes().put("StreamArn", STREAM_ARN);

        provisioner.provision(r, props("""
                {
                  "TableName": "orders",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "BillingMode": "PAY_PER_REQUEST",
                  "StreamSpecification": {"StreamViewType": "KEYS_ONLY"},
                  "Replicas": [{"Region": "us-east-1"}]
                }
                """), updateCtx(TABLE_NAME));

        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(updatedStream);
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(prior);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dynamoDb).restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1");
        verify(dynamoDb, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
        assertEquals(STREAM_ARN, r.getAttributes().get("StreamArn"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void globalTableUpdateThatFailsDuringReplicaUpdateIsRetainedAndRolledBack() throws Exception {
        TableDefinition prior = keyedTable(true);
        existingTable(prior);
        when(dynamoDb.enableStream(TABLE_NAME, "NEW_AND_OLD_IMAGES", "us-east-1")).thenReturn(prior);
        doThrow(new AwsException("InternalServerError", "replica add failed", 500))
                .when(dynamoDb).applyReplicaUpdates(TABLE_NAME, List.of("us-west-2"), List.of(), "us-east-1");
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);
        JsonNode props = props("""
                {
                  "TableName": "orders",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "BillingMode": "PAY_PER_REQUEST",
                  "StreamSpecification": {"StreamViewType": "NEW_AND_OLD_IMAGES"},
                  "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": true},
                  "Replicas": [{"Region": "us-east-1"}, {"Region": "us-west-2"}]
                }
                """);
        ProvisionContext ctx = updateCtx(TABLE_NAME);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));

        assertTrue(provisioner.retainsFailedUpdateState(r));
        verify(dynamoDb, never()).deleteTable(anyString(), anyString());

        TableDefinition afterFailure = withTimeToLive(table(true), "expiresAt");
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(afterFailure);
        when(dynamoDb.restoreStream(TABLE_NAME, STREAM_ARN, "NEW_AND_OLD_IMAGES", "us-east-1"))
                .thenReturn(afterFailure);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dynamoDb).updateTimeToLive(TABLE_NAME, "expiresAt", false, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(r));
    }

    /** The template of a global table says its capacity and deletion protection too, so a rollback puts both back. */
    @Test
    void rollbackOfAProvisionedGlobalTableWithGsiPutsItsCapacityAndProtectionBack() throws Exception {
        NativeDynamoDbTableService tableService = mock(NativeDynamoDbTableService.class);
        NativeDynamoDbBackend throughput =
                new NativeDynamoDbBackend(null, null, tableService, dynamoDb, null, null, mapper);
        List<JsonNode> updates = new ArrayList<>();
        DynamoDbCfnProvisioner provisioner = new DynamoDbCfnProvisioner(
                new DynamoDbFacade(throughput, throughput, new RegionResolver("us-east-1", "000000000000")), call -> {
                    assertEquals("UpdateTable", call.action());
                    updates.add(call.body());
                    return new Reply(200, null, Map.of());
                }, scaling, null, CfnResourceAccesses.unchecked(), mock(CreatedServiceLinkedRoles.class));
        TableDefinition prior = keyedTable(false);
        prior.setAttributeDefinitions(List.of(
                new AttributeDefinition("pk", "S"),
                new AttributeDefinition("status", "S")));
        prior.setBillingMode("PROVISIONED");
        prior.setProvisionedThroughput(new ProvisionedThroughput(5L, 5L));
        prior.setDeletionProtectionEnabled(true);
        GlobalSecondaryIndex index = new GlobalSecondaryIndex("by-status",
                List.of(new KeySchemaElement("status", "HASH")), null, "ALL", List.of());
        index.setProvisionedThroughput(new ProvisionedThroughput(5L, 5L));
        prior.setGlobalSecondaryIndexes(List.of(index));
        when(tableService.createTable(anyString(), anyList(), anyList(), anyBoolean(), any(), anyList(), anyList(),
                anyString())).thenThrow(new AwsException("ResourceInUseException", "Table already exists", 400));
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(prior);
        StackResource r = resource("AWS::DynamoDB::GlobalTable", "Orders");
        r.setPhysicalId(TABLE_NAME);

        provisioner.provision(r, props("""
                {
                  "TableName": "orders",
                  "BillingMode": "PROVISIONED",
                  "AttributeDefinitions": [
                    {"AttributeName": "pk", "AttributeType": "S"},
                    {"AttributeName": "status", "AttributeType": "S"}
                  ],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "WriteProvisionedThroughputSettings": {
                    "WriteCapacityAutoScalingSettings": {
                      "MinCapacity": 5,
                      "MaxCapacity": 100,
                      "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70.0}
                    }
                  },
                  "GlobalSecondaryIndexes": [
                    {
                      "IndexName": "by-status",
                      "KeySchema": [{"AttributeName": "status", "KeyType": "HASH"}],
                      "Projection": {"ProjectionType": "ALL"},
                      "WriteProvisionedThroughputSettings": {
                        "WriteCapacityAutoScalingSettings": {
                          "MinCapacity": 5,
                          "MaxCapacity": 100,
                          "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70.0}
                        }
                      }
                    }
                  ],
                  "Replicas": [
                    {
                      "Region": "us-east-1",
                      "ReadProvisionedThroughputSettings": {"ReadCapacityUnits": 5},
                      "GlobalSecondaryIndexes": [
                        {
                          "IndexName": "by-status",
                          "ReadProvisionedThroughputSettings": {"ReadCapacityUnits": 5}
                        }
                      ]
                    }
                  ]
                }
                """), updateCtx(TABLE_NAME));

        TableDefinition afterUpdate = keyedTable(false);
        afterUpdate.setAttributeDefinitions(prior.getAttributeDefinitions());
        afterUpdate.setBillingMode("PROVISIONED");
        afterUpdate.setProvisionedThroughput(new ProvisionedThroughput(10L, 10L));
        afterUpdate.setDeletionProtectionEnabled(false);
        afterUpdate.setGlobalSecondaryIndexes(prior.getGlobalSecondaryIndexes());
        when(dynamoDb.describeTable(TABLE_NAME, "us-east-1")).thenReturn(afterUpdate);
        when(tableService.updateThroughput(eq(TABLE_NAME), any(), eq("us-east-1"))).thenReturn(afterUpdate);
        verify(tableService, never()).updateThroughput(anyString(), any(), anyString());
        assertEquals(List.of(), updates);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(tableService).updateThroughput(TABLE_NAME,
                new ThroughputChange(new ThroughputSpec(new CapacityUnits(5, 5), null), Map.of()), "us-east-1");
        assertEquals(List.of(props("{\"TableName\":\"orders\",\"DeletionProtectionEnabled\":true}")), updates);
        verify(dynamoDb, never()).updateTable(anyString(), any(), any(), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR));
    }
}
