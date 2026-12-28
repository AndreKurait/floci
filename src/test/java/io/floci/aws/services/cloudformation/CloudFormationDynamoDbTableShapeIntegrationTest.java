package io.floci.aws.services.cloudformation;

import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Change;
import software.amazon.awssdk.services.cloudformation.model.ResourceChange;
import software.amazon.awssdk.services.cloudformation.model.ResourceChangeDetail;
import software.amazon.awssdk.services.cloudformation.model.ResourceTargetDefinition;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.SSEStatus;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A table's indexes, billing mode and encryption follow the template of an update, one index at a time as on AWS. */
@QuarkusTest
class CloudFormationDynamoDbTableShapeIntegrationTest {

    private static final String ON_DEMAND = "'BillingMode':'PAY_PER_REQUEST',";
    private static final String PROVISIONED =
            "'ProvisionedThroughput':{'ReadCapacityUnits':5,'WriteCapacityUnits':6},";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-table-shape");

    @Inject
    DynamoDbService tables;

    @Test
    void anUpdateCreatesAndDeletesAnIndexAndChangesBillingAndEncryption() {
        stack.create(template(ON_DEMAND, "pk", List.of(), ""));
        String name = id("Table");
        update(template(PROVISIONED + "'SSESpecification':{'SSEEnabled':true},", "pk", List.of("other"), ""), "UPDATE_COMPLETE");

        TableDescription changed = table();
        assertEquals(name, changed.tableName());
        assertEquals(List.of("by-other"), indexes(changed));
        assertEquals(5, changed.provisionedThroughput().readCapacityUnits());
        GlobalSecondaryIndexDescription index = changed.globalSecondaryIndexes().getFirst();
        assertEquals(2, index.provisionedThroughput().writeCapacityUnits());
        assertEquals("ACTIVE", index.indexStatusAsString());
        assertEquals(SSEStatus.ENABLED, changed.sseDescription().status());

        update(template(ON_DEMAND, "pk", List.of(), ""), "UPDATE_COMPLETE");

        TableDescription back = table();
        assertTrue(indexes(back).isEmpty(), back.toString());
        assertEquals(BillingMode.PAY_PER_REQUEST, back.billingModeSummary().billingMode());
        assertNull(back.sseDescription());
        assertEquals(1, back.attributeDefinitions().size());
    }

    @Test
    void twoIndexesInOneUpdateAreRefusedAsOnAws() {
        stack.create(template(ON_DEMAND, "pk", List.of(), ""));
        update(template(ON_DEMAND, "pk", List.of("one", "two"), ""), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(failures().contains("Cannot perform more than one GSI creation or deletion in a single update"), failures());
        assertTrue(indexes(table()).isEmpty());
    }

    @Test
    void aFailedUpdatePutsTheIndexesTheBillingModeAndTheEncryptionBack() {
        stack.create(template(PROVISIONED, "pk", List.of("other"), ""));
        update(template(ON_DEMAND + "'SSESpecification':{'SSEEnabled':true},", "pk", List.of(), """
                ,'Failure':{'Type':'AWS::IAM::Role','DependsOn':'Table','Properties':{'MaxSessionDuration':1,
                  'AssumeRolePolicyDocument':{'Version':'2012-10-17','Statement':[]}}}"""), "UPDATE_ROLLBACK_COMPLETE");

        TableDescription restored = table();
        assertEquals(List.of("by-other"), indexes(restored));
        assertEquals(2, restored.globalSecondaryIndexes().getFirst().provisionedThroughput().writeCapacityUnits());
        assertEquals(6, restored.provisionedThroughput().writeCapacityUnits());
        assertNull(restored.sseDescription());
    }

    @Test
    void changedKeysReplaceTheTable() {
        stack.create(template(ON_DEMAND, "pk", List.of(), ""));
        String name = id("Table");
        update(template(ON_DEMAND, "key", List.of(), ""), "UPDATE_COMPLETE");

        assertNotEquals(name, id("Table"));
        assertEquals("key", table().keySchema().getFirst().attributeName());
        assertTrue(stack.client(DynamoDbClient.builder()).listTablesPaginator().tableNames().stream()
                .noneMatch(name::equals), name);
    }

    /** A deployment that must keep its data reads the change set first, and what else reads the table is in it too. */
    @Test
    void aChangeSetSaysWhetherTheTableIsMadeAnew() {
        String reader = ",'Reader':{'Type':'AWS::SSM::Parameter','Properties':{'Type':'String','Value':{'Ref':'Table'}}}";
        stack.create(template(ON_DEMAND, "pk", List.of(), reader));

        List<ResourceChange> index = preview(template(ON_DEMAND, "pk", List.of("other"), reader));
        assertEquals(Map.of("Table", "False"), replacements(index));

        List<ResourceChange> keys = preview(template(ON_DEMAND, "key", List.of(), reader));
        assertEquals(Map.of("Table", "True", "Reader", "False"), replacements(keys));
        assertEquals(Map.of("AttributeDefinitions", "Never", "KeySchema", "Always"),
                keys.stream().filter(change -> "Table".equals(change.logicalResourceId())).findFirst().orElseThrow()
                        .details().stream().map(ResourceChangeDetail::target).collect(Collectors.toMap(
                                ResourceTargetDefinition::name, ResourceTargetDefinition::requiresRecreationAsString)));
    }

    @Test
    void aLocalIndexKeepsTheAttributesItsProjectionIncludes() {
        stack.create("""
                {'Resources':{'Table':{'Type':'AWS::DynamoDB::Table','Properties':{'BillingMode':'PAY_PER_REQUEST',
                  'AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'S'},
                    {'AttributeName':'sk','AttributeType':'S'},{'AttributeName':'size','AttributeType':'N'}],
                  'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},{'AttributeName':'sk','KeyType':'RANGE'}],
                  'LocalSecondaryIndexes':[{'IndexName':'by-size','KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},
                    {'AttributeName':'size','KeyType':'RANGE'}],'Projection':{'ProjectionType':'INCLUDE',
                    'NonKeyAttributes':['title',{'Fn::Sub':'${AWS::Region}-price'}]}}]}}}}""".replace('\'', '"'));

        Projection projection = table().localSecondaryIndexes().getFirst().projection();
        assertEquals(ProjectionType.INCLUDE, projection.projectionType());
        assertEquals(List.of("title", "us-east-1-price"), projection.nonKeyAttributes());
    }

    /** CreateTable refuses these keys, but Floci has made tables of them before it checked their order. */
    @Test
    void aTableWithItsRangeKeysFirstTakesAnUpdateAndKeepsItsItems() {
        String hashFirst = "'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},{'AttributeName':'%s','KeyType':'RANGE'}]";
        String rangeFirst = "'KeySchema':[{'AttributeName':'%s','KeyType':'RANGE'},{'AttributeName':'pk','KeyType':'HASH'}]";
        stack.create(withIndexes(hashFirst, "one"));
        String name = id("Table");
        TableDefinition stored = tables.describeTable(name, "us-east-1");
        stored.setKeySchema(stored.getKeySchema().reversed());
        stored.getLocalSecondaryIndexes().forEach(index -> index.setKeySchema(index.getKeySchema().reversed()));
        stored.getGlobalSecondaryIndexes().forEach(index -> index.setKeySchema(index.getKeySchema().reversed()));
        DynamoDbClient client = stack.client(DynamoDbClient.builder());
        assertEquals(KeyType.RANGE, table().keySchema().getFirst().keyType(), "the table of an older Floci");
        client.putItem(request -> request.tableName(name).item(Map.of("pk", AttributeValue.fromS("a"),
                "sk", AttributeValue.fromS("b"))));

        for (Map.Entry<String, String> next : List.of(Map.entry(rangeFirst, "two"), Map.entry(hashFirst, "three"))) {
            update(withIndexes(next.getKey(), next.getValue()), "UPDATE_COMPLETE");

            assertEquals(name, id("Table"), next.getValue());
            assertEquals(List.of(next.getValue()), client.listTagsOfResource(request -> request.resourceArn(
                    table().tableArn())).tags().stream().map(Tag::value).toList());
            assertEquals(1, client.scan(request -> request.tableName(name)).count(), next.getValue());
        }
    }

    /** UpdateTable takes the keys in one order, and the index an older Floci made may have them in the other. */
    @Test
    void aDroppedIndexWithItsRangeKeyFirstIsBackAfterTheRollback() {
        String template = withIndexes(
                "'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},{'AttributeName':'%s','KeyType':'RANGE'}]", "one");
        stack.create(template);
        tables.describeTable(id("Table"), "us-east-1").getGlobalSecondaryIndexes()
                .forEach(index -> index.setKeySchema(index.getKeySchema().reversed()));
        String without = template.replaceFirst(",\"GlobalSecondaryIndexes\":.*?],\"Tags\"", ",\"Tags\"");

        update(without.substring(0, without.length() - 2) + CfnStackWaits.failingResourceAfter("Table") + "}}",
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("all-by-size [HASH, RANGE]"), table().globalSecondaryIndexes().stream()
                .map(index -> index.indexName() + " " + index.keySchema().stream().map(key -> key.keyTypeAsString())
                        .toList()).toList());
    }

    private static String withIndexes(String keys, String tag) {
        String index = "'IndexName':'by-size'," + keys.formatted("size") + ",'Projection':{'ProjectionType':'ALL'}";
        return ("{'Resources':{'Table':{'Type':'AWS::DynamoDB::Table','Properties':{" + ON_DEMAND + keys.formatted("sk")
                + ",'AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'S'},{'AttributeName':'sk',"
                + "'AttributeType':'S'},{'AttributeName':'size','AttributeType':'N'}],'LocalSecondaryIndexes':[{" + index
                + "}],'GlobalSecondaryIndexes':[{" + index.replace("by-size", "all-by-size")
                + "}],'Tags':[{'Key':'step','Value':'" + tag + "'}]}}}}").replace('\'', '"');
    }

    /** A table with these settings and keys, and an index named after each attribute in {@code indexed}. */
    private static String template(String settings, String key, List<String> indexed, String more) {
        String capacity = settings.contains("PAY_PER_REQUEST") ? ""
                : ",'ProvisionedThroughput':{'ReadCapacityUnits':1,'WriteCapacityUnits':2}";
        String attributes = indexed.stream().map(name -> ",{'AttributeName':'" + name + "','AttributeType':'S'}")
                .collect(Collectors.joining());
        String indexes = indexed.stream().map(name -> "{'IndexName':'by-" + name + "','KeySchema':[{'AttributeName':'" + name
                + "','KeyType':'HASH'}],'Projection':{'ProjectionType':'ALL'}" + capacity + "}").collect(Collectors.joining(","));
        return ("{'Resources':{'Table':{'Type':'AWS::DynamoDB::Table','Properties':{" + settings
                + (indexed.isEmpty() ? "" : "'GlobalSecondaryIndexes':[" + indexes + "],")
                + "'AttributeDefinitions':[{'AttributeName':'" + key + "','AttributeType':'S'}" + attributes + "],"
                + "'KeySchema':[{'AttributeName':'" + key + "','KeyType':'HASH'}]}}" + more + "}}").replace('\'', '"');
    }

    private void update(String template, String status) {
        stack.update(template, status);
    }

    private List<ResourceChange> preview(String template) {
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        String id = client.createChangeSet(request -> request.stackName(stack.name())
                .changeSetName("preview-" + UUID.randomUUID()).templateBody(template)).id();
        client.waiter().waitUntilChangeSetCreateComplete(request -> request.changeSetName(id));
        return client.describeChangeSet(request -> request.changeSetName(id)).changes().stream()
                .map(Change::resourceChange).toList();
    }

    private static Map<String, String> replacements(List<ResourceChange> changes) {
        return changes.stream().collect(Collectors.toMap(ResourceChange::logicalResourceId, ResourceChange::replacementAsString));
    }

    private TableDescription table() {
        return stack.client(DynamoDbClient.builder()).describeTable(request -> request.tableName(id("Table"))).table();
    }

    private static List<String> indexes(TableDescription table) {
        return table.globalSecondaryIndexes().stream().map(GlobalSecondaryIndexDescription::indexName).toList();
    }

    private String failures() {
        return stack.client(CloudFormationClient.builder()).describeStackEvents(request -> request.stackName(stack.name()))
                .stackEvents().stream().map(StackEvent::resourceStatusReason).toList().toString();
    }

    private String id(String logicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }
}
