package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A table with an ImportSourceSpecification is created with the items of the S3 objects it names. */
@QuarkusTest
class CloudFormationDynamoDbTableImportIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-table-import");

    @Test
    void theTableStartsWithTheItemsAndAnUpdateDoesNotImportThemAgain() {
        s3().createBucket(request -> request.bucket(stack.name()));
        s3().putObject(request -> request.bucket(stack.name()).key("items/one.json"), RequestBody.fromString("""
                {"Item": {"id": {"S": "a"}, "date": {"S": "monday"}}}
                {"Item": {"id": {"S": "b"}, "date": {"S": "monday"}}}
                """));

        stack.create(template("items/", "STANDARD_INFREQUENT_ACCESS"));

        TableDescription table = dynamoDb().describeTable(request -> request.tableName(stack.name())).table();
        assertEquals("STANDARD_INFREQUENT_ACCESS", table.tableClassSummary().tableClassAsString());
        assertEquals(3, table.provisionedThroughput().readCapacityUnits());
        assertEquals(2, table.globalSecondaryIndexes().getFirst().provisionedThroughput().readCapacityUnits());
        assertEquals(2, dynamoDb().query(request -> request.tableName(stack.name()).indexName("byDate")
                .keyConditionExpression("#date = :date").expressionAttributeNames(Map.of("#date", "date"))
                .expressionAttributeValues(Map.of(":date", AttributeValue.fromS("monday")))).count());

        stack.update(template("items/", "STANDARD"), "UPDATE_COMPLETE");

        assertEquals(1, dynamoDb().listImports(request -> request.tableArn(table.tableArn())).importSummaryList().size());
        assertEquals(table.tableId(), dynamoDb().describeTable(request -> request.tableName(stack.name())).table()
                .tableId());
    }

    @Test
    void anImportThatFindsNoObjectsFailsTheStackAndLeavesNoTable() {
        s3().createBucket(request -> request.bucket(stack.name()));
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        CfnStackWaits.createStack(cloudFormation, stack.name(), template("nothing/", "STANDARD"), "ROLLBACK_COMPLETE");

        assertTrue(cloudFormation.describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .anyMatch(event -> event.resourceStatusReason() != null
                        && event.resourceStatusReason().contains("S3NoSuchKey")));
        assertTrue(dynamoDb().listTablesPaginator().tableNames().stream().noneMatch(stack.name()::equals));
        CfnStackWaits.deleteStack(cloudFormation, stack.name());
    }

    /** Catches: a stack whose template repeats another one's import and its token, and that takes that one's table. */
    @Test
    void theTokenOfAnotherStacksImportDoesNotGiveItsTable() {
        s3().createBucket(request -> request.bucket(stack.name()));
        s3().putObject(request -> request.bucket(stack.name()).key("items/one.json"), RequestBody.fromString("""
                {"Item": {"id": {"S": "a"}, "date": {"S": "monday"}}}
                """));
        String template = template("items/", "STANDARD").replace("\"InputFormat\"",
                "\"ClientToken\": \"same\", \"InputFormat\"");
        stack.create(template);
        String tableId = dynamoDb().describeTable(request -> request.tableName(stack.name())).table().tableId();
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String second = stack.name() + "-second";

        CfnStackWaits.createStackUnvalidated(cloudFormation, second, template.replaceFirst("}}\\s*$",
                CfnStackWaits.failingResourceAfter("Table") + "}}"), "ROLLBACK_COMPLETE");

        assertEquals(1, dynamoDb().scan(request -> request.tableName(stack.name())).count());
        assertEquals(tableId, dynamoDb().describeTable(request -> request.tableName(stack.name())).table().tableId());
        String reasons = cloudFormation.describeStackEvents(request -> request.stackName(second)).stackEvents().stream()
                .map(event -> event.logicalResourceId() + ": " + event.resourceStatusReason()).toList().toString();
        assertTrue(reasons.contains("Table: Resource of type 'AWS::DynamoDB::Table' with identifier '" + stack.name()
                + "' already exists."), reasons);
        CfnStackWaits.deleteStack(cloudFormation, second);
        assertEquals(tableId, dynamoDb().describeTable(request -> request.tableName(stack.name())).table().tableId());
    }

    private S3Client s3() {
        return stack.client(S3Client.builder().forcePathStyle(true));
    }

    private DynamoDbClient dynamoDb() {
        return stack.client(DynamoDbClient.builder());
    }

    private String template(String prefix, String tableClass) {
        return """
                {"Resources": {"Table": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": "%1$s",
                  "ImportSourceSpecification": {"InputFormat": "DYNAMODB_JSON",
                    "S3BucketSource": {"S3Bucket": "%1$s", "S3KeyPrefix": "%2$s"}}, "TableClass": "%3$s",
                  "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"},
                                           {"AttributeName": "date", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                  "ProvisionedThroughput": {"ReadCapacityUnits": 3, "WriteCapacityUnits": 3},
                  "GlobalSecondaryIndexes": [{"IndexName": "byDate", "Projection": {"ProjectionType": "ALL"},
                    "KeySchema": [{"AttributeName": "date", "KeyType": "HASH"}],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 2, "WriteCapacityUnits": 2}}]}}}}
                """.formatted(stack.name(), prefix, tableClass);
    }
}
