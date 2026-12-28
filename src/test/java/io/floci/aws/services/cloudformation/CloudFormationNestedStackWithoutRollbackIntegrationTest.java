package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update with {@code DisableRollback} replaces nothing of a nested stack either, and takes nothing away when it
 * fails: "Immutable update types aren't supported"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
 */
@QuarkusTest
class CloudFormationNestedStackWithoutRollbackIntegrationTest {

    private static final String REFUSED = "Replacement type updates not supported on stack with disable-rollback.";
    /** A stack with a table of the name {@code TableName}, or without. */
    private static final String CHILD = """
            {"Parameters": {"TableName": {"Type": "String"}},
             "Resources": {"Topic": {"Type": "AWS::SNS::Topic"}%s%s}}""";
    private static final String TABLE = """
            ,
              "Table": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": {"Ref": "TableName"},
                "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}]}}""";
    private static final Map<String, AttributeValue> ITEM = Map.of("id", AttributeValue.fromS("kept"));

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-kept-data");

    private DynamoDbClient dynamoDb;
    private S3Client s3;
    private String bucket;

    @BeforeEach
    void makeTheBucket() {
        dynamoDb = stack.client(DynamoDbClient.builder());
        s3 = stack.client(S3Client.builder());
        bucket = stack.name() + "-templates";
        s3.createBucket(request -> request.bucket(bucket));
    }

    /** Under another name the table would be another one, whichever stack the resource that fails belongs to. */
    @ParameterizedTest
    @ValueSource(strings = {"root", "nested", "nested twice"})
    void aTableOfANestedStackStays(String level) {
        String table = stack.name() + "-first";
        boolean twice = "nested twice".equals(level);
        boolean nested = "nested".equals(level);
        put("child.json", CHILD.formatted(TABLE, ""));
        put("middle.json", middle("child.json"));
        put("failing.json", CHILD.formatted(TABLE, CfnStackWaits.failingResourceAfter("Topic")));
        String template = twice ? "middle.json" : "child.json";
        stack.create(root(template, table, ""));
        dynamoDb.putItem(request -> request.tableName(table).item(ITEM));

        updateWithoutRollback(root(nested ? "failing.json" : template, stack.name() + "-second",
                nested ? "" : CfnStackWaits.failingResourceAfter("Child")));

        String child = stack.resources(stack.name()).get("Child");
        assertEquals(REFUSED, stack.reasonOf(twice ? stack.resources(child).get("Child") : child, "Table"));
        assertEquals(List.of(table), tables());
        assertEquals(ITEM, item(table));
        stack.rollBack();
        assertEquals(List.of(table), tables());
        assertEquals(ITEM, item(table));
    }

    /** The nested stack is through with an update that its root fails, and the root still goes back. */
    @Test
    void whatANestedStackNoLongerNamesGoesOnlyWithAnUpdateThatGetsThrough() {
        String table = stack.name() + "-first";
        put("with.json", CHILD.formatted(TABLE, ""));
        put("without.json", CHILD.formatted("", ""));
        stack.create(root("with.json", table, ""));
        dynamoDb.putItem(request -> request.tableName(table).item(ITEM));
        String failing = root("without.json", table, CfnStackWaits.failingResourceAfter("Child"));
        String child = stack.resources(stack.name()).get("Child");
        Map<String, String> before = stack.resources(child);

        updateWithoutRollback(failing);
        assertEquals("UPDATE_COMPLETE", status(child));
        assertEquals(ITEM, item(table));
        assertEquals(before, stack.resources(child));
        updateWithoutRollback(failing);
        assertEquals(ITEM, item(table));

        stack.rollBack();
        assertEquals("UPDATE_COMPLETE", status(child));
        assertEquals(before, stack.resources(child));
        assertEquals(ITEM, item(table));

        updateWithoutRollback(failing);
        stack.updateWithoutRollback(root("without.json", table, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), tables());
        assertEquals(List.of("Topic"), List.copyOf(stack.resources(child).keySet()));
    }

    /** The nested stack undoes its own failed update with what an earlier one left it. */
    @Test
    void aNestedStackThatKeepsATableRollsItsOwnFailedUpdateBack() {
        String table = stack.name() + "-first";
        put("with.json", CHILD.formatted(TABLE, ""));
        put("without.json", CHILD.formatted("", ""));
        put("failing.json", CHILD.formatted("", CfnStackWaits.failingResourceAfter("Topic")));
        stack.create(root("with.json", table, ""));
        dynamoDb.putItem(request -> request.tableName(table).item(ITEM));
        String child = stack.resources(stack.name()).get("Child");
        updateWithoutRollback(root("without.json", table, CfnStackWaits.failingResourceAfter("Child")));

        updateWithoutRollback(root("failing.json", table, ""));

        assertEquals("UPDATE_ROLLBACK_COMPLETE", status(child));
        assertEquals(ITEM, item(table));
        stack.rollBack();
        assertEquals(ITEM, item(table));
        assertEquals(table, stack.resources(child).get("Table"));
    }

    private static String middle(String template) {
        return """
                {"Parameters": {"TableName": {"Type": "String"}, "Bucket": {"Type": "String"}},
                 "Resources": {"Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                   "TemplateURL": {"Fn::Sub": "http://localhost/${Bucket}/%s"},
                   "Parameters": {"TableName": {"Ref": "TableName"}}}}}}""".formatted(template);
    }

    private String root(String template, String table, String more) {
        String parameters = "\"TableName\": \"" + table + "\""
                + (template.startsWith("middle") ? ", \"Bucket\": \"" + bucket + "\"" : "");
        return """
                {"Resources": {"Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                  "TemplateURL": "http://localhost/%s/%s", "Parameters": {%s}}}%s}}"""
                .formatted(bucket, template, parameters, more);
    }

    private void put(String key, String template) {
        s3.putObject(request -> request.bucket(bucket).key(key), RequestBody.fromString(template));
    }

    private void updateWithoutRollback(String template) {
        stack.updateWithoutRollback(template, "UPDATE_FAILED");
    }

    private String status(String stackName) {
        return stack.client(CloudFormationClient.builder()).describeStacks(request -> request.stackName(stackName))
                .stacks().getFirst().stackStatusAsString();
    }

    private List<String> tables() {
        return dynamoDb.listTablesPaginator().tableNames().stream()
                .filter(name -> name.startsWith(stack.name())).toList();
    }

    private Map<String, AttributeValue> item(String table) {
        return dynamoDb.getItem(request -> request.tableName(table).key(ITEM).consistentRead(true)).item();
    }
}
