package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * An update, and the rollback of one, whose previous template reads a parameter that is there still, with another
 * value. The update sends the value it has now, as "CloudFormation uses the latest version of the parameter whenever
 * you create or update the stack"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/dynamic-references-ssm.html). The rollback puts
 * back what the stack kept of its last deployment, which AWS documents nothing of beside that a rollback goes back to
 * the "last known stable state" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
 * It replaces or deletes no resource for the parameter alone.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationMovedParameterIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final Map<String, AttributeValue> ITEM = Map.of("id", AttributeValue.fromS("kept"));

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-moved-parameter");

    @Inject
    CloudFormationService cloudFormationService;

    @InjectSpy
    CfnResourceDispatcher dispatcher;

    private final Map<String, String> parameters = new HashMap<>();

    /** The template is as it was. The zone, which an instance keeps, is no reason to replace it. */
    @Test
    void anUpdateSendsWhatMovedToTheDatabaseThatIsThere() {
        put("zone", "us-east-1a");
        put("retention", "7");
        String template = """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "AvailabilityZone": "%s", "BackupRetentionPeriod": "%s"}}%%s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}}}"""
                .formatted(reference("zone"), reference("retention"));
        Stack created = stack.create(template.formatted(""));
        String database = instance(output(created, "Db")).dbiResourceId();
        put("zone", "us-east-1b");
        put("retention", "9");

        stack.update(template.formatted(""), "UPDATE_COMPLETE");

        assertInstance(created, database, "us-east-1a", 9);

        put("retention", "12");
        stack.update(template.formatted(failingResourceAfter("Db")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString("launch template does not exist"));
        assertInstance(created, database, "us-east-1a", 9);
        assertEquals("9", keptValues().get(reference("retention")));
    }

    /** After the parameter moved, the previous template names a zone that the instance was never in. */
    @Test
    void anUpdateToTheZoneTheDatabaseIsInKeepsIt() {
        put("zone", "us-east-1a");
        Stack created = stack.create(zoned(reference("zone"), 7, ""));
        String database = instance(output(created, "Db")).dbiResourceId();
        put("zone", "us-east-1b");
        stack.update(zoned(reference("zone"), 8, ""), "UPDATE_COMPLETE");
        assertInstance(created, database, "us-east-1a", 8);

        Stack updated = stack.update(zoned("us-east-1a", 9, ""), "UPDATE_COMPLETE");

        assertEquals(output(created, "Db"), output(updated, "Db"));
        assertInstance(updated, database, "us-east-1a", 9);

        Stack replaced = stack.update(zoned("us-east-1b", 9, ""), "UPDATE_COMPLETE");
        assertNotEquals(output(created, "Db"), output(replaced, "Db"));
        assertEquals("us-east-1b", instance(output(replaced, "Db")).availabilityZone());
    }

    /** The stack kept the zone that the parameter moved to, which the database it goes back to was never in. */
    @Test
    void rollbackStackKeepsADatabaseThatIsInAnotherZoneThanTheParameterNamed() {
        put("zone", "us-east-1a");
        Stack created = stack.create(zoned(reference("zone"), 7, ""));
        String database = instance(output(created, "Db")).dbiResourceId();
        put("zone", "us-east-1b");
        stack.update(zoned(reference("zone"), 8, ""), "UPDATE_COMPLETE");
        assertEquals("us-east-1b", keptValues().get(reference("zone")));
        cloudFormation().updateStack(request -> request.stackName(stack.name()).disableRollback(true)
                .templateBody(zoned("us-east-1a", 9, failingResourceAfter("Db"))));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_FAILED");
        assertInstance(created, database, "us-east-1a", 9);

        rollbackStack();

        assertInstance(created, database, "us-east-1a", 8);
    }

    private static String zoned(String zone, int retention, String more) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "AvailabilityZone": "%s", "BackupRetentionPeriod": %d}}%s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}}}""".formatted(zone, retention, more);
    }

    private void assertInstance(Stack created, String resourceId, String zone, int retention) {
        DBInstance held = instance(output(created, "Db"));
        assertEquals(List.of(resourceId, zone, retention),
                List.of(held.dbiResourceId(), held.availabilityZone(), held.backupRetentionPeriod()));
    }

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

    /** Of types whose previous properties are written again. The next update has the new values, as ever. */
    @Test
    void aRollbackWritesTheValuesOfThePreviousDeploymentAgain() {
        put("display", "then");
        put("threshold", "5");
        String template = notifications(reference("display"), reference("threshold"));
        Stack created = stack.create(template.formatted(""));
        put("display", "now");
        put("threshold", "9");

        stack.update(template.formatted(failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString("launch template does not exist"));
        assertNotifications(created, "then", 5);
        assertEquals(Map.of(reference("display"), "then", reference("threshold"), "5"), keptValues());

        stack.update(template.formatted(""), "UPDATE_COMPLETE");

        assertNotifications(created, "now", 9);
    }

    @Test
    void aContinuedRollbackHasTheValuesOfTheFirst() {
        put("threshold", "5");
        String template = notifications("then", reference("threshold"));
        Stack created = stack.create(template.formatted(""));
        put("threshold", "9");
        AtomicBoolean refused = new AtomicBoolean();
        doAnswer(call -> {
            if (refused.compareAndSet(false, true)) {
                throw new IllegalStateException("the first rollback is refused");
            }
            return call.callRealMethod();
        }).when(dispatcher).provisionPreviousProperties(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());

        stack.update(template.formatted(failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_FAILED");
        assertTrue(refused.get());
        assertNotifications(created, "then", 9);
        put("threshold", "12");

        cloudFormation().continueUpdateRollback(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        assertNotifications(created, "then", 5);
    }

    /** What a stack of an older Floci has: nothing says what the alarm had, so it stays, and the stack says so. */
    @Test
    void aStackThatKeptNoValuesDoesNotPutTheResourceBack() {
        put("threshold", "5");
        String template = notifications("then", reference("threshold"));
        Stack created = stack.create(template.formatted(""));
        cloudFormationService.describeStacks(stack.name(), REGION).getFirst().replaceSsmReferenceValues(Map.of());
        put("threshold", "9");

        assertNotPutBack(created, template);
    }

    /** The stack keeps nothing of a secret, and does not read it for the rollback either. */
    @Test
    void aResourceWithTheValueOfASecretIsNotPutBack() {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        String secret = stack.name() + "-secret";
        secrets.createSecret(request -> request.name(secret).secretString("5"));
        try {
            String template = notifications("then", "{{resolve:secretsmanager:" + secret + ":SecretString}}");
            Stack created = stack.create(template.formatted(""));
            secrets.putSecretValue(request -> request.secretId(secret).secretString("9"));

            assertNotPutBack(created, template);
        } finally {
            secrets.deleteSecret(request -> request.secretId(secret).forceDeleteWithoutRecovery(true));
        }
    }

    private void assertNotPutBack(Stack created, String template) {
        stack.update(template.formatted(failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_FAILED");

        assertEquals("Rollback is not implemented for AWS::CloudWatch::Alarm", cloudFormation().describeStackResource(
                request -> request.stackName(stack.name()).logicalResourceId("Alarm"))
                .stackResourceDetail().resourceStatusReason());
        assertNotifications(created, "then", 9);
        assertEquals(Map.of(), keptValues());
    }

    /** Of types that keep a record of their own, which takes from the previous template what that declares. */
    @Test
    void aDatabaseGoesBackToWhatThePreviousTemplateSaidThen() {
        put("retention", "7");
        String template = """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "BackupRetentionPeriod": "%1$s"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DependsOn": "Db", "Properties": {
                    "Engine": "aurora-postgresql", "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                    "BackupRetentionPeriod": "%1$s"}}%2$s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}, "Cluster": {"Value": {"Ref": "Cluster"}}}}""";
        Stack created = stack.create(template.formatted(reference("retention"), ""));
        put("retention", "9");

        stack.update(template.formatted("12", failingResourceAfter("Cluster")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString("launch template does not exist"));
        RdsClient rds = stack.client(RdsClient.builder());
        assertEquals(List.of(7, 7), List.of(instance(output(created, "Db")).backupRetentionPeriod(),
                rds.describeDBClusters(request -> request.dbClusterIdentifier(output(created, "Cluster"))).dbClusters()
                        .getFirst().backupRetentionPeriod()));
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
     * An update that was not rolled back got through the topic, the parameters and what the database changed, and was
     * refused the table. RollbackStack goes back to the values of then with both sides, so neither the table nor the
     * database is made anew for its name, its key or its zone.
     */
    @Test
    void rollbackStackReplacesNothingForAParameterThatMoved() {
        String then = stack.name() + "-then";
        Map<String, String> before = Map.of("table", then, "key", "id", "zone", "us-east-1a", "retention", "7",
                "display", "then");
        before.forEach(this::put);
        String template = """
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"DisplayName": "%s"}},
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "AvailabilityZone": "%s", "BackupRetentionPeriod": "%s"}},
                  "Name": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}},
                  "Key": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}},
                  %s
                }, "Outputs": {"Topic": {"Value": {"Ref": "Topic"}}, "Db": {"Value": {"Ref": "Db"}},
                  "Name": {"Value": {"Ref": "Name"}}, "Key": {"Value": {"Ref": "Key"}}}}""";
        Stack created = stack.create(template.formatted(reference("display"), reference("zone"),
                reference("retention"), reference("table"), reference("key"), table("")));
        dynamoDb().putItem(request -> request.tableName(then).item(ITEM));
        String database = instance(output(created, "Db")).dbiResourceId();
        Map.of("table", stack.name() + "-now", "key", "other", "zone", "us-east-1b", "retention", "9",
                "display", "now").forEach(this::put);

        cloudFormation().updateStack(request -> request.stackName(stack.name()).disableRollback(true).templateBody(
                template.formatted(reference("display"), reference("zone"), "12", reference("table"),
                        reference("key"), table(""))));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_FAILED");
        assertEquals(List.of("now", 12, stack.name() + "-now", "other"), List.of(displayName(created),
                instance(output(created, "Db")).backupRetentionPeriod(), stored(output(created, "Name")),
                stored(output(created, "Key"))));

        rollbackStack();

        assertTableKept(then);
        DBInstance kept = instance(output(created, "Db"));
        assertEquals(List.of(database, "us-east-1a", 7),
                List.of(kept.dbiResourceId(), kept.availabilityZone(), kept.backupRetentionPeriod()));
        assertEquals(List.of("then", then, "id"), List.of(displayName(created), stored(output(created, "Name")),
                stored(output(created, "Key"))));
        Map<String, String> values = new HashMap<>();
        before.forEach((parameter, value) -> values.put(reference(parameter), value));
        assertEquals(values, keptValues());
    }

    /** As above, for a type that makes the resource anew when a create-only property changed. */
    @Test
    void rollbackStackKeepsAServiceWhoseSchedulingMoved() {
        put("strategy", "REPLICA");
        String template = """
                {"Resources": {
                  "Cluster": {"Type": "AWS::ECS::Cluster"},
                  "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"ContainerDefinitions": [
                    {"Name": "web", "Image": "nginx", "Memory": 128}]}},
                  "Service": {"Type": "AWS::ECS::Service", "Properties": {"Cluster": {"Ref": "Cluster"},
                    "TaskDefinition": {"Ref": "Task"}, "DesiredCount": 0, "SchedulingStrategy": "%1$s"}},
                  "Strategy": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%1$s"}}
                }}""".formatted(reference("strategy"));
        stack.create(template);
        String service = physicalId("Service");
        put("strategy", "DAEMON");

        cloudFormation().updateStack(request -> request.stackName(stack.name()).disableRollback(true)
                .templateBody(template));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_FAILED");
        assertThat(failedResourceReason(stack.name()), containsString("Replacement type updates not supported"));
        assertEquals("DAEMON", stored(physicalId("Strategy")));
        rollbackStack();

        assertEquals(service, physicalId("Service"));
        assertEquals("REPLICA", stored(physicalId("Strategy")));
    }

    private void rollbackStack() {
        cloudFormation().rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    private void assertTableKept(String name) {
        assertEquals(List.of(name), tables());
        assertEquals(ITEM, dynamoDb().getItem(request -> request.tableName(name).key(ITEM)).item());
        assertEquals(name, physicalId("Table"));
    }

    private List<String> tables() {
        return dynamoDb().listTables().tableNames().stream().filter(table -> table.startsWith(stack.name())).toList();
    }

    private String physicalId(String logicalId) {
        return cloudFormation().describeStackResource(request -> request.stackName(stack.name())
                .logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }

    private String table(String more) {
        return """
                "Table": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": "%s",
                  "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "%2$s", "KeyType": "HASH"}],
                  "AttributeDefinitions": [{"AttributeName": "%2$s", "AttributeType": "S"}]%3$s}}"""
                .formatted(reference("table"), reference("key"), more);
    }

    private static String notifications(String displayName, String threshold) {
        return """
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"DisplayName": "%s"}},
                  "Alarm": {"Type": "AWS::CloudWatch::Alarm", "Properties": {"AlarmActions": [{"Ref": "Topic"}],
                    "Namespace": "Moved", "MetricName": "Count", "Statistic": "Sum", "Period": 60,
                    "EvaluationPeriods": 1, "ComparisonOperator": "GreaterThanThreshold", "Threshold": "%s"}}%%s
                }, "Outputs": {"Topic": {"Value": {"Ref": "Topic"}}, "Alarm": {"Value": {"Ref": "Alarm"}}}}"""
                .formatted(displayName, threshold);
    }

    private void assertNotifications(Stack created, String displayName, double threshold) {
        assertEquals(List.of(displayName, threshold), List.of(displayName(created),
                stack.client(CloudWatchClient.builder()).describeAlarms(request -> request
                        .alarmNames(output(created, "Alarm"))).metricAlarms().getFirst().threshold()));
    }

    private String displayName(Stack created) {
        return stack.client(SnsClient.builder()).getTopicAttributes(request -> request
                .topicArn(output(created, "Topic"))).attributes().get("DisplayName");
    }

    private DBInstance instance(String id) {
        return stack.client(RdsClient.builder()).describeDBInstances(request -> request.dbInstanceIdentifier(id))
                .dbInstances().getFirst();
    }

    private String stored(String parameter) {
        return ssm().getParameter(request -> request.name(parameter)).parameter().value();
    }

    private Map<String, String> keptValues() {
        return cloudFormationService.describeStacks(stack.name(), REGION).getFirst().ssmReferenceValuesSnapshot();
    }

    private void put(String parameter, String value) {
        parameters.put(parameter, value);
        ssm().putParameter(request -> request.name(name(parameter)).value(value).type(ParameterType.STRING)
                .overwrite(true));
    }

    @AfterEach
    void deleteParameters() {
        parameters.keySet().forEach(parameter -> ssm().deleteParameter(request -> request.name(name(parameter))));
    }

    private String reference(String parameter) {
        return "{{resolve:ssm:" + name(parameter) + "}}";
    }

    private String name(String parameter) {
        return "/" + stack.name() + "/" + parameter;
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private DynamoDbClient dynamoDb() {
        return stack.client(DynamoDbClient.builder());
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }
}
