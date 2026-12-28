package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * As {@link CloudFormationMovedParameterIntegrationTest}, for what makes a table another one. In a class of its own, as
 * DynamoDB may not start in the application of that one.
 */
@QuarkusTest
class CloudFormationMovedTableParameterIntegrationTest extends CloudFormationMovedParameterFixture {

    private static final Map<String, AttributeValue> ITEM = Map.of("id", AttributeValue.fromS("kept"));

    @Test
    void anUpdateSendsWhatMovedToTheTableThatIsThere() {
        put("table", stack.name() + "-then");
        put("key", "id");
        put("warm", "13000");
        String table = table(", \"WarmThroughput\": {\"ReadUnitsPerSecond\": \"" + reference("warm")
                + "\", \"WriteUnitsPerSecond\": 4000}");
        stack.create("{\"Resources\": {" + table + "}}");
        dynamoDb().putItem(request -> request.tableName(stack.name() + "-then").item(ITEM));
        put("warm", "14000");

        stack.update("{\"Resources\": {" + table + "}}", "UPDATE_COMPLETE");

        assertTableKept(stack.name() + "-then");
        assertEquals(14000, dynamoDb().describeTable(request -> request.tableName(stack.name() + "-then")).table()
                .warmThroughput().readUnitsPerSecond());
    }

    /** A name is a property that only another table can have, and an update decides on that as it did. */
    @Test
    void anUpdateReplacesATableWhoseNameMoved() {
        put("table", stack.name() + "-then");
        put("key", "id");
        String template = "{\"Resources\": {" + table("") + "}}";
        stack.create(template);
        put("table", stack.name() + "-now");

        stack.update(template, "UPDATE_COMPLETE");

        assertEquals(stack.name() + "-now", physicalId("Table"));
        assertEquals(List.of(stack.name() + "-now"), tables());
    }

    /** It is the deletion of one index and the creation of another, and one update does not do both. */
    @Test
    void anUpdateIsRefusedForAnIndexWhoseNameMoved() {
        put("table", stack.name() + "-then");
        put("key", "id");
        put("index", "then");
        String template = "{\"Resources\": {" + table("""
                , "GlobalSecondaryIndexes": [{"IndexName": "%s", "Projection": {"ProjectionType": "ALL"},
                  "KeySchema": [{"AttributeName": "%s", "KeyType": "HASH"}]}]"""
                .formatted(reference("index"), reference("key"))) + "}}";
        stack.create(template);
        dynamoDb().putItem(request -> request.tableName(stack.name() + "-then").item(ITEM));
        put("index", "now");

        stack.update(template, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()),
                containsString("Cannot perform more than one GSI creation or deletion in a single update"));
        assertTableKept(stack.name() + "-then");
        assertEquals(List.of("then"), dynamoDb().describeTable(request -> request.tableName(stack.name() + "-then"))
                .table().globalSecondaryIndexes().stream().map(GlobalSecondaryIndexDescription::indexName).toList());
    }

    /** The name behind the unchanged reference moved, and another property of the same table fails. */
    @Test
    void aFailedUpdateKeepsATableWhoseNameMoved() {
        String then = stack.name() + "-then";
        put("table", then);
        put("key", "id");
        String table = table("");
        stack.create("{\"Resources\": {" + table + "}}");
        dynamoDb().putItem(request -> request.tableName(then).item(ITEM));
        put("table", stack.name() + "-now");

        stack.update("{\"Resources\": {" + table(", \"KinesisStreamSpecification\": {\"StreamArn\": "
                + "\"arn:aws:kinesis:us-east-1:000000000000:stream/" + stack.name() + "\"}") + "}}",
                "UPDATE_ROLLBACK_COMPLETE");

        assertTableKept(then);
    }

    /**
     * An update that was not rolled back got through the topic and the parameters, and was refused the table.
     * RollbackStack goes back to the values of then with both sides, so the table is not made anew for its name or its
     * key.
     */
    @Test
    void rollbackStackReplacesNoTableForAParameterThatMoved() {
        String then = stack.name() + "-then";
        Map<String, String> before = Map.of("table", then, "key", "id", "display", "then");
        before.forEach(this::put);
        String template = """
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"DisplayName": "%s"}},
                  "Name": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}},
                  "Key": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}},
                  %s
                }, "Outputs": {"Topic": {"Value": {"Ref": "Topic"}}, "Name": {"Value": {"Ref": "Name"}},
                  "Key": {"Value": {"Ref": "Key"}}}}""".formatted(reference("display"), reference("table"),
                reference("key"), table(""));
        Stack created = stack.create(template);
        dynamoDb().putItem(request -> request.tableName(then).item(ITEM));
        Map.of("table", stack.name() + "-now", "key", "other", "display", "now").forEach(this::put);

        stack.updateWithoutRollback(template, "UPDATE_FAILED");
        assertEquals(List.of("now", stack.name() + "-now", "other"), List.of(displayName(created),
                stored(output(created, "Name")), stored(output(created, "Key"))));

        stack.rollBack();

        assertTableKept(then);
        assertEquals(List.of("then", then, "id"), List.of(displayName(created), stored(output(created, "Name")),
                stored(output(created, "Key"))));
        assertEquals(byReference(before), keptValues());
    }

    private void assertTableKept(String name) {
        assertEquals(List.of(name), tables());
        assertEquals(ITEM, dynamoDb().getItem(request -> request.tableName(name).key(ITEM)).item());
        assertEquals(name, physicalId("Table"));
    }

    private List<String> tables() {
        return dynamoDb().listTablesPaginator().tableNames().stream()
                .filter(table -> table.startsWith(stack.name())).toList();
    }

    private String table(String more) {
        return """
                "Table": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": "%s",
                  "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "%2$s", "KeyType": "HASH"}],
                  "AttributeDefinitions": [{"AttributeName": "%2$s", "AttributeType": "S"}]%3$s}}"""
                .formatted(reference("table"), reference("key"), more);
    }

    private DynamoDbClient dynamoDb() {
        return stack.client(DynamoDbClient.builder());
    }
}
