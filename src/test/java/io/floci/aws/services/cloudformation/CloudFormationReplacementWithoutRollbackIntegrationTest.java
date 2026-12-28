package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update with {@code DisableRollback} replaces nothing and takes nothing away when it fails: "Immutable update types
 * aren't supported" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html). That
 * holds where the resource itself shows that it would have to be replaced, and for a resource of a nested stack.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationReplacementWithoutRollbackIntegrationTest {

    private static final String REFUSED = "Replacement type updates not supported on stack with disable-rollback.";
    private static final String INSTANCE = """
            {"Resources": {"Database": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
              "DBInstanceClass": "db.t3.micro", "AllocatedStorage": "20", "MasterUsername": "admin1",
              "MasterUserPassword": "password1", "AvailabilityZone": "us-east-1%s"}}%s}}""";
    private static final String CLUSTER = """
            {"Resources": {"Database": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
              "MasterUsername": "admin1", "MasterUserPassword": "password1",
              "AvailabilityZones": ["us-east-1%s", "us-east-1c"]}}%s}}""";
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

    private CloudFormationClient cloudFormation;
    private DynamoDbClient dynamoDb;
    private RdsClient rds;
    private S3Client s3;
    private String bucket;

    @BeforeEach
    void makeTheBucket() {
        cloudFormation = stack.client(CloudFormationClient.builder());
        dynamoDb = stack.client(DynamoDbClient.builder());
        rds = stack.client(RdsClient.builder());
        s3 = stack.client(S3Client.builder());
        bucket = stack.name() + "-templates";
        s3.createBucket(request -> request.bucket(bucket));
    }

    @ParameterizedTest
    @ValueSource(strings = {INSTANCE, CLUSTER})
    void aDatabaseForAnotherZoneStays(String template) {
        stack.create(template.formatted("a", ""));
        String database = resources(stack.name()).get("Database");
        List<String> before = databases();
        assertTrue(before.stream().anyMatch(each -> each.startsWith(database + " ")), before.toString());

        updateWithoutRollback(template.formatted("b", CfnStackWaits.failingResourceAfter("Database")));

        assertEquals(REFUSED, reasonOf(stack.name(), "Database"));
        assertEquals(before, databases());
        rollBack();
        assertEquals(before, databases());
        assertEquals(database, resources(stack.name()).get("Database"));

        // With a rollback the same update replaces it.
        stack.update(template.formatted("b", ""), "UPDATE_COMPLETE");
        assertNotEquals(before, databases());
    }

    @Test
    void aDatabaseThatIsGoneIsMadeAgain() {
        stack.create(INSTANCE.formatted("a", ""));
        String database = resources(stack.name()).get("Database");
        rds.deleteDBInstance(request -> request.dbInstanceIdentifier(database).skipFinalSnapshot(true));
        assertEquals(List.of(), databases());

        update(INSTANCE.formatted("a", "").replace("password1", "password2"), "UPDATE_COMPLETE");

        assertEquals(1, databases().size());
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

        String child = resources(stack.name()).get("Child");
        assertEquals(REFUSED, reasonOf(twice ? resources(child).get("Child") : child, "Table"));
        assertEquals(List.of(table), tables());
        assertEquals(ITEM, item(table));
        rollBack();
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
        String child = resources(stack.name()).get("Child");
        Map<String, String> before = resources(child);

        updateWithoutRollback(failing);
        assertEquals("UPDATE_COMPLETE", status(child));
        assertEquals(ITEM, item(table));
        assertEquals(before, resources(child));
        updateWithoutRollback(failing);
        assertEquals(ITEM, item(table));

        rollBack();
        assertEquals("UPDATE_COMPLETE", status(child));
        assertEquals(before, resources(child));
        assertEquals(ITEM, item(table));

        updateWithoutRollback(failing);
        update(root("without.json", table, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), tables());
        assertEquals(List.of("Topic"), List.copyOf(resources(child).keySet()));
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
        String child = resources(stack.name()).get("Child");
        updateWithoutRollback(root("without.json", table, CfnStackWaits.failingResourceAfter("Child")));

        updateWithoutRollback(root("failing.json", table, ""));

        assertEquals("UPDATE_ROLLBACK_COMPLETE", status(child));
        assertEquals(ITEM, item(table));
        rollBack();
        assertEquals(ITEM, item(table));
        assertEquals(table, resources(child).get("Table"));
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
        update(template, "UPDATE_FAILED");
    }

    private void update(String template, String expectedStatus) {
        cloudFormation.updateStack(request -> request.stackName(stack.name()).templateBody(template)
                .disableRollback(true));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), expectedStatus);
    }

    private void rollBack() {
        cloudFormation.rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    private String status(String stackName) {
        return cloudFormation.describeStacks(request -> request.stackName(stackName)).stacks().getFirst()
                .stackStatusAsString();
    }

    private Map<String, String> resources(String stackName) {
        return cloudFormation.describeStackResources(request -> request.stackName(stackName)).stackResources().stream()
                .collect(Collectors.toMap(StackResource::logicalResourceId, StackResource::physicalResourceId));
    }

    /** Why the resource failed the last time, as the stack's events say. */
    private String reasonOf(String stackName, String resource) {
        return cloudFormation.describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .filter(event -> resource.equals(event.logicalResourceId())
                        && "UPDATE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse(null);
    }

    /** The databases of this test's stack by name, each with the ID that no other one ever gets. */
    private List<String> databases() {
        List<String> instances = rds.describeDBInstances().dbInstances().stream()
                .map(each -> each.dbInstanceIdentifier() + " " + each.dbiResourceId())
                .filter(each -> each.startsWith(stack.name())).toList();
        return instances.isEmpty() ? rds.describeDBClusters().dbClusters().stream()
                .map(each -> each.dbClusterIdentifier() + " " + each.dbClusterResourceId())
                .filter(each -> each.startsWith(stack.name())).toList() : instances;
    }

    private List<String> tables() {
        return dynamoDb.listTables().tableNames().stream().filter(name -> name.startsWith(stack.name())).toList();
    }

    private Map<String, AttributeValue> item(String table) {
        return dynamoDb.getItem(request -> request.tableName(table).key(ITEM).consistentRead(true)).item();
    }
}
